package io.github.gamesbyian.chunks

import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
        Text("One pass through this device · ${it.total} payload bytes. " +
            "Upload ${it.upload} · verify ${it.readback} · source download ${it.relay}. " +
            "Overhead and retries can add traffic. Destination quota unknown.")
    }
    val sample = phone
    if (sample != null) {
        val network = when (sample.unmetered) {
            true -> "Unmetered"
            false -> "Metered"
            null -> "Metering unknown"
        }
        val power = when (sample.charging) {
            true -> "Charging"
            false -> "On battery"
            null -> "Charging unknown"
        }
        Text("Last device check · $network · $power · " +
            (sample.batteryPercent?.let { "$it%" } ?: "Battery unknown") +
            ". The connection can change during a copy.")
        OutlinedButton({ refresh++ }) { Text("Recheck network and battery") }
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

    fun explanation() = if (stopped) " A required device condition was missing or unknown. Check receipts before trying again." else ""
}

@Composable
internal fun FolderConditions(policy: FolderRequirements, busy: Boolean, update: (FolderRequirements) -> Unit) {
    androidx.compose.material3.FilterChip(policy.unmetered, { if (!busy) update(policy.copy(unmetered = !policy.unmetered)) },
        { Text("Require unmetered network") }, enabled = !busy)
    androidx.compose.material3.FilterChip(policy.charging, { if (!busy) update(policy.copy(charging = !policy.charging)) },
        { Text("Require charging") }, enabled = !busy)
    if (policy.unmetered || policy.charging)
        Text("For this batch only. Check when copying starts and at the next transfer check after two seconds. " +
            "Missing or unknown conditions stop the batch. Traffic may continue between checks and submitted writes may finish.")
}
