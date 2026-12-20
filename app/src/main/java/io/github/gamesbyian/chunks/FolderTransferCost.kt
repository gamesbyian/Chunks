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
            require(files.size in 1..32 && files.all { it.first in 1L..8388608L })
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
        Text("One pass through this phone · ${it.total} payload bytes. " +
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
        Text("Last phone check · $network · $power · " +
            (sample.batteryPercent?.let { "$it%" } ?: "Battery unknown") +
            ". The connection can change during a copy.")
        OutlinedButton({ refresh++ }) { Text("Recheck network and battery") }
    }
}
