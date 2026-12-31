package io.github.gamesbyian.chunks

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Logical payload in a clean pass. Reconnects and packet overhead are extra. */
internal data class FolderTransferCost(val upload: Long, val readback: Long, val relay: Long) {
    init { require(upload >= 0 && readback >= upload && relay in 0..upload) }
    val total get() = upload + readback + relay

    companion object {
        fun from(files: List<Pair<Long, Boolean>>, remoteSource: Boolean): FolderTransferCost {
            require(files.size in 1..32 && files.all { it.first in 1L..MAX_DAV_STREAM_BYTES })
            val missing = files.filterNot { it.second }.sumOf { it.first }
            return FolderTransferCost(missing, files.sumOf { it.first }, if (remoteSource) missing else 0)
        }
    }
}

@Composable
internal fun FolderNetworkReview(cost: FolderTransferCost? = null) {
    val context = LocalContext.current.applicationContext
    var refresh by remember { mutableIntStateOf(0) }
    var phone by remember(refresh) { mutableStateOf<DeviceTransferConditions?>(null) }
    LaunchedEffect(refresh) {
        val value = withContext(Dispatchers.IO) { DeviceTransferConditions.read(context) }
        phone = value
    }
    cost?.let {
        Text(tr("folder_transfer_cost.one_pass_through_this_device_payload_bytes",
            "One pass through this device · {total} payload bytes. Upload {upload} · verify {readback} · source download {relay}. " +
            "Overhead and retries can add traffic. Destination quota unknown.",
            it.total, it.upload, it.readback, it.relay))
    }
    val sample = phone
    if (sample != null) {
        val network = when (sample.unmetered) {
            true -> tr("common.unmetered", "Unmetered")
            false -> tr("folder_transfer_cost.metered", "Metered")
            null -> tr("folder_transfer_cost.metering_unknown", "Metering unknown")
        }
        val power = when (sample.charging) {
            true -> tr("common.charging", "Charging")
            false -> tr("folder_transfer_cost.on_battery", "On battery")
            null -> tr("folder_transfer_cost.charging_unknown", "Charging unknown")
        }
        Text(tr("folder_transfer_cost.last_device_check_the_connection_can_change",
            "Last device check · {network} · {power} · {batteryPercent}. The connection can change during a copy.",
            network, power, (sample.batteryPercent?.let { "$it%" } ?: tr("folder_transfer_cost.battery_unknown", "Battery unknown"))))
        OutlinedButton({ refresh++ }) { Text(tr("folder_transfer_cost.recheck_network_and_battery", "Recheck network and battery")) }
    }
}

/** One approval. A failed or unknown required observation cannot become true again for this run. */
internal data class FolderRequirements(val unmetered: Boolean = false, val charging: Boolean = false) {
    fun guard(context: android.content.Context) = FolderGuard(this, { DeviceTransferConditions.read(context) },
        android.os.SystemClock::elapsedRealtime)
}

internal class FolderGuard(private val policy: FolderRequirements, private val sample: () -> DeviceTransferConditions,
                           private val now: () -> Long) {
    @Volatile var stopped = false
        private set
    private var sampledAt: Long? = null

    /** Called on the copy lane at existing cancellation checks. No timer or automatic resumption. */
    @Synchronized fun permits(): Boolean {
        if (stopped) return false
        if (!policy.unmetered && !policy.charging) return true
        val time = now()
        val last = sampledAt
        if (last != null && time - last in 0L..1999L) return true
        val phone = sample()
        sampledAt = time
        stopped = (policy.unmetered && phone.unmetered != true) || (policy.charging && phone.charging != true)
        return !stopped
    }

    fun explanation() = if (stopped) tr("folder_transfer_cost.a_required_device_condition_was_missing_or",
        " A required device condition was missing or unknown. Check receipts before trying again.") else ""
}

@Composable
internal fun FolderConditions(policy: FolderRequirements, busy: Boolean, update: (FolderRequirements) -> Unit) {
    androidx.compose.material3.FilterChip(policy.unmetered, { if (!busy) update(policy.copy(unmetered = !policy.unmetered)) },
        { Text(tr("folder_transfer_cost.require_unmetered_network", "Require unmetered network")) }, enabled = !busy)
    androidx.compose.material3.FilterChip(policy.charging, { if (!busy) update(policy.copy(charging = !policy.charging)) },
        { Text(tr("common.require_charging", "Require charging")) }, enabled = !busy)
    if (policy.unmetered || policy.charging)
        Text(tr("folder_transfer_cost.for_this_batch_only_check_when_copying",
            "For this batch only. Check when copying starts and at the next transfer check after two seconds. Missing or unknown " +
            "conditions stop the batch. Traffic may continue between checks and submitted writes may finish."))
}
