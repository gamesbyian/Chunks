package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.rpc.ClientJobTraffic
import io.github.gamesbyian.chunks.rpc.ClientTrafficTotals
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O080: per-client traffic history from the client's own counters, sampled by opted-in background checks. Each saved
 * client keeps its own samples under its exact server and account binding; clients are never added together. Only time
 * between two samples of the same counter run counts: a restart, a reset or a missing check leaves a visible gap.
 */
internal object RemoteTrafficHistory {
    const val MAX_SAMPLES = 1_600
    const val KEEP_MS = 35L * 24 * 60 * 60_000

    /** [downloaded] is null for a client that does not report it. [run] changes when the client is known to have restarted. */
    data class Sample(val atMillis: Long, val downloaded: Long?, val uploaded: Long, val scope: ClientTrafficTotals.Scope,
        val run: Int = 0)

    data class Report(
        /** Null when the client does not report received bytes. Never estimated from progress. */
        val downloaded: Long?,
        val uploaded: Long,
        /** Time inside the period covered by two consecutive samples of one counter run. */
        val coveredMillis: Long,
        val periodMillis: Long,
        /** Counter drops between samples: a client restart or reset, whose bytes are not counted. */
        val resets: Int,
        val scope: ClientTrafficTotals.Scope?
    )

    /** What happened between samples that both fall inside the last [periodMillis] before [now]. */
    fun report(samples: List<Sample>, now: Long, periodMillis: Long): Report =
        reports(samples, now, listOf(periodMillis)).single()

    fun reports(samples: List<Sample>, now: Long, periodsMillis: List<Long>): List<Report> {
        // Values written by this store arrive in time order. Preserve the existing
        // ordering of legacy or manually edited records with a stable sort.
        val ordered = if ((1 until samples.size).any { samples[it - 1].atMillis > samples[it].atMillis })
            samples.sortedBy { it.atMillis } else samples
        val latest = samples.lastOrNull()
        val windows = periodsMillis.indices.sortedByDescending { now - periodsMillis[it] }
        val reports = arrayOfNulls<Report>(periodsMillis.size)
        var index = ordered.lastIndex
        var down = 0L
        var up = 0L
        var covered = 0L
        var resets = 0
        // Expand from the shortest window. Each measured interval belongs to every
        // wider window, so classify it once and reuse the running totals.
        for (window in windows) {
            val period = periodsMillis[window]
            val from = now - period
            while (index > 0) {
                val a = ordered[index - 1]
                if (a.atMillis < from) break
                val b = ordered[index--]
                if (b.atMillis > now || b.atMillis == a.atMillis) continue
                val received = if (a.downloaded == null || b.downloaded == null) null else b.downloaded - a.downloaded
                if (a.scope != b.scope || a.run != b.run || (a.downloaded == null) != (b.downloaded == null) ||
                    received != null && received < 0 || b.uploaded < a.uploaded) {
                    resets++
                    continue
                }
                down += received ?: 0
                up += b.uploaded - a.uploaded
                covered += b.atMillis - a.atMillis
            }
            reports[window] = Report(down.takeUnless { latest != null && latest.downloaded == null },
                up, covered, period, resets, latest?.scope)
        }
        return reports.requireNoNulls().asList()
    }

    fun describe(label: String, r: Report): String {
        if (r.coveredMillis == 0L) return tr("remote_traffic_history.not_enough_checks_yet", "{label}: not enough checks yet.", label)
        val hours = r.coveredMillis / 3_600_000.0
        val total = r.periodMillis / 3_600_000.0
        val coverage = if (r.coveredMillis >= r.periodMillis) "" else
            tr("remote_traffic_history.measured_over_of_hours_the_rest_was",
                " Measured over {format} of {format2} hours; the rest was between checks or before the history began.",
                "%.1f".format(hours), "%.0f".format(total))
        val restarts = when (r.resets) {
            0 -> ""
            1 -> tr("remote_traffic_history.one_client_restart_or_counter_reset_is", " One client restart or counter reset is not counted.")
            else -> tr("remote_traffic_history.client_restarts_or_counter_resets_are_not",
                " {resets} client restarts or counter resets are not counted.",
                r.resets)
        }
        // Session counters restart with the client. A restart between checks that the counters do not show can only
        // hide bytes, so these totals are lower bounds.
        val session = r.scope == ClientTrafficTotals.Scope.SESSION
        val lower = if (session) tr("remote_traffic_history.at_least", "at least ") else ""
        val note = if (session) tr("remote_traffic_history.this_clients_counters_restart_with_it_so",
            " This client's counters restart with it, so a restart between checks can hide some traffic.") else ""
        val received = r.downloaded?.let { tr("remote_traffic_history.downloaded", "{lower}{value} downloaded, ", lower, bytes(it)) }.orEmpty()
        return tr("remote_traffic_history.uploaded",
            "{label}: {received}{lower}{uploaded} uploaded.{coverage}{restarts}{note}",
            label, received, lower, bytes(r.uploaded), coverage, restarts, note)
    }

