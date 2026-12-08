package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus

internal data class LocalTransferConditions(
    val requireWifi: Boolean = false,
    val requireUnmetered: Boolean = false,
    val requireCharging: Boolean = false,
    val minimumBatteryPercent: Int? = null
) {
    init { require(minimumBatteryPercent == null || minimumBatteryPercent in 1..100) }

    val enabled get() = requireWifi || requireUnmetered || requireCharging || minimumBatteryPercent != null

    fun unmet(observed: DeviceTransferConditions): List<String> = buildList {
        if (requireWifi && observed.wifi != true) add("Wi-Fi")
        if (requireUnmetered && observed.unmetered != true) add("an unmetered connection")
        if (requireCharging && observed.charging != true) add("charging")
        if (minimumBatteryPercent != null &&
            (observed.batteryPercent == null || observed.batteryPercent < minimumBatteryPercent)) {
            add("battery at $minimumBatteryPercent% or higher")
        }
    }
}

internal data class DeviceTransferConditions(
    val wifi: Boolean?,
    val unmetered: Boolean?,
    val charging: Boolean?,
    val batteryPercent: Int?
) {
    companion object {
        /** Android's default route and battery observations. Called from an IO or service lane. */
        fun read(context: Context): DeviceTransferConditions {
            val capabilities = runCatching {
                val connectivity = context.getSystemService(ConnectivityManager::class.java)
                connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
            }.getOrNull()
            val battery = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level != null && scale != null && scale > 0 && level in 0..scale)
                (level * 100L / scale).toInt() else null
            val charging = when (battery?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> true
                BatteryManager.BATTERY_STATUS_FULL ->
                    battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            }
            return DeviceTransferConditions(
                wifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                unmetered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                charging = charging,
                batteryPercent = percent
            )
        }
    }
}

internal class LocalTransferConditionStore(context: Context) {
    private val prefs = context.getSharedPreferences("chunks_local_transfer_conditions_v1", Context.MODE_PRIVATE)

    fun read(): LocalTransferConditions {
        val saved = prefs.all
        return LocalTransferConditions(
            requireWifi = (saved["wifi"] ?: false) as Boolean,
            requireUnmetered = (saved["unmetered"] ?: false) as Boolean,
            requireCharging = (saved["charging"] ?: false) as Boolean,
            minimumBatteryPercent = saved["minimumBattery"] as Int?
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
        edit.commit() && read() == proposed
    }

    private companion object { val lock = Any() }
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
        attempted.retainAll(observed.map { Job(it.infoHash, it.nativeReviewToken) }.toSet())
        var dispatched = 0
        var confirmed = 0
        var uncertain = 0
        for (row in observed) {
            val job = Job(row.infoHash, row.nativeReviewToken)
            if (job.nativeGeneration.isBlank() || job in attempted || !row.canHold()) continue
            val current = fresh(job.hash) ?: continue
            if (current.nativeReviewToken != job.nativeGeneration || current.infoHash != job.hash ||
                !current.canHold()) continue
            if (mayRun() != false) break
            attempted += job
            when (pause(current)) {
                LocalCommandOutcome.VERIFIED -> confirmed++
                LocalCommandOutcome.UNCERTAIN -> uncertain++
                LocalCommandOutcome.REFUSED, LocalCommandOutcome.NOT_FOUND -> Unit
            }
            dispatched++
            if (dispatched == 4) break
        }
        return Receipt(confirmed, uncertain)
    }

    private fun LocalTransferStatus.canHold(): Boolean = !stopped && !stopsAfterCheck && state in setOf(
        LocalTransferState.DOWNLOADING, LocalTransferState.DOWNLOADING_METADATA,
        LocalTransferState.SEEDING, LocalTransferState.FINISHED
    )
}

internal fun localConditionsPermitActivity(context: Context): Boolean? {
    val saved = runCatching { LocalTransferConditionStore(context).read() }.getOrNull() ?: return null
    return !saved.enabled || saved.unmet(DeviceTransferConditions.read(context)).isEmpty()
}
