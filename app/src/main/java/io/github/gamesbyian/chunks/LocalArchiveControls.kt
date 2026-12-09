package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

@Composable
internal fun LocalArchiveOptions(headingModifier: Modifier = Modifier, reviewVisible: () -> Boolean = { true }) {
    val app = LocalContext.current.applicationContext
    val settings = remember(app) { LocalArchiveAutomaticSettings(app) }
    var values by remember { mutableStateOf<LocalArchiveAutomaticSettings.Values?>(null) }
    var available by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val visible = reviewVisible()
    LaunchedEffect(visible) { if (!visible) reviewing = false }
    LaunchedEffect(settings) {
        withContext(Dispatchers.IO) { LocalRarAndroidWorker.packaged(app) to settings.read() }.let {
            available = it.first
            values = it.second
        }
    }
    fun save(next: LocalArchiveAutomaticSettings.Values) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                val confirmed = withContext(Dispatchers.IO) { settings.save(next) && settings.read() == next }
                failed = !confirmed
                if (confirmed) values = next
            } finally { saving = false }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Archive extraction on this device", modifier = headingModifier,
            style = MaterialTheme.typography.titleMedium)
        val selected = values ?: return@Column
        val packaged = available ?: return@Column
        val editable = packaged && !saving && !reviewing
        BackHandler(reviewing && visible) { reviewing = false }
        ArchiveSwitch("Auto-extract archives", selected.enabled, editable) { save(selected.copy(enabled = it)) }
        ArchiveSwitch("Extract completed archives before torrent finishes", selected.enabled && selected.early,
            editable && selected.enabled) { save(selected.copy(early = it)) }
        Text(if (!packaged) "This build does not include the Local RAR worker."
            else "Approve automatic extraction in a Local transfer’s RAR review. It pauses when Local privacy locking is enabled. Output goes to Downloads/Chunks Exports.",
            style = MaterialTheme.typography.bodySmall)
        if (failed) Text("Could not confirm the archive settings.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (reviewing) {
            val report = archiveTimingReport(selected, packaged)
            val clipboard = rememberInformationClipboard(report, sensitive = true) {
                reviewVisible() && reviewing && !saving && !failed && values == selected && settings.read() == selected
            }
            SelectableInformation(clipboard) { Text(report) }
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Copy archive timing settings")
            }
            OutlinedButton(onClick = { reviewing = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Done reviewing archive timing")
            }
        } else {
            OutlinedButton(onClick = { reviewing = true }, enabled = !saving && !failed,
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Review archive timing settings")
            }
        }
    }
}

internal fun archiveTimingReport(saved: LocalArchiveAutomaticSettings.Values, workerAvailable: Boolean): String {
    val timing = when {
        !workerAvailable -> "Unavailable in this build"
        !saved.enabled -> "Off"
        saved.early -> "Before or after the torrent finishes"
        else -> "After the torrent finishes"
    }
    return listOf(
        "Local RAR worker · " + if (workerAvailable) "Available" else "Unavailable",
        "Saved automatic extraction · " + if (saved.enabled) "On" else "Off",
        "Saved early extraction · " + if (saved.early) "On" else "Off",
        "Timing for approved transfers · $timing"
    ).joinToString("\n")
}

@Composable
private fun ArchiveSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
        value = checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun LocalArchiveTransferActions(
    review: LocalArchiveInventory.Review, candidate: RarVolumeCandidates.Candidate, engine: () -> LocalDetailsPort?
) {
    val app = LocalContext.current.applicationContext
    val settings = remember(app) { LocalArchiveAutomaticSettings(app) }
    var available by remember { mutableStateOf(false) }
    var approved by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(settings, review) {
        withContext(Dispatchers.IO) {
            LocalRarAndroidWorker.packaged(app) to settings.approved(review.infoHash, review.savePath, review.nativeToken)
        }.let { (capability, approval) -> available = capability; approved = approval }
    }
    if (!available) return
    Text("Extracted files go to Downloads/Chunks Exports. Source archive volumes stay available for seeding.",
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(
        onClick = {
            busy = true
            scope.launch {
                try {
                    val result = runInterruptible(Dispatchers.IO) {
                        engine()?.extractArchive(app, review, candidate) ?: LocalRarDownloadsExtraction.Outcome.Refused
                    }
                    message = when (result) {
                        is LocalRarDownloadsExtraction.Outcome.Published -> "Extracted and verified in Downloads/Chunks Exports."
                        is LocalRarDownloadsExtraction.Outcome.PreviouslyPublished -> "A previous verified extraction is already in Downloads/Chunks Exports."
                        is LocalRarDownloadsExtraction.Outcome.NeedsAttention -> "An extraction receipt needs review. Chunks kept the original volumes."
                        LocalRarDownloadsExtraction.Outcome.Refused -> "This archive could not be extracted within the supported format or safety limits."
                    }
                } finally { busy = false }
            }
        },
        enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    ) { Text("Extract now") }
    ArchiveSwitch("Allow automatic extraction for this transfer", approved, !busy) { next ->
        busy = true
        scope.launch {
            try {
                val saved = runInterruptible(Dispatchers.IO) {
                    val current = engine()?.status(review.infoHash)
                    (!next || (current?.nativeReviewToken == review.nativeToken && current.savePath == review.savePath)) &&
                        settings.setApproved(review.infoHash, review.savePath, review.nativeToken, next)
                }
                if (saved) approved = next
                else message = "Could not confirm the extraction approval."
            } finally { busy = false }
        }
    }
    Text("Review automatic extraction again after the Local engine restarts or this transfer is added again.",
        style = MaterialTheme.typography.bodySmall)
    if (busy) Text("Checking the archive operation…")
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

@Composable
internal fun LocalArchiveAutomaticObservation(
    inventory: List<LocalTransferStatus>, acceptedAt: Long, stale: Boolean
) {
    val app = LocalContext.current.applicationContext
    val screen = rememberCoroutineScope()
    LaunchedEffect(acceptedAt, stale) {
        if (acceptedAt == 0L || stale) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            LocalEngineHolder.current()?.let { engine ->
                LocalArchiveAutomaticRunner.observe(app, engine, inventory) { screen.isActive }
            }
        }
    }
}
