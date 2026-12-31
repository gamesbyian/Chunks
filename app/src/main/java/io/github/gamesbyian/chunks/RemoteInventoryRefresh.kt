package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.padding
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class RemoteInventoryRefresh(val persisted: String, val label: String, val periodMillis: Long?) {
    ADAPTIVE("adaptive", "Adaptive", 60_000L),
    MANUAL("manual", "Manual", null),
    THIRTY_SECONDS("every_30_seconds", "Every 30 seconds", 30_000L),
    NINETY_SECONDS("every_90_seconds", "Every 90 seconds", 90_000L);

    /** Milliseconds from the last attempt to the next automatic one: the chosen period, doubled per failure in a row. */
    fun delayAfter(failures: Int): Long? = periodMillis?.let { period ->
        if (failures <= 0) period
        else minOf(MAX_FAILURE_BACKOFF_MILLIS, maxOf(period, MIN_FAILURE_BACKOFF_MILLIS) shl minOf(failures - 1, 10))
    }

    /** [failures] in a row on this exact account. A refused sign-in is never retried by itself. */
    fun due(loading: Boolean, failures: Int, hasListing: Boolean, lastAttempt: Long?, now: Long,
            signInRefused: Boolean = false): Boolean {
        val wait = delayAfter(failures) ?: return false
        if (loading || signInRefused) return false
        if (lastAttempt == null || now < lastAttempt || !hasListing && failures == 0) return true
        return now - lastAttempt >= wait
    }

    /** Client status: what happens next after a failed read. */
    fun retryText(failures: Int, lastAttempt: Long?, now: Long, signInRefused: Boolean = false): String? {
        if (failures <= 0) return null
        val count = if (failures == 1) "1 failed read" else "$failures failed reads in a row"
        if (signInRefused) return "$count. Sign-in was refused, so Chunks will not retry by itself."
        val wait = delayAfter(failures) ?: return "$count. Automatic refresh is off."
        val left = lastAttempt?.let { (it + wait - now).coerceAtLeast(0L) } ?: 0L
        return if (left == 0L) "$count. Retrying shortly." else "$count. Next retry in " +
            if (left < 60_000L) "${(left + 999) / 1_000} seconds." else "${(left + 59_999) / 60_000} minutes."
    }

    companion object {
        const val MIN_FAILURE_BACKOFF_MILLIS = 60_000L
        const val MAX_FAILURE_BACKOFF_MILLIS = 30 * 60_000L

        fun read(value: String?): RemoteInventoryRefresh = when (value) {
            null -> ADAPTIVE
            else -> entries.singleOrNull { it.persisted == value } ?: MANUAL
        }
    }
}

internal const val REMOTE_INVENTORY_TICK_MS = 5_000L

/** Runs the owners' due checks on one monotonic tick while their screen is started. */
internal suspend fun Lifecycle.pollRemoteInventory(readDue: (Long) -> Unit) {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            readDue(SystemClock.elapsedRealtime())
            delay(REMOTE_INVENTORY_TICK_MS)
        }
    }
}

internal class RemoteInventoryRefreshStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("remote_inventory_refresh_v1", Context.MODE_PRIVATE)

    fun read(): RemoteInventoryRefresh = synchronized(lock) {
        if (unverified) RemoteInventoryRefresh.MANUAL else load()
    }

    private fun load(): RemoteInventoryRefresh = try {
        RemoteInventoryRefresh.read(prefs.getString("mode", null))
    } catch (_: ClassCastException) {
        RemoteInventoryRefresh.MANUAL
    } catch (_: SecurityException) {
        RemoteInventoryRefresh.MANUAL
    }

    fun saveReviewed(reviewed: RemoteInventoryRefresh, mode: RemoteInventoryRefresh): Boolean = synchronized(lock) {
        if (read() != reviewed) return@synchronized false
        unverified = true
        try {
            val saved = prefs.edit().putString("mode", mode.persisted).commit() && load() == mode
            unverified = !saved
            saved
        } catch (_: SecurityException) {
            false
        } finally {
            revision.value++
        }
    }

    companion object {
        val revision = MutableStateFlow(0L)
        private val lock = Any()
        private var unverified = false
    }
}

/** The pollers wait for the persisted choice before sending any automatic read. */
@Composable
internal fun rememberRemoteInventoryRefresh(): RemoteInventoryRefresh? {
    val context = LocalContext.current.applicationContext
    return produceState<RemoteInventoryRefresh?>(null, context) {
        val store = RemoteInventoryRefreshStore(context)
        RemoteInventoryRefreshStore.revision.collect {
            value = withContext(Dispatchers.IO) { store.read() }
        }
    }.value
}

@Composable
internal fun RemoteInventoryRefreshOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember(context) { RemoteInventoryRefreshStore(context) }
    val choice = rememberRemoteInventoryRefresh()
    val coroutine = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Column(modifier.selectableGroup()) {
        Text("Remote transfer refresh", style = MaterialTheme.typography.titleMedium)
        Text("Controls automatic reads of saved and connected remote clients while Transfers is visible. After a failed read, each retry waits twice as long, up to 30 minutes. Adaptive also reads the progress of transfers that are downloading about once a second. Refresh is available under Client status.",
            style = MaterialTheme.typography.bodySmall)
        for (mode in RemoteInventoryRefresh.entries) {
            val selected = choice == mode
            val enabled = choice != null && !saving
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                selected = selected, enabled = enabled, role = Role.RadioButton, onClick = {
                    val reviewed = choice ?: return@selectable
                    if (selected) return@selectable
                    saving = true
                    failed = false
                    coroutine.launch {
                        try {
                            failed = !withContext(Dispatchers.IO) { store.saveReviewed(reviewed, mode) }
                        } finally {
                            saving = false
                        }
                    }
                }), verticalAlignment = Alignment.CenterVertically) {
                RadioButton("RemoteInventoryRefresh.1", selected = selected, enabled = enabled, onClick = null, modifier = Modifier.padding(end = 10.dp))
                Text(mode.label)
            }
        }
        if (failed) Text("Could not save the remote refresh setting.", color = MaterialTheme.colorScheme.error)
    }
}
