package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.rpc.ClientJobTraffic
import io.github.gamesbyian.chunks.rpc.ClientTrafficTotals
import org.json.JSONArray
import org.json.JSONObject

/**
 * O080: per-client traffic history from the client's own counters, sampled by opted-in background checks. Each saved
 * client keeps its own samples under its exact server and account binding; clients are never added together. Only time
 * between two samples of the same counter run counts: a restart, a reset or a missing check leaves a visible gap.
 */
internal object RemoteTrafficHistory {
    const val MAX_SAMPLES = 1_600
    const val KEEP_MS = 35L * 24 * 60 * 60_000

    data class Sample(val atMillis: Long, val downloaded: Long, val uploaded: Long, val scope: ClientTrafficTotals.Scope)

    data class Report(
        val downloaded: Long,
        val uploaded: Long,
        /** Time inside the period covered by two consecutive samples of one counter run. */
        val coveredMillis: Long,
        val periodMillis: Long,
        /** Counter drops between samples: a client restart or reset, whose bytes are not counted. */
        val resets: Int,
        val scope: ClientTrafficTotals.Scope?
    )

    /** What happened between samples that both fall inside the last [periodMillis] before [now]. */
    fun report(samples: List<Sample>, now: Long, periodMillis: Long): Report {
        val from = now - periodMillis
        var down = 0L
        var up = 0L
        var covered = 0L
        var resets = 0
        samples.filter { it.atMillis in from..now }.sortedBy { it.atMillis }.zipWithNext().forEach { (a, b) ->
            if (b.atMillis <= a.atMillis) return@forEach
            if (a.scope != b.scope || b.downloaded < a.downloaded || b.uploaded < a.uploaded) { resets++; return@forEach }
            down += b.downloaded - a.downloaded
            up += b.uploaded - a.uploaded
            covered += b.atMillis - a.atMillis
        }
        return Report(down, up, covered, periodMillis, resets, samples.lastOrNull()?.scope)
    }

    fun describe(label: String, r: Report): String {
        if (r.coveredMillis == 0L) return "$label: not enough checks yet."
        val hours = r.coveredMillis / 3_600_000.0
        val total = r.periodMillis / 3_600_000.0
        val coverage = if (r.coveredMillis >= r.periodMillis) "" else
            " Measured over ${"%.1f".format(hours)} of ${"%.0f".format(total)} hours; the rest was between checks or before the history began."
        val restarts = when (r.resets) {
            0 -> ""
            1 -> " One client restart or counter reset is not counted."
            else -> " ${r.resets} client restarts or counter resets are not counted."
        }
        // Session counters restart with the client. A restart between checks that the counters do not show can only
        // hide bytes, so these totals are lower bounds.
        val session = r.scope == ClientTrafficTotals.Scope.SESSION
        val lower = if (session) "at least " else ""
        val note = if (session) " This client's counters restart with it, so a restart between checks can hide some traffic." else ""
        return "$label: $lower${bytes(r.downloaded)} downloaded, $lower${bytes(r.uploaded)} uploaded.$coverage$restarts$note"
    }

    private fun bytes(n: Long): String = when {
        n >= 1L shl 30 -> "%.2f GiB".format(n / (1L shl 30).toDouble())
        n >= 1L shl 20 -> "%.1f MiB".format(n / (1L shl 20).toDouble())
        n >= 1L shl 10 -> "%.1f KiB".format(n / (1L shl 10).toDouble())
        else -> "$n bytes"
    }

    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_remote_traffic_history_v1", Context.MODE_PRIVATE)

        /** Samples for this exact client, or empty. A different binding's samples are never returned. */
        fun samples(profileId: String, binding: String): List<Sample> = synchronized(LOCK) {
            read(profileId)?.takeIf { it.first == binding }?.second.orEmpty()
        }

