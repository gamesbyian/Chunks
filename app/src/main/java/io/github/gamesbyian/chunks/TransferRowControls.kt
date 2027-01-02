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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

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
private enum class CardShortcut(private val labelMessage: Message, val section: DetailsSection, @DrawableRes val icon: Int, private val spokenMessage: Message,
                                /** Needs its own client connected. Without it the tile turns neutral and the view says why. */
                                val live: Boolean) {
    LIMITS(message("transfer_row_controls.limits", "Limits"), DetailsSection.SPEED, R.drawable.chunks_glyph_speed, message("transfer_row_controls.speed_and_seeding_limits_of",
        "Speed and seeding limits of"), true),
    PRIORITY(message("common.priority", "Priority"), DetailsSection.PRIORITY, R.drawable.chunks_glyph_queue, message("transfer_row_controls.priority_and_queue_of",
        "Priority and queue of"), true),
    FILES(message("common.files", "Files"), DetailsSection.FILES, R.drawable.chunks_glyph_folder, message("transfer_row_controls.files_of", "Files of"), false),
    ORGANIZE(message("common.organize", "Organize"), DetailsSection.COLLECTIONS, R.drawable.chunks_glyph_collection, message("transfer_row_controls.collections_and_labels_of",
        "Collections and labels of"), false),
    /** Takes the place of Organize while the client reports an error. */
    DIAGNOSE(message("common.diagnose", "Diagnose"), DetailsSection.DIAGNOSTICS, R.drawable.chunks_glyph_info, message("transfer_row_controls.find_the_problem_with",
        "Find the problem with"), false);
    val label: String get() = labelMessage.text
    val spoken: String get() = spokenMessage.text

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
 * What stands below a card's progress and rates. Collapsed that is nothing. Expanded it is the supplementary facts and at most six controls. Move,
 * Pin, Remove and Share belong to the swipe, to the card's accessibility actions and to Details, never to these controls.
 */
@Composable
internal fun TransferRowControls(
    row: UnifiedTransferObservation, expanded: Boolean, fresh: Boolean, connected: Boolean,
    recheck: RowRecheck, onRecheck: () -> Unit, notes: List<String>, open: (DetailsSection) -> Unit,
    startStop: @Composable (Modifier) -> Unit
) {
    if (expanded) TransferRowStatistics(row, fresh)
    if (expanded) Column(Modifier.padding(top = 4.dp).testTag(ChunksSemantics.TRANSFER_ROW_QUICK_CONTROLS),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var explained by remember(row.key, recheck) { mutableStateOf(false) }
        CardTiles(buildList {
            add(startStop)
            (CardShortcut.entries - if (row.hasError) CardShortcut.ORGANIZE else CardShortcut.DIAGNOSE).forEach { shortcut ->
                add { cell -> ActionTile(shortcut.label, shortcut.colour, onClick = { open(shortcut.section) },
                    modifier = cell.semantics { contentDescription = "${shortcut.spoken} ${row.displayName}" },
                    icon = shortcut.icon, compact = true, unavailable = shortcut.live && !connected) }
            }
            add { cell -> ActionTile(if (recheck == RowRecheck.Running) tr("common.checking", "Checking…") else tr("common.recheck", "Recheck"), ChunksColors.Yellow,
                onClick = { if (recheck is RowRecheck.Blocked) explained = true else onRecheck() },
                enabled = recheck == RowRecheck.Ready || recheck is RowRecheck.Blocked,
                modifier = cell.semantics { contentDescription = tr("transfer_row_controls.recheck_the_files_of",
                    "Recheck the files of {displayName}",
                    row.displayName) },
                icon = R.drawable.chunks_glyph_refresh, compact = true, unavailable = recheck is RowRecheck.Blocked,
                identity = tr("common.recheck", "Recheck")) }
        })
        if (explained && recheck is RowRecheck.Blocked) Text(recheck.reason, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        val checked = if (row.key.environment == EnvironmentSnapshots.LOCAL)
            localRecheckOwner(row)?.let(LocalDetailsRuns::checkFeedback) else null
        (notes + listOfNotNull(checked)).forEach { Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
    // A collapsed card keeps its height: the activity strip already says so.
    if (expanded && TransferRemovals.run(row.key)?.phase == RemovalPhase.RUNNING) Text(tr("common.removing", "Removing…"),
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
internal fun TransferRowStatistics(row: UnifiedTransferObservation, fresh: Boolean) = WrapRow(gap = 14.dp, lineGap = 4.dp) {
    val added = row.addedAtEpochMillis?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
    CardFact(tr("common.added", "Added"), added, Modifier.exactValues { time(tr("common.added", "Added"), row.addedAtEpochMillis) })
    CardFact(tr("common.size", "Size"), row.sizeBytes?.let(Units::bytes), Modifier.exactValues { bytes(tr("common.size", "Size"), row.sizeBytes) })
    CardFact(tr("common.uploaded", "Uploaded"), row.uploadedBytes?.let(Units::bytes), Modifier.exactValues { bytes(tr("common.uploaded", "Uploaded"), row.uploadedBytes) })
    CardFact(tr("common.peers_2", "Peers"), row.peers?.toString())
    row.finishedIn?.let { CardFact(tr("transfer_row_controls.finished_in", "Finished in"), it) }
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
            append(value ?: tr("common.not_reported", "not reported")) }
    }, modifier, color = ChunksColors.TextSecondary, style = MaterialTheme.typography.bodySmall)

/** The swipe's actions for a screen reader, on the card itself. Each opens exactly what the swipe's own tile opens. */
internal fun Modifier.transferRowActions(enabled: Boolean, pin: TransferPin, onReview: (TransferRowReview) -> Unit): Modifier =
    if (!enabled) this else semantics {
        fun review(it: TransferRowReview) = CustomAccessibilityAction(it.label) { onReview(it); true }
        customActions = listOf(review(TransferRowReview.MOVE), CustomAccessibilityAction(pinLabel(pin)) { pin.toggle(); true },
            review(TransferRowReview.REMOVE), review(TransferRowReview.SHARE))
    }

/** Whether this card's Recheck can be sent, by the same rules as the one in Details. */
internal fun rowRecheck(row: UnifiedTransferObservation, connected: Boolean, running: Boolean, busy: Boolean): RowRecheck {
    val local = row.key.environment == EnvironmentSnapshots.LOCAL
    val owner = if (local) localRecheckOwner(row) else null
    return when {
        running || row.checkingExistingData == true || owner != null && LocalDetailsRuns.checking(owner) -> RowRecheck.Running
        !connected -> RowRecheck.Blocked(if (local) tr("transfer_row_controls.open_transfers_on_this_device_first_then",
            "Open transfers on this device first, then recheck its files.")
            else tr("transfer_row_controls.connect_to_this_remote_client_in_connections",
                "Connect to this remote client in Connections to recheck its files."))
        row.metadataPending == true -> RowRecheck.Blocked(tr("transfer_row_controls.the_file_list_has_not_arrived_yet",
            "The file list has not arrived yet, so there is nothing to check."))
        local && row.started != false -> RowRecheck.Blocked(tr("common.stop_this_transfer_first_then_recheck_its",
            "Stop this transfer first, then recheck its files."))
        local && owner == null -> RowRecheck.Blocked(tr("transfer_row_controls.this_transfers_files_are_not_known_yet",
            "This transfer's files are not known yet. Refresh the list first."))
        busy -> RowRecheck.Busy
        else -> RowRecheck.Ready
    }
}
