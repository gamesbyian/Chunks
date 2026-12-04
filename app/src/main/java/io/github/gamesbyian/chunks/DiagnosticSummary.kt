package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * User-reviewed diagnostic summary (REMOTE-INTEGRATIONS-AND-PREFERENCES F14.12). It holds
 * counts and switches only, by construction: the inputs carry no transfer name, hash, path,
 * address, tracker, account or password, so none can leak into the text. Nothing is sent
 * anywhere; the person sees the exact text before choosing to copy it.
 */
internal object DiagnosticSummary {
    data class Facts(
        val appVersion: String,
        val appVersionCode: Long,
        val androidSdk: Int,
        val abis: List<String>,
        /** Null when the device engine is not running. */
        val localStates: List<LocalTransferState>?,
        val localStopped: Int,
        val localWithErrors: Int,
        val dhtOn: Boolean?,
        val discoveryOn: Boolean,
        val lowStorageHoldOn: Boolean,
        val dataLimitOn: Boolean = false,
        /** Coarse free space of the download folder, never the folder itself. */
        val freeBytes: Long?
    )

    /** Only counts and switches are taken from each transfer. */
    fun localCounts(list: List<LocalTransferStatus>?): Triple<List<LocalTransferState>?, Int, Int> =
        if (list == null) Triple(null, 0, 0)
        else Triple(list.map { it.state }, list.count { it.stopped }, list.count { it.error != null })

    fun freeBucket(bytes: Long?): String = when {
        bytes == null || bytes < 0 -> "unknown"
        bytes < GIB -> "under 1 GiB"
        bytes < 10 * GIB -> "1 to 10 GiB"
        bytes < 100 * GIB -> "10 to 100 GiB"
        else -> "over 100 GiB"
    }

    fun text(f: Facts): String = buildString {
        appendLine("Chunks diagnostic summary")
        appendLine("App: ${f.appVersion} (${f.appVersionCode})")
        appendLine("Android API: ${f.androidSdk}; ABIs: ${f.abis.joinToString(", ").ifEmpty { "unknown" }}")
        val states = f.localStates
        if (states == null) appendLine("This device: engine not running")
        else {
            val byState = LocalTransferState.values().mapNotNull { s ->
                states.count { it == s }.takeIf { it > 0 }?.let { "${s.name.lowercase()} $it" }
            }
            appendLine("This device: ${states.size} transfers" +
                (if (byState.isEmpty()) "" else " (" + byState.joinToString(", ") + ")") +
                "; stopped ${f.localStopped}; with errors ${f.localWithErrors}")
        }
        appendLine("DHT: " + when (f.dhtOn) { true -> "on"; false -> "off"; null -> "unknown" })
        appendLine("Discovery: " + if (f.discoveryOn) "on" else "off")
        appendLine("Low-storage hold: " + if (f.lowStorageHoldOn) "on" else "off")
        appendLine("Data limit: " + if (f.dataLimitOn) "on" else "off")
        appendLine("Free space in the download folder: ${freeBucket(f.freeBytes)}")
        append("Not included: transfer names, hashes, files, folders, trackers, addresses, accounts and passwords.")
    }

    private const val GIB = 1024L * 1024 * 1024

    /** Off the main thread. */
    fun collect(context: Context): Facts {
        val info = try { context.packageManager.getPackageInfo(context.packageName, 0) } catch (_: Exception) { null }
        val engine = LocalEngineHolder.current()
        val (states, stopped, errors) = localCounts(try { engine?.list() } catch (_: Exception) { null })
        val free = try { LocalDownloadPlaces.measuredRoot(context)?.usableSpace } catch (_: Exception) { null }
        return Facts(
            appVersion = info?.versionName.orEmpty().ifEmpty { "unknown" },
            appVersionCode = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() } ?: 0,
            androidSdk = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            localStates = states, localStopped = stopped, localWithErrors = errors,
            dhtOn = try { engine?.isDhtEnabled() } catch (_: Exception) { null },
            discoveryOn = try { io.github.gamesbyian.chunks.discovery.DiscoveryRuntime.gate(context).enabled } catch (_: Exception) { false },
            lowStorageHoldOn = try { LocalSpaceGuardStore(context).read().settings.enabled } catch (_: Exception) { false },
            dataLimitOn = try { LocalDataBudgetStore(context).read().settings.enabled } catch (_: Exception) { false },
            freeBytes = free
        )
    }
}

@Composable
internal fun DiagnosticSummaryPanel(collect: (Context) -> DiagnosticSummary.Facts = DiagnosticSummary::collect) {
    val context = LocalContext.current
    var summary by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = {
                busy = true; copied = false
                scope.launch {
                    summary = try {
                        withContext(Dispatchers.IO) { DiagnosticSummary.text(collect(context.applicationContext)) }
                    } finally { busy = false }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TAG)
        ) { Text(if (summary == null) "Review diagnostic summary" else "Refresh diagnostic summary") }
        summary?.let { text ->
            Text("This is everything that would be copied. Nothing is sent; you choose where to paste it.",
                style = MaterialTheme.typography.bodySmall)
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$TAG.text"))
            }
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    copied = try {
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Chunks diagnostic summary", text)); clipboard != null
                    } catch (_: RuntimeException) { false }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.copy")
            ) { Text("Copy summary") }
            if (copied) Text("Copied.", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

private const val TAG = "chunks.options.diagnostic_summary"
