package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.Units
import java.text.DateFormat
import java.util.Date

/**
 * A request to open one transfer's Details at one view, from a control of its card. It holds presentation only: the
 * view asks its own client and keeps every review and consent of its own.
 */
internal object DetailsShortcut {
    data class Request(val key: UnifiedTransferKey, val section: DetailsSection)

    var pending by mutableStateOf<Request?>(null)
        private set

    fun open(key: UnifiedTransferKey, section: DetailsSection) { pending = Request(key, section) }
    fun finish(request: Request) { if (pending === request) pending = null }
    fun forget() { pending = null }
}

/** The views an expanded card opens directly. */
private enum class CardShortcut(val label: String, val section: DetailsSection, @DrawableRes val icon: Int, val spoken: String,
                                /** Needs its own client connected. Without it the tile turns neutral and the view says why. */
                                val live: Boolean) {
    LIMITS("Limits", DetailsSection.SPEED, R.drawable.chunks_glyph_speed, "Speed and seeding limits of", true),
    PRIORITY("Priority", DetailsSection.PRIORITY, R.drawable.chunks_glyph_queue, "Priority and queue of", true),
    FILES("Files", DetailsSection.FILES, R.drawable.chunks_glyph_folder, "Files of", false),
    ORGANIZE("Organize", DetailsSection.COLLECTIONS, R.drawable.chunks_glyph_collection, "Collections and labels of", false),
    /** Takes the place of Organize while the client reports an error. */
    DIAGNOSE("Diagnose", DetailsSection.DIAGNOSTICS, R.drawable.chunks_glyph_info, "Find the problem with", false);

    val colour: Color get() = when (this) {
        LIMITS -> ChunksColors.Blue
        PRIORITY -> ChunksColors.Pink
        FILES -> ChunksColors.Cyan
        ORGANIZE -> ChunksColors.PurpleLight
        DIAGNOSE -> ChunksColors.Orange
    }
}

/** What Recheck of one card can do now. */
internal sealed interface RowRecheck {
    data object Ready : RowRecheck
    data object Running : RowRecheck
    /** Something else is changing this list. */
    data object Busy : RowRecheck
    /** Pressing it only says this. */
    data class Blocked(val reason: String) : RowRecheck
}

/**
 * What stands below a card's progress and rates. Collapsed that is nothing, except the removal that a swipe asked for
 * and its result, so the list keeps its place. Expanded it is the supplementary facts and at most six controls. Move,
 * Remove and Share belong to the swipe, to the card's accessibility actions and to Details, never to these controls.
 */
