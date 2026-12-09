package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class RemoteInventoryRefresh(val persisted: String, val label: String, val periodMillis: Long?) {
    ADAPTIVE("adaptive", "Adaptive", 60_000L),
    MANUAL("manual", "Manual", null),
    THIRTY_SECONDS("every_30_seconds", "Every 30 seconds", 30_000L),
    NINETY_SECONDS("every_90_seconds", "Every 90 seconds", 90_000L);

    fun due(loading: Boolean, failed: Boolean, hasListing: Boolean, lastAttempt: Long?, now: Long): Boolean {
        val period = periodMillis ?: return false
        if (loading) return false
        if (!hasListing || lastAttempt == null || now < lastAttempt) return true
        return now - lastAttempt >= if (failed) FAILURE_BACKOFF_MILLIS else period
    }

    companion object {
        const val FAILURE_BACKOFF_MILLIS = 300_000L

        fun read(value: String?): RemoteInventoryRefresh = when (value) {
            null -> ADAPTIVE
            else -> entries.singleOrNull { it.persisted == value } ?: MANUAL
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

    fun save(mode: RemoteInventoryRefresh): Boolean = synchronized(lock) {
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
        Text("Controls automatic reads of saved remote clients and connected Transmission, qBittorrent and Deluge while Transfers is visible. Refresh is available under Client status.",
            style = MaterialTheme.typography.bodySmall)
        for (mode in RemoteInventoryRefresh.entries) {
            val selected = choice == mode
            val enabled = choice != null && !saving
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                selected = selected, enabled = enabled, role = Role.RadioButton, onClick = {
                    if (selected) return@selectable
                    saving = true
                    failed = false
                    coroutine.launch {
                        try {
                            failed = !withContext(Dispatchers.IO) { store.save(mode) }
                        } finally {
                            saving = false
                        }
                    }
                }), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected, enabled = enabled, onClick = null)
                Text(mode.label)
            }
        }
        if (failed) Text("Could not save the remote refresh setting.", color = MaterialTheme.colorScheme.error)
    }
}
