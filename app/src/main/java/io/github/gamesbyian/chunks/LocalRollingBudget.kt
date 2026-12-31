package io.github.gamesbyian.chunks

import android.content.Context
import android.content.SharedPreferences
import io.github.gamesbyian.chunks.LocalDataBudgetPolicy.PayloadObservation
import java.time.ZoneOffset
import org.json.JSONObject

/** Advisory only. Assign each observed payload delta to the UTC date of its reading. */
internal object LocalRollingBudget {
    const val DAY = 86_400_000L
    val WINDOWS = listOf(7, 14, 30)
    data class History(
        val baseline: LocalDataBudgetPolicy.Usage,
        val daily: Map<Long, Long>,
        val lastGap: Long?
    ) {
        fun total(now: Long, days: Int): Long? {
            val last = baseline.lastObservedMillis ?: return null
            if (now < last || days !in 1..30) return null
            val start = now / DAY - days + 1
            if (last / DAY < start) return null
            return daily.filterKeys { it in start..(now / DAY) }.values.fold(0L) { sum, value ->
                sum + minOf(value, Long.MAX_VALUE - sum)
            }
        }

        fun encode(): String {
            fun values(entries: Map<String, Long>) = JSONObject().also { obj ->
                entries.forEach { (k, v) -> obj.put(k, v) }
            }
            return JSONObject().put("last", baseline.lastObservedMillis).put("since", baseline.countingSinceMillis)
                .put("c", values(baseline.counters)).put("d", values(baseline.downloads))
                .put("days", values(daily.mapKeys { it.key.toString() })).put("gap", lastGap).toString()
        }
    }

    fun decode(text: String): History {
        val obj = JSONObject(text)
        fun values(key: String): Map<String, Long> {
            val data = obj.getJSONObject(key)
            return data.keys().asSequence().associateWith { data.getLong(it) }
        }
        val last = obj.getLong("last")
        val since = obj.getLong("since")
        require(since in 0..last)
        val days = values("days").mapKeys { it.key.toLong() }
        require(days.all { (day, n) -> day in (last / DAY - 29)..(last / DAY) && n >= 0 })
        return History(LocalDataBudgetPolicy.Usage(0, 0, values("c"), last, since, values("d")),
            days, obj.optLong("gap", -1).takeIf { it >= 0 })
    }

    private fun observe(old: History?, payload: PayloadObservation, now: Long, metered: Boolean?, onlyMetered: Boolean): History {
        val last = old?.baseline?.lastObservedMillis
        if (old != null && last != null && now < last) return old
        val sample = LocalDataBudgetPolicy.account(LocalDataBudgetPolicy.Settings(meteredOnly = onlyMetered),
            old?.baseline, payload, now, metered, ZoneOffset.UTC)
        val day = now / DAY
        val days = old?.daily.orEmpty().filterKeys { it >= day - 29 }.toMutableMap()
        val previous = days[day] ?: 0L
        days[day] = previous + minOf(sample.usedBytes, Long.MAX_VALUE - previous)
        val gap = if (sample.incomplete || last != null && now - last > 2 * LocalDataBudget.PERSIST_EVERY_MS)
            day else old?.lastGap?.takeIf { it >= day - 29 }
        return History(sample.copy(periodStartMillis = 0, usedBytes = 0, incomplete = false,
            countingSinceMillis = old?.baseline?.countingSinceMillis ?: now), days, gap)
    }

    data class Settings(val enabled: Boolean = false, val days: Int = 7,
        val limit: Long = LocalDataBudgetPolicy.DEFAULT_LIMIT, val metered: Boolean = true)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("local_rolling_warning", Context.MODE_PRIVATE)

    private var decodedHistory: Pair<String, History>? = null

    private fun settings(prefs: SharedPreferences) = Settings(prefs.getBoolean("enabled", false),
        prefs.getInt("days", 7), prefs.getLong("limit", LocalDataBudgetPolicy.DEFAULT_LIMIT),
        prefs.getBoolean("metered", true))

    private fun history(prefs: SharedPreferences): History? {
        val text = prefs.getString("history", null)
        if (text == null) {
            decodedHistory = null
            return null
        }
        val decoded = decodedHistory
        if (decoded?.first == text) return decoded.second
        return decode(text).also { decodedHistory = text to it }
    }

    @Synchronized fun readSettings(context: Context): Settings = settings(prefs(context))

    @Synchronized fun read(context: Context): Pair<Settings, History?> {
        val prefs = prefs(context)
        return settings(prefs) to history(prefs)
    }

    @Synchronized fun saveReviewed(context: Context, expected: Settings, revised: Settings): Boolean {
        val prefs = prefs(context)
        return settings(prefs) == expected && save(prefs, revised)
    }

    @Synchronized fun save(context: Context, settings: Settings): Boolean = save(prefs(context), settings)

    private fun save(prefs: SharedPreferences, settings: Settings): Boolean {
        val edit = prefs.edit()
        if (!settings.enabled || prefs.getBoolean("metered", true) != settings.metered) {
            edit.remove("history")
            decodedHistory = null
        }
        return edit.putBoolean("enabled", settings.enabled).putBoolean("metered", settings.metered)
            .putLong("limit", settings.limit).putInt("days", settings.days).commit()
    }

    /** An editor's own change, made to what is saved now and not to what it last showed. */
    @Synchronized fun update(context: Context, change: (Settings) -> Settings): Boolean =
        prefs(context).let { save(it, change(settings(it))) }

    @Synchronized fun tick(context: Context, now: Long, payload: () -> PayloadObservation,
                           readMetered: () -> Boolean? = { LocalDataBudget.metered(context) }) {
        val p = prefs(context)
        val settings = settings(p)
        if (!settings.enabled) return
        val old = history(p)
        val last = old?.baseline?.lastObservedMillis
        if (last != null && now - last < LocalDataBudget.PERSIST_EVERY_MS) return
        val metered = if (settings.metered) readMetered() else null
        val next = observe(old, payload(), now, metered, settings.metered)
        val text = next.encode()
        p.edit().putString("history", text).apply()
        decodedHistory = text to next
    }
}
