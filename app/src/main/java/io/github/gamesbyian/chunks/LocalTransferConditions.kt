package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.defaultNetworkCapabilities
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkCapabilities
import android.os.BatteryManager
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import io.github.gamesbyian.chunks.l10n.tr

internal data class LocalTransferConditions(
    val requireWifi: Boolean = false,
    val requireUnmetered: Boolean = false,
    val requireCharging: Boolean = false,
    val minimumBatteryPercent: Int? = null,
    val activityWindow: LocalActivityWindow? = null
) {
    init { require(minimumBatteryPercent == null || minimumBatteryPercent in 1..100) }

    val enabled get() = requireWifi || requireUnmetered || requireCharging || minimumBatteryPercent != null ||
        activityWindow != null

    /** Collect only the platform facts required by this Local policy. Its calendar uses the caller's Instant. */
    fun observeDevice(context: Context): DeviceTransferConditions = DeviceTransferConditions.read(
        context, network = requireWifi || requireUnmetered,
        battery = requireCharging || minimumBatteryPercent != null, utcClock = false
    )

    data class Check(val requirement: String, val meets: Boolean?, val observedValue: String? = null)

    fun checks(observed: DeviceTransferConditions, now: Instant): List<Check> = buildList {
        evaluate(observed, now, includeDetails = true) { label, meets, detail ->
            add(Check(label, meets, detail))
            true
        }
    }

    fun unmet(observed: DeviceTransferConditions, now: Instant = Instant.now()): List<String> =
        buildList {
            evaluate(observed, now) { label, meets, _ ->
                if (meets != true) add(label)
                true
            }
        }

    fun permits(observed: DeviceTransferConditions, now: Instant = Instant.now()): Boolean =
        evaluate(observed, now) { _, meets, _ -> meets == true }

    private inline fun evaluate(
        observed: DeviceTransferConditions, now: Instant, includeDetails: Boolean = false,
        accept: (label: String, meets: Boolean?, detail: String?) -> Boolean
    ): Boolean {
        if (requireWifi && !accept("Wi-Fi", observed.wifi, null)) return false
        if (requireUnmetered && !accept(tr("local_transfer_conditions.an_unmetered_connection", "an unmetered connection"), observed.unmetered, null)) return false
        if (requireCharging && !accept("charging", observed.charging, null)) return false
        val minimum = minimumBatteryPercent
        if (minimum != null) {
            val battery = observed.batteryPercent
            val detail = if (includeDetails && battery != null) "$battery%" else null
            if (!accept(tr("local_transfer_conditions.battery_at_or_higher", "battery at {minimum}% or higher", minimum), battery?.let { it >= minimum }, detail)) return false
        }
        val window = activityWindow ?: return true
        return accept(tr("local_transfer_conditions.the_local_activity_window", "the Local activity window"), window.allows(now), if (includeDetails) window.zone.id else null)
    }
}

internal data class LocalActivityWindow(
    val zone: ZoneId,
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime
) {
    init {
        require(days.isNotEmpty() && start != end && start.second == 0 && end.second == 0 &&
            start.nano == 0 && end.nano == 0)
    }

    fun allows(now: Instant): Boolean = activeLocalCalendarWindow(now, zone, days, start, end) != null

    data class Boundary(val at: Instant, val opens: Boolean)

    fun nextBoundary(now: Instant): Boundary? {
        val date = now.atZone(zone).toLocalDate()
        // Two weeks also covers a weekly occurrence made empty by a forward clock change.
        val windows = (-1L..14L).mapNotNull { offset ->
            localCalendarWindowStartingOn(date.plusDays(offset), zone, days, start, end)
        }.sortedBy { it.start }
        val active = activeLocalCalendarWindow(now, zone, days, start, end)
        if (active == null) return windows.firstOrNull { it.start > now }?.let { Boundary(it.start, true) }
        var until = active.end
        for (window in windows) {
            if (window.start > until) break
            if (window.end > until) until = window.end
        }
        return Boundary(until, false)
    }
}

internal data class DeviceTransferConditions(
    val wifi: Boolean?,
    val unmetered: Boolean?,
    val charging: Boolean?,
    val batteryPercent: Int?,
    val utcTime: java.time.LocalTime? = null
) {
    companion object {
        /** Android's default route and battery observations. Called from an IO or service lane. */
        fun read(
            context: Context, network: Boolean = true, battery: Boolean = true, utcClock: Boolean = true
        ): DeviceTransferConditions {
            val capabilities = if (network) context.defaultNetworkCapabilities() else null
            val batteryStatus = if (battery) runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull() else null
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level != null && scale != null && scale > 0 && level in 0..scale)
                (level * 100L / scale).toInt() else null
            val charging = when (batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> true
                BatteryManager.BATTERY_STATUS_FULL ->
                    batteryStatus?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            }
            return DeviceTransferConditions(
                wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                unmetered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                charging = charging,
                batteryPercent = percent,
                utcTime = if (utcClock) LocalTime.now(java.time.ZoneOffset.UTC).withSecond(0).withNano(0) else null
            )
        }
    }
}

internal class LocalTransferConditionStore(context: Context) {
    private val prefs = context.getSharedPreferences("chunks_local_transfer_conditions_v1", Context.MODE_PRIVATE)

