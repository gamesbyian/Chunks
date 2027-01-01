package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalDiagnosticCounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * User-reviewed diagnostic summary (REMOTE-INTEGRATIONS-AND-PREFERENCES F14.12). It holds
 * counts, switches and times only, by construction: the inputs carry no transfer name, hash, path,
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
        val local: LocalDiagnosticCounts?,
        val dhtOn: Boolean?,
        val discoveryOn: Boolean,
        val lowStorageHoldOn: Boolean,
        val dataLimitOn: Boolean = false,
        /** Coarse free space of the download folder, never the folder itself. */
        val freeBytes: Long?,
        val backgroundFaults: List<BackgroundFaults.Entry> = emptyList()
    )

    fun freeBucket(bytes: Long?): String = when {
        bytes == null || bytes < 0 -> tr("common.unknown", "unknown")
        bytes < GIB -> tr("diagnostic_summary.under_1_gib", "under 1 GiB")
        bytes < 10 * GIB -> tr("diagnostic_summary.1_to_10_gib", "1 to 10 GiB")
        bytes < 100 * GIB -> tr("diagnostic_summary.10_to_100_gib", "10 to 100 GiB")
        else -> tr("diagnostic_summary.over_100_gib", "over 100 GiB")
    }

    fun text(f: Facts): String = buildString {
        appendLine(tr("diagnostic_summary.chunks_diagnostic_summary", "Chunks diagnostic summary"))
        appendLine("App: ${f.appVersion} (${f.appVersionCode})")
        appendLine(tr("diagnostic_summary.android_api_abis",
            "Android API: {androidSdk}; ABIs: {abis}",
            f.androidSdk, f.abis.joinToString(", ").ifEmpty { "unknown" }))
        val local = f.local
        if (local == null) appendLine(tr("diagnostic_summary.this_device_engine_not_running", "This device: engine not running"))
        else {
            val byState = LocalTransferState.entries.mapNotNull { state ->
                local.states[state]?.takeIf { it > 0 }?.let { "${state.name.lowercase()} $it" }
            }
            appendLine(tr("diagnostic_summary.this_device_transfers_stopped_with_errors",
                "This device: {valuesSum} transfers{detail}; stopped {stopped}; with errors {errors}",
                local.states.values.sum(), (if (byState.isEmpty()) "" else " (" + byState.joinToString(", ") + ")"), local.stopped, local.errors))
        }
        appendLine("DHT: " + when (f.dhtOn) { true -> "on"; false -> "off"; null -> "unknown" })
        appendLine(tr("diagnostic_summary.discovery_on", "Discovery: {discoveryOn, select, yes {on} other {off}}", f.discoveryOn))
        appendLine(tr("diagnostic_summary.low_storage_hold_on",
            "Low-storage hold: {lowStorageHoldOn, select, yes {on} other {off}}",
            f.lowStorageHoldOn))
        appendLine(tr("diagnostic_summary.data_limit_on", "Data limit: {dataLimitOn, select, yes {on} other {off}}", f.dataLimitOn))
        appendLine(tr("diagnostic_summary.free_space_in_the_download_folder",
            "Free space in the download folder: {freeBucket}",
            freeBucket(f.freeBytes)))
        if (f.backgroundFaults.isEmpty()) appendLine(tr("diagnostic_summary.background_problems_none",
            "Background problems in the last 7 days: none recorded"))
        else {
            appendLine(tr("diagnostic_summary.background_problems", "Background problems in the last 7 days:"))
            f.backgroundFaults.forEach { appendLine("- " + BackgroundFaults.line(it)) }
        }
        append(tr("diagnostic_summary.not_included_transfer_names_hashes_files_folders",
            "Not included: transfer names, hashes, files, folders, trackers, addresses, accounts and passwords."))
    }

    private const val GIB = 1024L * 1024 * 1024

    /** Off the main thread. */
    fun collect(context: Context): Facts {
        val info = try { context.packageManager.getPackageInfo(context.packageName, 0) } catch (_: Exception) { null }
        val engine = LocalEngineHolder.current()
        val free = try { LocalDownloadPlaces.measuredRoot(context)?.usableSpace } catch (_: Exception) { null }
        return Facts(
            appVersion = info?.versionName.orEmpty().ifEmpty { "unknown" },
            appVersionCode = info?.longVersionCode ?: 0,
            androidSdk = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            local = try { engine?.diagnosticCounts() } catch (_: Exception) { null },
            dhtOn = try { engine?.isDhtEnabled() } catch (_: Exception) { null },
            discoveryOn = try { io.github.gamesbyian.chunks.discovery.DiscoveryRuntime.gate(context).enabled } catch (_: Exception) { false },
            lowStorageHoldOn = try { LocalSpaceGuardStore(context).read().settings.enabled } catch (_: Exception) { false },
            dataLimitOn = try { LocalDataBudgetStore(context).read().settings.enabled } catch (_: Exception) { false },
            freeBytes = free,
            backgroundFaults = BackgroundFaults.log(context).read()
        )
    }
}

@Composable
internal fun DiagnosticSummaryPanel(collect: (Context) -> DiagnosticSummary.Facts = DiagnosticSummary::collect) {
    val context = LocalContext.current
    var summary by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = {
                busy = true
                scope.launch {
                    summary = try {
                        withContext(Dispatchers.IO) { DiagnosticSummary.text(collect(context.applicationContext)) }
                    } finally { busy = false }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TAG)
        ) { Text(if (summary == null) tr("diagnostic_summary.review_diagnostic_summary", "Review diagnostic summary") else tr("diagnostic_summary.refresh_diagnostic_summary",
            "Refresh diagnostic summary")) }
        summary?.let { text ->
            Text(tr("diagnostic_summary.this_is_everything_that_would_be_copied",
                "This is everything that would be copied. Nothing is sent; you choose where to paste it."),
                style = MaterialTheme.typography.bodySmall)
            val clipboard = rememberInformationClipboard(text, sensitive = false) { summary == text }
            SelectableInformation(clipboard) {
                Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$TAG.text"))
            }
            OutlinedButton(
                onClick = { clipboard.copy(text) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.copy")
            ) { Text(tr("common.copy_summary", "Copy summary")) }
        }
    }
}

private const val TAG = "chunks.options.diagnostic_summary"