@Composable
internal fun TransferRowControls(
    row: UnifiedTransferObservation, expanded: Boolean, fresh: Boolean, connected: Boolean, removal: RemovalHost,
    recheck: RowRecheck, onRecheck: () -> Unit, notes: List<String>, open: (DetailsSection) -> Unit,
    startStop: @Composable (Modifier) -> Unit
) {
    if (expanded) TransferRowStatistics(row, fresh)
    if (removalChoosing(row.key, removal.asking(row.key))) HostedRemoveControl(removal, row, Modifier.fillMaxWidth())
    else if (expanded) Column(Modifier.padding(top = 4.dp).testTag(ChunksSemantics.TRANSFER_ROW_QUICK_CONTROLS),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var explained by remember(row.key, recheck) { mutableStateOf(false) }
        CardTiles(buildList {
            add(startStop)
            (CardShortcut.entries - if (row.hasError) CardShortcut.ORGANIZE else CardShortcut.DIAGNOSE).forEach { shortcut ->
                add { cell -> ActionTile(shortcut.label, shortcut.colour, onClick = { open(shortcut.section) },
                    modifier = cell.semantics { contentDescription = "${shortcut.spoken} ${row.displayName}" },
                    icon = shortcut.icon, compact = true, unavailable = shortcut.live && !connected) }
            }
            add { cell -> ActionTile(if (recheck == RowRecheck.Running) "Checking…" else "Recheck", ChunksColors.Yellow,
                onClick = { if (recheck is RowRecheck.Blocked) explained = true else onRecheck() },
                enabled = recheck == RowRecheck.Ready || recheck is RowRecheck.Blocked,
                modifier = cell.semantics { contentDescription = "Recheck the files of ${row.displayName}" },
                icon = R.drawable.chunks_glyph_refresh, compact = true, unavailable = recheck is RowRecheck.Blocked,
                identity = "Recheck") }
        })
        if (explained && recheck is RowRecheck.Blocked) Text(recheck.reason, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val checked = if (row.key.environment == EnvironmentSnapshots.LOCAL)
            localRecheckId(row)?.let { LocalRecheckRuns.outcomes[it] } else null
        (notes + listOfNotNull(checked)).forEach { Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
    if (TransferRemovals.run(row.key)?.phase == RemovalPhase.RUNNING) Text("Removing…",
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/** Three across, or two with large text. Plain rows, because the card measures its own intrinsic height. */
@Composable
private fun CardTiles(tiles: List<@Composable (Modifier) -> Unit>) {
    val across = if (LocalDensity.current.fontScale >= 1.3f) 2 else 3
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.chunked(across).forEach { line ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                line.forEach { it(Modifier.weight(1f).fillMaxHeight()) }
            }
        }
    }
}

/** Fields that the expanded card always shows, so a chosen one is not shown twice. */
internal val statisticsFields = setOf(TransferRowField.ADDED_DATE, TransferRowField.CONNECTED_PEERS)

/** Facts beyond the collapsed card, as its client reports them. A time estimate shows only while one can be made. */
@Composable
private fun TransferRowStatistics(row: UnifiedTransferObservation, fresh: Boolean) = WrapRow(gap = 14.dp, lineGap = 4.dp) {
    val added = row.addedAtEpochMillis?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
    CardFact("Added", added, Modifier.exactValues { time("Added", row.addedAtEpochMillis) })
    CardFact("Size", row.sizeBytes?.let(Units::bytes), Modifier.exactValues { bytes("Size", row.sizeBytes) })
    CardFact("Uploaded", row.uploadedBytes?.let(Units::bytes), Modifier.exactValues { bytes("Uploaded", row.uploadedBytes) })
    CardFact("Peers", row.peers?.toString())
    row.finishedIn?.let { CardFact("Finished in", it) }
    combinedTimeLeft(row, fresh)?.let { CardFact("ETA", it.removeSuffix(" left")) }
}

/** Estimate only for a started, size-known, incomplete row with a reported rate. */
internal fun combinedTimeLeft(row: UnifiedTransferObservation, fresh: Boolean): String? {
    if (!fresh || row.started != true || row.metadataPending == true || row.localQueueWait != null) return null
    val size = row.sizeBytes ?: return null
    val ppm = row.progressPpm ?: return null
    val remaining = size - (size.toDouble() * ppm / 1_000_000).toLong()
    return Units.timeLeft(remaining, row.downloadBytesPerSecond)
}

/** How long this transfer took, by its own client's dates. See [Units.finishedIn]. */
internal val UnifiedTransferObservation.finishedIn: String?
    get() = Units.finishedIn(addedAtEpochMillis, finishedAtEpochMillis, progressPpm)

@Composable
private fun CardFact(name: String, value: String?, modifier: Modifier = Modifier) =
    Text(buildAnnotatedString {
        append("$name ")
        withStyle(SpanStyle(color = ChunksColors.Text, fontWeight = if (value == null) null else FontWeight.SemiBold)) {
            append(value ?: "not reported") }
    }, modifier, color = ChunksColors.TextSecondary, style = MaterialTheme.typography.bodySmall)

/** The swipe's actions for a screen reader, on the card itself. Each opens exactly what the swipe's own tile opens. */
internal fun Modifier.transferRowActions(enabled: Boolean, onReview: (TransferRowReview) -> Unit): Modifier =
    if (!enabled) this else semantics {
        customActions = TransferRowReview.entries.map { CustomAccessibilityAction(it.label) { onReview(it); true } }
    }

/** Whether this card's Recheck can be sent, by the same rules as the one in Details. */
internal fun rowRecheck(row: UnifiedTransferObservation, connected: Boolean, running: Boolean, busy: Boolean): RowRecheck {
    val local = row.key.environment == EnvironmentSnapshots.LOCAL
    return when {
        running || row.checkingExistingData == true || local && LocalRecheckRuns.running[localRecheckId(row)] == true -> RowRecheck.Running
        !connected -> RowRecheck.Blocked(if (local) "Open transfers on this device first, then recheck its files."
            else "Connect to this remote client in Connections to recheck its files.")
        row.metadataPending == true -> RowRecheck.Blocked("The file list has not arrived yet, so there is nothing to check.")
        local && row.started != false -> RowRecheck.Blocked("Stop this transfer first, then recheck its files.")
        local && localRecheckId(row) == null -> RowRecheck.Blocked("This transfer's files are not known yet. Refresh the list first.")
        busy -> RowRecheck.Busy
        else -> RowRecheck.Ready
    }
}

/** The exact registration and folder a check on this device belongs to, shared with Details; null while either is unknown. */
internal fun localRecheckId(row: UnifiedTransferObservation): String? {
    val token = row.localRegistration?.takeIf { it.isNotBlank() } ?: return null
    val place = row.reportedSaveFolder?.takeIf { it.isNotBlank() } ?: return null
    return if (row.localIdentityUnresolved || row.metadataPending != false) null
        else row.key.storedIdentity() + "/" + token + "/" + place
}