    fun read(): LocalTransferConditions {
        val saved = prefs.all
        val window = if (windowKeys.any(saved::containsKey)) {
            val days = saved.getValue("windowDays") as Int
            require(days in 1..127)
            LocalActivityWindow(ZoneId.of(saved.getValue("windowZone") as String),
                DayOfWeek.entries.filter { days and (1 shl it.ordinal) != 0 }.toSet(),
                LocalTime.parse(saved.getValue("windowStart") as String),
                LocalTime.parse(saved.getValue("windowEnd") as String))
        } else null
        return LocalTransferConditions(
            requireWifi = (saved["wifi"] ?: false) as Boolean,
            requireUnmetered = (saved["unmetered"] ?: false) as Boolean,
            requireCharging = (saved["charging"] ?: false) as Boolean,
            minimumBatteryPercent = saved["minimumBattery"] as Int?,
            activityWindow = window
        )
    }

    fun save(reviewed: LocalTransferConditions, proposed: LocalTransferConditions): Boolean = synchronized(lock) {
        if (read() != reviewed) return@synchronized false
        val edit = prefs.edit()
            .putBoolean("wifi", proposed.requireWifi)
            .putBoolean("unmetered", proposed.requireUnmetered)
            .putBoolean("charging", proposed.requireCharging)
        if (proposed.minimumBatteryPercent == null) edit.remove("minimumBattery")
        else edit.putInt("minimumBattery", proposed.minimumBatteryPercent)
        val window = proposed.activityWindow
        if (window == null) windowKeys.forEach { edit.remove(it) } else {
            edit.putInt("windowDays", window.days.sumOf { 1 shl it.ordinal })
                .putString("windowZone", window.zone.id)
                .putString("windowStart", window.start.toString())
                .putString("windowEnd", window.end.toString())
        }
        edit.commit() && read() == proposed
    }

    private companion object {
        val lock = Any()
        val windowKeys = setOf("windowDays", "windowZone", "windowStart", "windowEnd")
    }
}

/** One Pause attempt per exact native job while a condition is unmet. This owner never starts a job. */
internal class LocalConditionPauses {
    data class Receipt(val confirmed: Int, val uncertain: Int)

    private data class Job(val hash: String, val nativeGeneration: String)
    private val attempted = mutableSetOf<Job>()

    @Synchronized
    fun observe(
        observed: List<LocalTransferStatus>,
        mayRun: () -> Boolean?,
        fresh: (String) -> LocalTransferStatus?,
        pause: (LocalTransferStatus) -> LocalCommandOutcome
    ): Receipt {
        when (mayRun()) {
            true -> { attempted.clear(); return Receipt(0, 0) }
            null -> return Receipt(0, 0)
            false -> Unit
        }
        if (attempted.isNotEmpty())
            attempted.retainAll(observed.mapTo(HashSet()) { Job(it.infoHash, it.nativeReviewToken) })
        var checkedAtFence = 0
        var confirmed = 0
        var uncertain = 0
        for (row in observed) {
            if (row.nativeReviewToken.isBlank() || !row.canPauseForConditions()) continue
            val job = Job(row.infoHash, row.nativeReviewToken)
            if (job in attempted) continue
            val current = fresh(job.hash) ?: continue
            if (current.nativeReviewToken != job.nativeGeneration || current.infoHash != job.hash ||
                !current.canPauseForConditions()) continue
            if (mayRun() != false) break
            when (pause(current)) {
                LocalCommandOutcome.VERIFIED -> {
                    attempted += job
                    confirmed++
                }
                LocalCommandOutcome.UNCERTAIN -> {
                    attempted += job
                    uncertain++
                }
                LocalCommandOutcome.REFUSED, LocalCommandOutcome.NOT_FOUND -> Unit
            }
            checkedAtFence++
            if (checkedAtFence == 4) break
        }
        return Receipt(confirmed, uncertain)
    }
}

internal fun LocalTransferStatus.canPauseForConditions(): Boolean = !stopped && !stopsAfterCheck && when (state) {
    LocalTransferState.DOWNLOADING, LocalTransferState.DOWNLOADING_METADATA,
    LocalTransferState.SEEDING, LocalTransferState.FINISHED -> true
    else -> false
}

private fun unmetLocalTransferConditions(context: Context): List<String>? {
    val saved = runCatching { LocalTransferConditionStore(context).read() }.getOrNull() ?: return null
    return if (saved.enabled) saved.unmet(saved.observeDevice(context)) else emptyList()
}

internal fun localConditionsPermitActivity(context: Context): Boolean? {
    val saved = runCatching { LocalTransferConditionStore(context).read() }.getOrNull() ?: return null
    return !saved.enabled || saved.permits(saved.observeDevice(context))
}

internal fun localConditionStartHold(context: Context): String? {
    val unmet = unmetLocalTransferConditions(context)
        ?: return tr("local_transfer_conditions.local_transfer_conditions_could_not_be_read",
            "Local transfer conditions could not be read. Open Transfer conditions before starting.")
    return unmet.takeIf { it.isNotEmpty() }?.joinToString(", ", tr("local_transfer_conditions.waiting_for", "Waiting for "), tr("local_transfer_conditions.review_transfer_conditions",
        ". Review Transfer conditions."))
}