    private fun bytes(n: Long): String = when {
        n >= 1L shl 30 -> "%.2f GiB".format(n / (1L shl 30).toDouble())
        n >= 1L shl 20 -> "%.1f MiB".format(n / (1L shl 20).toDouble())
        n >= 1L shl 10 -> "%.1f KiB".format(n / (1L shl 10).toDouble())
        else -> tr("remote_traffic_history.bytes", "{n} bytes", n)
    }

    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_remote_traffic_history_v1", Context.MODE_PRIVATE)
        private data class History(val samples: List<Sample>, val jobs: ClientJobTraffic?)

        /** Samples for this exact client, or empty. A different binding's samples are never returned. */
        fun samples(profileId: String, binding: String): List<Sample> = synchronized(LOCK) {
            read(profileId, binding)?.samples.orEmpty()
        }

        /**
         * Adds one sample; samples kept under another binding are dropped first. A sample not later than the newest
         * one (the device clock moved back) is skipped, keeping the history.
         */
        fun add(profileId: String, binding: String, sample: Sample): Boolean = synchronized(LOCK) {
            val stored = read(profileId, binding)?.samples.orEmpty()
            if (stored.isNotEmpty() && sample.atMillis <= stored.last().atMillis) return@synchronized false
            append(profileId, binding, stored, sample)
        }

        /**
         * Adds a sample for a client that reports only what each job sent. What each job gained since its last count in the
         * same run is added to a running count, so a job that leaves the list takes nothing away. A job's first count is only
         * its starting point: it can include earlier runs. Another run starts at zero.
         */
        fun addJobs(profileId: String, binding: String, atMillis: Long, read: ClientJobTraffic): Boolean = synchronized(LOCK) {
            val history = read(profileId, binding, includeJobs = true)
            val stored = history?.samples.orEmpty()
            val last = stored.lastOrNull()
            if (last != null && atMillis <= last.atMillis) return@synchronized false
            val before = history?.jobs?.takeIf { it.run == read.run }
            val sent = before?.let { old -> read.uploaded.entries.sumOf { (id, now) ->
                val start = old.uploaded[id]
                if (now == null || start == null) 0L else (now - start).coerceAtLeast(0)
            } }
            val sample = if (last != null && sent != null) Sample(atMillis, null, last.uploaded + sent, last.scope, last.run)
                else Sample(atMillis, null, 0, ClientTrafficTotals.Scope.SESSION, if (last == null) 0 else last.run + 1)
            // A paused job keeps its last count, so it goes on from there when it runs again.
            val counts = read.copy(uploaded = read.uploaded.mapValues { (id, now) -> now ?: before?.uploaded?.get(id) })
            append(profileId, binding, stored, sample, counts)
        }

        private fun jobs(record: JSONObject): ClientJobTraffic? = try {
            record.optJSONObject("u")?.let { o ->
                val rows = o.getJSONObject("t")
                ClientJobTraffic(o.getString("r"), rows.keys().asSequence().associateWith { rows.getLong(it) })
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

        private fun read(profileId: String, binding: String, includeJobs: Boolean = false): History? = try {
            // "j" marks an older per-job history, which counted progress as downloaded bytes. It is not shown or continued.
            prefs.getString(profileId, null)?.let { JSONObject(it) }
                ?.takeIf { !it.has("j") && it.getString("b") == binding }?.let { record ->
                val rows = record.getJSONArray("s")
                val samples = List(rows.length()) { i ->
                    val row = rows.getJSONArray(i)
                    Sample(row.getLong(0), if (row.isNull(1)) null else row.getLong(1), row.getLong(2),
                        ClientTrafficTotals.Scope.valueOf(row.getString(3)), row.optInt(4))
                }
                History(samples, if (includeJobs && samples.isNotEmpty()) jobs(record) else null)
            }
        } catch (_: Exception) { null }

        private fun append(profileId: String, binding: String, before: List<Sample>, sample: Sample,
                           jobs: ClientJobTraffic? = null): Boolean = try {
            val samples = (before.filter { it.atMillis >= sample.atMillis - KEEP_MS } + sample).takeLast(MAX_SAMPLES)
            val rows = JSONArray().apply {
                samples.forEach { put(JSONArray().put(it.atMillis).put(it.downloaded ?: JSONObject.NULL).put(it.uploaded)
                    .put(it.scope.name).put(it.run)) }
            }
            val record = JSONObject().put("b", binding).put("s", rows)
            if (jobs != null) record.put("u", JSONObject().put("r", jobs.run).put("t", JSONObject().apply {
                jobs.uploaded.forEach { (id, sent) -> if (sent != null) put(id, sent) }
            }))
            prefs.edit().putString(profileId, record.toString()).commit()
        } catch (_: RuntimeException) { false }

        private companion object { val LOCK = Any() }
    }
}
