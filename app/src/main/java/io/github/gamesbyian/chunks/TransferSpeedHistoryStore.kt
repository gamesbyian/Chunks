package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.SpeedSample
import java.util.UUID
import org.json.JSONArray

/** Opt-in, exact owner+hash samples. Stores only time, nullable rates and an anonymous observation interval. */
internal class TransferSpeedHistoryStore(
    context: Context, private val clock: () -> Long = System::currentTimeMillis
) {
    data class History(val generation: UUID, val enabledAfter: Long, val updatedIn: UUID?, val samples: List<SpeedSample>)
    enum class Edit { ENABLE, CLEAR, DISABLE }

    private val prefs = context.applicationContext.getSharedPreferences("chunks-transfer-speed-history-v1", Context.MODE_PRIVATE)

    fun observe(scope: String, hash: String, sample: SpeedSample?, interval: UUID,
                authorize: () -> Boolean): History? = synchronized(lock) {
        if (!authorize()) return null
        val key = transferObservationHistoryKey(scope, hash)
        val current = read(key) ?: return null
        val now = clock()
        if (expired(current, now)) {
            if (authorize()) write(key, null)
            return null
        }
        val existing = fresh(current, now)
        val last = existing.samples.lastOrNull()
        val updated = if (sample != null && sample.atEpochMillis > existing.enabledAfter &&
            sample.atEpochMillis in now - WINDOW_MILLIS..now &&
            (last == null || sample.atEpochMillis - last.atEpochMillis >= MIN_INTERVAL_MILLIS)) {
            existing.copy(updatedIn = interval, samples = (existing.samples + sample.copy(
                startsAfterGap = last != null && existing.updatedIn != interval
            )).takeLast(MAX_SAMPLES))
        } else existing
        if (updated != current && authorize()) write(key, updated)
        return updated.takeIf { authorize() }
    }

    fun edit(scope: String, hash: String, expected: UUID?, action: Edit,
             authorize: () -> Boolean): History? = synchronized(lock) {
        check(authorize()) { "Speed history owner is unavailable" }
        val key = transferObservationHistoryKey(scope, hash)
        val now = clock()
        prune(now)
        val before = read(key)
        check(before?.generation == expected) { "Speed history changed after review" }
        val next = when (action) {
            Edit.ENABLE -> {
                check(before == null && prefs.all.size < MAX_HISTORIES) { "Speed history slots are full" }
                History(UUID.randomUUID(), now, null, emptyList())
            }
            Edit.CLEAR -> History(UUID.randomUUID(), maxOf(now, requireNotNull(before).enabledAfter), null, emptyList())
            Edit.DISABLE -> { check(before != null); null }
        }
        check(authorize()) { "Speed history owner changed before the edit" }
        write(key, next)
        return next
    }

    fun pruneExpired() = synchronized(lock) { prune(clock()) }

    private fun prune(now: Long) {
        val values = prefs.all
        check(values.size <= MAX_HISTORIES)
        values.forEach { (key, packed) ->
            if (!key.matches(keyPattern) || key in unconfirmed || packed !is String) return@forEach
            val current = try { decode(packed) } catch (_: IllegalStateException) { null }
                catch (_: org.json.JSONException) { null } catch (_: IllegalArgumentException) { null }
                ?: return@forEach
            val next = if (expired(current, now)) null else fresh(current, now)
            if (next != current) write(key, next)
        }
    }

    private fun expired(history: History, now: Long): Boolean =
        (history.samples.lastOrNull()?.atEpochMillis ?: history.enabledAfter) < now - WINDOW_MILLIS

    private fun fresh(history: History, now: Long) =
        history.copy(samples = history.samples.filter { it.atEpochMillis in now - WINDOW_MILLIS..now })

    private fun read(key: String): History? {
        check(key !in unconfirmed) { "A previous speed history write is unconfirmed" }
        return decode(prefs.getString(key, null))
    }

    private fun write(key: String, value: History?) {
        unconfirmed.add(key)
        val change = prefs.edit()
        if (value == null) change.remove(key) else change.putString(key, encode(value))
        check(change.commit() && decode(prefs.getString(key, null)) == value)
        unconfirmed.remove(key)
    }

    private fun encode(history: History): String {
        val rows = JSONArray()
        history.samples.forEach { sample ->
            rows.put(JSONArray().put(sample.atEpochMillis).put(sample.downloadBytesPerSecond ?: jsonNull)
                .put(sample.uploadBytesPerSecond ?: jsonNull).put(sample.startsAfterGap))
        }
        return JSONArray().put(history.generation.toString()).put(history.enabledAfter)
            .put(history.updatedIn?.toString() ?: jsonNull).put(rows).toString()
    }

    private fun decode(packed: String?): History? {
        if (packed == null) return null
        check(packed.length <= 12_000)
        val values = JSONArray(packed)
        check(values.length() == 4)
        val generation = exactUuid(values.get(0))
        val enabledAfter = checkNotNull(nonnegative(values, 1))
        val interval = if (values.isNull(2)) null else exactUuid(values.get(2))
        val rows = values.getJSONArray(3)
        check(rows.length() <= MAX_SAMPLES)
        val samples = List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            check(row.length() == 4)
            val at = checkNotNull(nonnegative(row, 0))
            val gap = row.get(3) as? Boolean ?: error("Invalid speed observation history gap")
            check(at > enabledAfter)
            SpeedSample(at, nonnegative(row, 1), nonnegative(row, 2), gap)
        }
        check(samples.zipWithNext().all { (a, b) -> b.atEpochMillis - a.atEpochMillis >= MIN_INTERVAL_MILLIS })
        check(interval != null || samples.isEmpty())
        return History(generation, enabledAfter, interval, samples)
    }

    private fun nonnegative(row: JSONArray, index: Int): Long? = when (val value = row.get(index)) {
        is Int -> value.toLong().also { check(it >= 0) }
        is Long -> value.also { check(it >= 0) }
        jsonNull -> null
        else -> error("Invalid saved speed observation")
    }

    private fun exactUuid(value: Any): UUID {
        val text = value as? String ?: error("Invalid history identity")
        return UUID.fromString(text).also { check(it.toString() == text) }
    }

    companion object {
        const val MAX_HISTORIES = 16
        const val MAX_SAMPLES = 120
        const val MIN_INTERVAL_MILLIS = 15_000L
        const val WINDOW_MILLIS = 24L * 60 * 60_000L
        private val keyPattern = Regex("[0-9a-f]{64}")
        private val jsonNull = org.json.JSONObject.NULL
        private val lock = Any()
        private val unconfirmed = mutableSetOf<String>()
    }
}