        /**
         * Adds one sample; samples kept under another binding are dropped first. A sample not later than the newest
         * one (the device clock moved back) is skipped, keeping the history.
         */
        fun add(profileId: String, binding: String, sample: Sample): Boolean = synchronized(LOCK) {
            val stored = read(profileId)?.takeIf { it.first == binding }?.second.orEmpty()
            if (stored.isNotEmpty() && sample.atMillis <= stored.last().atMillis) return@synchronized false
            val kept = stored.filter { it.atMillis >= sample.atMillis - KEEP_MS }
            write(profileId, binding, (kept + sample).takeLast(MAX_SAMPLES))
        }

        /**
         * Adds a sample for a client that reports bytes only per job. What each job gained since the previous check in the
         * same run is added to a running count, so a job that leaves the list takes nothing away. Another run starts at zero.
         */
        fun addJobs(profileId: String, binding: String, atMillis: Long, read: ClientJobTraffic): Boolean = synchronized(LOCK) {
            val stored = read(profileId)?.takeIf { it.first == binding }?.second.orEmpty()
            val last = stored.lastOrNull()
            if (last != null && atMillis <= last.atMillis) return@synchronized false
            val before = if (last == null) null else jobs(profileId)?.takeIf { it.run == read.run }
            fun gained(count: (ClientJobTraffic.Bytes) -> Long) = before?.let { old ->
                read.jobs.entries.sumOf { (id, now) -> (count(now) - (old.jobs[id]?.let(count) ?: 0)).coerceAtLeast(0) }
            }
            val sample = Sample(atMillis, gained { it.downloaded }?.plus(last!!.downloaded) ?: 0,
                gained { it.uploaded }?.plus(last!!.uploaded) ?: 0, ClientTrafficTotals.Scope.SESSION)
            val kept = stored.filter { it.atMillis >= atMillis - KEEP_MS }
            write(profileId, binding, (kept + sample).takeLast(MAX_SAMPLES), read)
        }

        private fun jobs(profileId: String): ClientJobTraffic? = try {
            prefs.getString(profileId, null)?.let { JSONObject(it) }?.optJSONObject("j")?.let { o ->
                val rows = o.getJSONObject("t")
                ClientJobTraffic(o.getString("r"), rows.keys().asSequence().associateWith { id ->
                    rows.getJSONArray(id).let { ClientJobTraffic.Bytes(it.getLong(0), it.getLong(1)) }
                })
            }
        } catch (_: Exception) { null }

        fun clear(profileId: String): Boolean = synchronized(LOCK) {
            try { prefs.edit().remove(profileId).commit() } catch (_: RuntimeException) { false }
        }

        /** Drops the history of every client not in [keep]. */
        fun retain(keep: Set<String>): Boolean = synchronized(LOCK) {
            try {
                val edit = prefs.edit()
                prefs.all.keys.filter { it !in keep }.forEach { edit.remove(it) }
                edit.commit()
            } catch (_: RuntimeException) { false }
        }

        private fun read(profileId: String): Pair<String, List<Sample>>? = try {
            prefs.getString(profileId, null)?.let { JSONObject(it) }?.let { o ->
                val rows = o.getJSONArray("s")
                o.getString("b") to (0 until rows.length()).map { i ->
                    val row = rows.getJSONArray(i)
                    Sample(row.getLong(0), row.getLong(1), row.getLong(2), ClientTrafficTotals.Scope.valueOf(row.getString(3)))
                }
            }
        } catch (_: Exception) { null }

        private fun write(profileId: String, binding: String, samples: List<Sample>, jobs: ClientJobTraffic? = null): Boolean = try {
            val rows = JSONArray().apply {
                samples.forEach { put(JSONArray().put(it.atMillis).put(it.downloaded).put(it.uploaded).put(it.scope.name)) }
            }
            val record = JSONObject().put("b", binding).put("s", rows)
            if (jobs != null) record.put("j", JSONObject().put("r", jobs.run).put("t", JSONObject().apply {
                jobs.jobs.forEach { (id, bytes) -> put(id, JSONArray().put(bytes.downloaded).put(bytes.uploaded)) }
            }))
            prefs.edit().putString(profileId, record.toString()).commit()
        } catch (_: RuntimeException) { false }

        private companion object { val LOCK = Any() }
    }
}
