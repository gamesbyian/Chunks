package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberBroadChangeGate
import android.app.Activity
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.EnvironmentCapabilitySnapshot
import io.github.gamesbyian.chunks.model.EnvironmentOperation
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferCatalog
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferDeviceAuthenticator
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteStallEvidence
import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.UnifiedBatchLifecycle
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.describe
import io.github.gamesbyian.chunks.model.toLifecycleReply
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

// A2611-02: the Combined screen's row, batch and text helpers, moved unchanged out of CombinedTransfersScreen.kt.
/** Locate the selected exact-job batch review after variable disclosure items.
 * Changes in the leading LazyColumn item order must update this helper and test.
 */
internal fun combinedBatchItemIndex(
    addVisible: Boolean,
    filterOptionsVisible: Boolean,
    sortOptionsVisible: Boolean,
    headerVisible: Boolean = true
): Int = 2 + (if (headerVisible) 1 else 0) + (if (addVisible) 1 else 0) +
    (if (filterOptionsVisible) 3 else 0) +
    (if (sortOptionsVisible) 1 else 0)

/** A confirmed empty engine is distinct from a pending or locked read. */
internal fun localOnlyEmptyInventoryMessage(confirmedCurrent: Boolean): String =
    if (confirmedCurrent) "No transfers on this device yet. Review a torrent to add one."
    else "No verified transfer list is available yet. Saved transfers restore stopped " +
        "when Local Device access is available."

/** Unconditional leading items: header (0), Add destinations (1), batch (2), view (3). */
internal const val COMBINED_ADD_ITEM_KEY = "combined-add-destinations"
internal const val COMBINED_ADD_ITEM_INDEX = 1

/**
 * Save only the exact read-only detail identity across rotation/process recreation.
 * A malformed or obsolete saved value is discarded; command selection is not restored.
 */
internal fun restoreCombinedDetailTarget(saved: List<String>?): UnifiedTransferKey? =
    saved?.takeIf { it.size == 2 }?.let { parts ->
        runCatching { UnifiedTransferKey.restore(EnvironmentId(parts[0]), parts[1]) }.getOrNull()
    }

/** Navigation only. Never transfer selection, receipts or approval from the pending key. */
internal fun boundLocalDetailTarget(
    saved: List<String>?, previous: List<LocalTransferStatus>, fresh: List<LocalTransferStatus>
): ArrayList<String>? {
    val key = restoreCombinedDetailTarget(saved) ?: return null
    if (key.environment != EnvironmentSnapshots.LOCAL || key.identity.v2 != null) return null
    val locator = key.identity.v1 ?: return null
    val pending = previous.singleOrNull { it.infoHash == locator } ?: return null
    if (pending.verifiedV2Identity != null || (pending.metadataKnown && !pending.identityUnresolved) ||
        pending.nativeReviewToken.isBlank() || pending.savePath.isBlank()) return null
    val bound = fresh.singleOrNull { it.infoHash == locator } ?: return null
    val pair = bound.verifiedV2Identity ?: return null
    if (pair.v1 != locator || pair.v2 == null || !bound.metadataKnown || bound.identityUnresolved ||
        bound.nativeReviewToken != pending.nativeReviewToken || bound.savePath != pending.savePath) return null
    return arrayListOf(key.environment.value, UnifiedTransferKey.fromLocal(key.environment, bound).storedIdentity())
}

/**
 * The persistent environment toggle row: every available environment is shown under All;
 * tapping one hides or shows only that environment. Re-selecting every available one returns
 * to dynamic All (so a newly added connection joins it); hiding all is an explicit empty view.
 */
internal fun toggleEnvironmentVisibility(
    scope: EnvironmentViewScope, id: EnvironmentId, available: Set<EnvironmentId>
): EnvironmentViewScope {
    val visible = when (scope) {
        EnvironmentViewScope.All -> available
        is EnvironmentViewScope.Only -> scope.ids
    }
    val next = if (id in visible) visible - id else visible + id
    // A compact chip row is a reversible multi-select, never a blank catalog
    // with all sources implicitly disabled. Retain the final visible source.
    if (next.isEmpty()) return scope
    return if (available.isNotEmpty() && next.containsAll(available)) EnvironmentViewScope.All
        else EnvironmentViewScope.Only(next)
}

/** The global scope chip adds value only with at least four configured environments. */
internal fun shouldShowAllEnvironmentChip(configuredCount: Int): Boolean = configuredCount > 3

/** Compact chip count; unavailable or privacy-locked inventories never masquerade as zero. */
internal fun environmentScopeCount(source: EnvironmentTransferSnapshot?): String = when {
    source == null || source.availability == EnvironmentAvailability.LOCKED -> "?"
    !source.inventoryComplete -> if (source.transfers.isEmpty()) "?" else "${source.transfers.size}+"
    else -> source.transfers.size.toString()
}

/** A confident (automatic or person-chosen) media identity suggests "Title (Year)". */
internal fun identifiedMediaNameSuggestions(
    assignment: io.github.gamesbyian.chunks.media.TransferMediaAssignment?,
    /** The transfer's own name: a comic or magazine match is the series, so its issue comes from here. */
    originalName: String? = null
): List<io.github.gamesbyian.chunks.model.DisplayNameSuggestion> {
    val m = assignment?.takeIf {
        it.state == io.github.gamesbyian.chunks.media.MediaAssignmentState.AUTOMATIC ||
            it.state == io.github.gamesbyian.chunks.media.MediaAssignmentState.CHOSEN_BY_USER
    }?.match?.takeIf { it.kind != io.github.gamesbyian.chunks.media.MediaKind.ADULT } ?: return emptyList()
    val title = m.title.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
    val reason = "Identified media (" + m.attribution.providerName + ")"
    val year = m.year?.let { " ($it)" } ?: ""
    // Library-style names: "Show (Year) - S02E07 - Episode", "Show (Year) - Season 2", "Artist - Album (Year)".
    val person = (m.creatorRefs.firstOrNull { it.id.startsWith("musicbrainz:artist:") || it.id.startsWith("openlibrary:author:") }?.name
        ?: m.creators.firstOrNull())?.trim()?.takeIf { it.isNotEmpty() }
    val part = periodicalPart(m.kind, originalName)
    val styled = when {
        // A magazine's matched year is usually when it was founded, so its issue carries its own date.
        part != null && m.kind == io.github.gamesbyian.chunks.media.MediaKind.MAGAZINE -> "$title$part"
        part != null -> "$title$year$part"
        m.kind.isTv && m.season != null && m.episode != null -> "$title$year - S" + m.season.toString().padStart(2, '0') +
            "E" + m.episode.toString().padStart(2, '0') + (m.episodeTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { " - $it" } ?: "")
        m.kind.isTv && m.season != null -> "$title$year - Season ${m.season}"
        // Matched as the whole show (e.g. anime by absolute number): the transfer's own episode keeps names distinct.
        m.kind.isTv -> "$title$year" + (showPart(originalName) ?: "")
        person != null && m.kind in setOf(io.github.gamesbyian.chunks.media.MediaKind.MUSIC_ALBUM,
            io.github.gamesbyian.chunks.media.MediaKind.BOOK, io.github.gamesbyian.chunks.media.MediaKind.AUDIOBOOK) -> "$person - $title$year"
        else -> "$title$year"
    }.take(200)
    return listOf(styled, "$title$year").distinct().map { io.github.gamesbyian.chunks.model.DisplayNameSuggestion(it, reason) }
}

/**
 * The one issue/volume a comic or magazine transfer holds, from its own name: " v01", " #001",
 * " v02 #007"; for a magazine " - 13 January 2024" or " #310 (2024)". Null when the name has none.
 */
private fun periodicalPart(kind: io.github.gamesbyian.chunks.media.MediaKind, originalName: String?): String? {
    if (originalName == null || (kind != io.github.gamesbyian.chunks.media.MediaKind.COMIC &&
            kind != io.github.gamesbyian.chunks.media.MediaKind.MAGAZINE)) return null
    val r = io.github.gamesbyian.chunks.media.MediaRecognizer.recognize(originalName)
    if (r.kind != kind || "multi-work-pack" in r.ambiguities) return null
    r.issueDate?.takeIf { kind == io.github.gamesbyian.chunks.media.MediaKind.MAGAZINE }?.let { return " - $it" }
    val volume = r.volume?.let { " v" + it.toString().padStart(2, '0') } ?: ""
    val magazine = kind == io.github.gamesbyian.chunks.media.MediaKind.MAGAZINE
    val issue = r.issue?.let { " #" + it.toString().padStart(if (magazine) 1 else 3, '0') } ?: ""
    val part = (volume + issue).ifEmpty { return null }
    return if (magazine) part + (r.year?.let { " ($it)" } ?: "") else part
}

/** " - S01E05", " - 05" (absolute) or " - Season 2" from a TV transfer's own name, for a show-level match. */
private fun showPart(originalName: String?): String? {
    val r = io.github.gamesbyian.chunks.media.MediaRecognizer.recognize(originalName ?: return null)
    if (!r.kind.isTv) return null
    fun two(n: Int) = n.toString().padStart(2, '0')
    return when {
        r.season != null && r.episode != null -> " - S${two(r.season)}E${two(r.episode)}"
        r.absoluteEpisode != null -> " - ${two(r.absoluteEpisode)}"
        r.season != null && "multi-season-pack" !in r.ambiguities -> " - Season ${r.season}"
        else -> null
    }
}

/**
 * rTorrent names a magnet that is still fetching its metadata `<infohash>.meta`. That is a
 * legitimate state, so it is shown, but as a short readable title instead of 45 characters
 * of hex; the full name stays in the accessible label and Details.
 */
internal val META_PLACEHOLDER = Regex("(?i)^([0-9a-f]{40})\\.meta$")
internal val V1_TRANSFER_HASH = Regex("[0-9a-f]{40}")

internal fun compactTransferTitle(name: String): String {
    val meta = META_PLACEHOLDER.matchEntire(name.trim()) ?: return name
    return "Magnet " + meta.groupValues[1].take(8).lowercase() + "… (fetching metadata)"
}

internal fun rowKeyText(key: UnifiedTransferKey): String = key.environment.value + "|" + key.storedIdentity()

/** Compact toggle text: the device, or a server's short profile name without its prefix. */
internal fun environmentToggleName(id: EnvironmentId, label: String): String =
    if (id == EnvironmentSnapshots.LOCAL) "Local"
    else label.removePrefix("Remote · ").trim().ifEmpty { label }

internal fun environmentVisible(scope: EnvironmentViewScope, id: EnvironmentId): Boolean =
    scope == EnvironmentViewScope.All || (scope is EnvironmentViewScope.Only && id in scope.ids)

/** All → only the tapped environment; otherwise toggle, and an emptied subset returns to All. */
internal fun toggleScope(scope: EnvironmentViewScope, id: EnvironmentId): EnvironmentViewScope = when (scope) {
    EnvironmentViewScope.All -> EnvironmentViewScope.Only(setOf(id))
    is EnvironmentViewScope.Only -> {
        val next = if (id in scope.ids) scope.ids - id else scope.ids + id
        if (next.isEmpty()) EnvironmentViewScope.All else EnvironmentViewScope.Only(next)
    }
}

/** Estimate only for a started, size-known, incomplete row with a reported rate. */
internal fun combinedTimeLeft(row: UnifiedTransferObservation): String? {
    if (row.started != true || row.metadataPending == true || row.localQueueWait != null) return null
    val size = row.sizeBytes ?: return null
    val ppm = row.progressPpm ?: return null
    val remaining = size - (size.toDouble() * ppm / 1_000_000).toLong()
    return Units.timeLeft(remaining, row.downloadBytesPerSecond)
}

/** The shared observed state phrase for each row and expert grouping. */
internal fun combinedReportedRowState(row: UnifiedTransferObservation, fresh: Boolean): String =
    // Same words as the local device and rTorrent rows, from observed facts only.
    row.localQueueWait ?: if (row.metadataPending == true) "Fetching metadata" else when (row.started) {
        true -> when {
            // Existing exact-path bytes are being hash-verified before any download
            // (FOREIGN-PARTIAL-TORRENT-RECOVERY P0); the percentage is check progress.
            row.checkingExistingData == true && row.stopsAfterCheck == true -> CHECKING_STAYS_STOPPED
            row.checkingExistingData == true -> "Checking existing data"
            row.progressPpm == 1_000_000 -> "Sharing"
            fresh && (row.downloadBytesPerSecond ?: 0L) > 0L -> "Downloading"
            else -> "Started"
        }
        false -> "Stopped"
        null -> "State unknown"
    }

/** The badge explains its red: "Error" leads, and the reported state stays beside it. */
internal fun combinedRowPill(row: UnifiedTransferObservation, fresh: Boolean): String =
    combinedReportedRowState(row, fresh).let { if (row.hasError) "Error · $it" else it }

/** Text summary of one row; unknown facts are said as unknown, never as zero. */
internal fun combinedRowFacts(row: UnifiedTransferObservation, fresh: Boolean = false): String = listOf(
    combinedReportedRowState(row, fresh),
    row.progressPpm?.let { "${it / 10_000}%" } ?: "Progress unknown",
    row.sizeBytes?.let { Units.bytes(it) } ?: "Size unknown",
    "↓ " + (row.downloadBytesPerSecond?.let { Units.bytes(it) + "/s" } ?: "not reported"),
    "↑ " + (row.uploadBytesPerSecond?.let { Units.bytes(it) + "/s" } ?: "not reported")
).plus(listOfNotNull(combinedTimeLeft(row).takeIf { fresh })).plus(row.ratioThousandths?.let {
    listOf("Ratio " + RatioDisplay.text(it.toLong()))
} ?: emptyList()).joinToString(" · ")

/**
 * The permanently visible row states only the facts useful while scanning.
 * Size/ETA and other details are disclosed by tapping the row. Unknown
 * values remain explicitly unknown; the progress bar supplies the visual.
 */
internal fun combinedCompactRowFacts(row: UnifiedTransferObservation, fresh: Boolean = false): String = listOf(
    combinedReportedRowState(row, fresh),
    row.progressPpm?.let { "${it / 10_000}%" } ?: "Progress unknown",
    "↓ " + (row.downloadBytesPerSecond?.let { Units.bytes(it) + "/s" } ?: "not reported"),
    "↑ " + (row.uploadBytesPerSecond?.let { Units.bytes(it) + "/s" } ?: "not reported"),
    row.ratioThousandths?.let {
        "Ratio " + RatioDisplay.text(it.toLong())
    } ?: "Ratio not reported"
).joinToString(" · ")

private fun Modifier.exactRowRates(row: UnifiedTransferObservation): Modifier = exactValues {
    rate("Download", row.downloadBytesPerSecond)
    rate("Upload", row.uploadBytesPerSecond)
    ratio("Ratio", row.ratioThousandths?.toLong())
}

internal fun Modifier.exactTotals(totals: io.github.gamesbyian.chunks.model.UnifiedTransferTotals): Modifier = exactValues {
    if (!totals.downloadTotalBeyondRange) rate("Live download", totals.downloadBytesPerSecond)
    if (!totals.uploadTotalBeyondRange) rate("Live upload", totals.uploadBytesPerSecond)
}

/** Takes [height] in the layout while the control keeps its full, centred touch target. */
private fun Modifier.overhangHeight(height: androidx.compose.ui.unit.Dp): Modifier = this.layout { measurable, constraints ->
    val control = measurable.measure(constraints.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
    val taken = height.roundToPx()
    layout(control.width, taken) { control.placeRelative(0, (taken - control.height) / 2) }
}

@Composable
internal fun CombinedTransferRow(
    row: UnifiedTransferObservation,
    environmentLabel: String,
    hue: EnvironmentHue?,
    /** Compact unique origin shown in the row; spoken actions keep [environmentLabel]. */
    visibleEnvironmentLabel: String? = null,
    source: EnvironmentTransferSnapshot?,
    /** Null when not selecting. */
    selection: Boolean? = null,
    onSelect: (Boolean) -> Unit = {},
    /** Read-only details are available even for saved, unsigned-in profiles. */
    onDetails: () -> Unit,
    /** Tapping the row body expands it in place; Details stays one tap away. */
    expanded: Boolean = false,
    onToggleExpanded: (() -> Unit)? = null,
    /** What stands below the rates, told whether the card is expanded (see [TransferRowControls]). */
    controls: (@Composable (Boolean) -> Unit)? = null,
    /** The swipe's actions for a screen reader. */
    actions: Modifier = Modifier,
    presentation: TransferRowPresentation = TransferRowPresentation()
) {
    // The compact row expands in place to expose quick controls. Its header Details
    // button opens the one full Details destination for the exact environment/hash.
    // One resolved hue drives rail, dot and text. The neutral fallback has
    // readable contrast on Surface and avoids a grey rail with white label.
    val accent = hue?.let { it.displayColor } ?: ChunksColors.TextSecondary
    val labelColour = accent
    val spacing = when (presentation.density) {
        TransferRowDensity.COMPACT -> 2.dp
        TransferRowDensity.STANDARD -> 4.dp
        TransferRowDensity.ROOMY -> 7.dp
    }
    val collapsedArtworkHeight = when (presentation.density) {
        TransferRowDensity.COMPACT -> 60.dp
        TransferRowDensity.STANDARD -> 72.dp
        TransferRowDensity.ROOMY -> 100.dp
    }
    // The left edge is straight on every card, so the colour bands line up. Only their ends follow the corners.
    val frame = remember(row.key) { TransferShapes.card(row.key) }
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(frame).background(ChunksColors.Surface)) {
        // Colour is supplementary: the exact environment name is always present.
        Box(Modifier.width(6.dp).fillMaxHeight().background(accent))
        val toggle = onToggleExpanded ?: onDetails
        val detailsTag = "${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${row.key.environment.value}.${row.key.infoHash}"
        val rowDetailsTag = if (onToggleExpanded == null) Modifier.testTag(detailsTag) else Modifier
        Column(Modifier.weight(1f).heightIn(min = 48.dp)
            .padding(start = 10.dp, end = 10.dp, top = spacing + 4.dp, bottom = spacing + 4.dp)
            .then(if (selection != null) Modifier.toggleable(selection, role = Role.Checkbox, onValueChange = onSelect)
                .semantics { contentDescription = "Select ${row.displayName} on $environmentLabel" }
            else rowDetailsTag.clickable(role = Role.Button,
                onClickLabel = if (onToggleExpanded == null) "Open full transfer details"
                    else if (expanded) "Collapse transfer" else "Expand transfer controls",
                onClick = toggle)
            .semantics {
                contentDescription = if (onToggleExpanded == null)
                    "Details for ${row.displayName} on $environmentLabel"
                    else "${row.displayName} on $environmentLabel"
                if (onToggleExpanded != null) stateDescription = if (expanded) "Expanded" else "Collapsed"
            }).then(actions),
            verticalArrangement = Arrangement.spacedBy(spacing)) {
            // Intrinsic-height rows cannot query a BoxWithConstraints/SubcomposeLayout.
            // Observe only the available horizontal size, leaving the source-colour rail
            // and right-column intrinsic height free of unsupported measurements.
            val density = LocalDensity.current
            var measuredWidth by remember { mutableStateOf(0.dp) }
            val artMaxWidth = if (measuredWidth > 0.dp)
                minOf(measuredWidth * 0.32f, 112.dp,
                    (measuredWidth - 164.dp).coerceAtLeast(48.dp))
            else 96.dp
            Row(Modifier.fillMaxWidth().onSizeChanged {
                    measuredWidth = with(density) { it.width.toDp() }
                }, verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // The tick lies over the picture's corner, so nothing on the card moves when selecting begins.
                    if (!presentation.textOnly) Box {
                        TransferRowArtwork(row.privateRecordKey, row.originalName,
                            modifier = Modifier.testTag("combined-card-artwork"),
                            hidden = source?.availability == EnvironmentAvailability.LOCKED,
                            height = if (expanded) 100.dp else collapsedArtworkHeight,
                            maxWidth = artMaxWidth)
                        if (selection != null) SelectionMark(selection, Modifier.align(Alignment.TopStart).padding(2.dp))
                    }
                    Column(Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(spacing)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                EnvironmentDot(hue, size = 8)
                // Short profile name beside its colour; the exact server identity stays in
                // the spoken name, Details and Connections.
                Text(environmentToggleName(row.key.environment, visibleEnvironmentLabel ?: environmentLabel),
                    style = MaterialTheme.typography.labelSmall,
                    color = labelColour, fontWeight = FontWeight.Bold,
                    // Enlarged text wraps rather than losing the end of the client's name.
                    maxLines = if (density.fontScale >= 1.3f) 2 else 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 6.dp))
                if (selection != null) {
                    if (presentation.textOnly) SelectionMark(selection, Modifier.overhangHeight(16.dp))
                } else if (onToggleExpanded == null) Text("Details", style = MaterialTheme.typography.labelSmall,
                    color = ChunksColors.TextSecondary)
            }
            // The title has the whole column: nothing shares its line.
            Text(compactTransferTitle(row.displayName), style = TransferTitleStyle, fontSize = 16.sp, lineHeight = 20.sp,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().semantics {
                    contentDescription = row.displayName
                })
            // A time estimate needs a live, complete source; last-known facts never get one.
            val fresh = source?.canClaimCompleteLiveInventory == true
            val status: @Composable () -> Unit = {
                StatusPill(combinedRowPill(row, fresh), combinedStatusTone(row))
                Text(row.progressPpm?.let { "${it / 10_000}%" } ?: "Progress unknown",
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                    modifier = Modifier.exactValues { percent("Progress", row.progressPpm) })
            }
            // Opening Details never toggles the row. Beside the status it keeps its 48dp target
            // without adding height; at large text it takes its own place in the wrapping line.
            val roomy = density.fontScale < 1.3f
            val details: @Composable () -> Unit = {
                if (onToggleExpanded != null) androidx.compose.material3.TextButton(onClick = onDetails,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = (if (roomy) Modifier.overhangHeight(24.dp) else Modifier)
                        .heightIn(min = 48.dp).testTag(detailsTag).semantics {
                        contentDescription = "Details for ${row.displayName} on $environmentLabel"
                    }) { Text("Details", style = MaterialTheme.typography.labelMedium) }
            }
            if (roomy) Row(verticalAlignment = Alignment.CenterVertically) {
                WrapRow(Modifier.weight(1f)) { status() }
                details()
            } else WrapRow { status(); details() }
                    }
                }
            // Progress, rates and controls use the full card width beneath the artwork.
            val fresh = source?.canClaimCompleteLiveInventory == true
            row.progressPpm?.let { ppm ->
                ChunkedProgressBar(
                    progress = ppm / 1_000_000f,
                    modifier = Modifier.fillMaxWidth().testTag("combined-card-progress"),
                    fresh = fresh,
                    // Same colour meaning as the local device and rTorrent cards: green complete, paused stopped.
                    tone = combinedProgressTone(row),
                    chunkEnds = TransferProgressChunks.of(row.privateRecordKey),
                    shape = TransferProgressChunks.shape(row.privateRecordKey)
                )
            }
            TransferMetrics(row.downloadBytesPerSecond, row.uploadBytesPerSecond,
                Modifier.exactRowRates(row), ratioThousandths = row.ratioThousandths?.toLong(),
                showUnreported = true, fresh = fresh)
            CombinedExpertRowFields(row, if (expanded) presentation.fields - statisticsFields else presentation.fields)
            combinedRowFreshnessLabel(source)?.let { warning ->
                Text(warning, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (row.hasError) Text("Needs attention in its own list",
                color = ChunksColors.Red, style = MaterialTheme.typography.bodySmall)
            controls?.invoke(expanded)
        }
    }
}

/**
 * Runs in stable order (environment ID, then hash), not tap order.
 * Leases each selected environment's own mutation gate, runs the pure batch
 * on exactly those adapters, then settles every lease it took. An environment
 * whose gate is busy, awaiting a readback or signed out refuses its items.
 */
internal suspend fun runCombinedLifecycle(
    chosen: Set<UnifiedTransferKey>,
    start: Boolean,
    sources: List<EnvironmentTransferSnapshot>,
    serverLifecycle: CombinedServerLifecycle?,
    serverId: EnvironmentId?,
    /** UI callers must provide the exact authenticated source for command ownership. */
    serverSource: CombinedServerSource? = null,
    localEngine: () -> io.github.gamesbyian.chunks.engine.LocalTorrentEngine? = { LocalEngineHolder.current() },
    nowEpochMillis: () -> Long = { System.currentTimeMillis() },
    /** Old session, privacy or saved-profile review cannot authorize another mutation. */
    reviewStillCurrent: () -> Boolean = { true },
    localStart: (suspend (io.github.gamesbyian.chunks.engine.LocalTorrentEngine, UnifiedTransferKey, String) ->
        io.github.gamesbyian.chunks.engine.LocalCommandOutcome)? = null,
    /** Local Stop can be verified while its independent recovery save is still uncertain. */
    onLocalStopCheckpointUnconfirmed: (String) -> Unit = {},
    /** Saved typed clients that may be changed from here, each already bound to its own account. */
    typed: Map<EnvironmentId, UnifiedBatchLifecycle.Adapter> = emptyMap()
): UnifiedBatchLifecycle.Report {
    // Confirmation can arrive between clock ticks, after the displayed source
    // expired. Re-evaluate it before acquiring any command lane.
    val currentTime = nowEpochMillis()
    val currentSources = sources.map { source ->
        if (source.environment != EnvironmentSnapshots.LOCAL &&
            source.availability == EnvironmentAvailability.LIVE &&
            EnvironmentSnapshots.serverInventoryIsOutOfDate(source.observedAtEpochMillis, currentTime))
            source.copy(availability = EnvironmentAvailability.STALE) else source
    }
    val byKey = currentSources.flatMap { it.transfers }.associateBy { it.key }
    val targets = chosen.sortedWith(compareBy({ it.environment.value }, { it.infoHash }))
        .map { UnifiedBatchLifecycle.Target(it, byKey[it]?.started) }
    // rTorrent supports v1 40-hex hashes. This is a local pre-dispatch
    // refusal, distinct from NOT_FOUND after an actual remote mutation/readback.
    // Key by full Environment+Hash so another account is never implicated.
    val unsupportedServerTargets = targets
        .filter { it.key.environment == serverId &&
            !it.key.infoHash.matches(Regex("[0-9a-f]{40}")) }
        .associate { it.key to "Unsupported rTorrent infohash format; no command was sent" }
    val adapters = HashMap<EnvironmentId, UnifiedBatchLifecycle.Adapter>()
    val refusals = HashMap<EnvironmentId, String>()
    var localLeased = false
    var serverLeased = false
    // Start this monotonic budget with the FIRST completed local Stop, not
    // before slow remote capability checks or unrelated account operations.
    var localStopBudget: io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget? = null
    val expiredReview = "Reviewed session, privacy or profile scope changed; select transfers again"
    try {
        // An unavailable, incomplete or unobserved inventory cannot authorize
        // a batch, so never even acquire its engine's mutation gate. The pure
        // batch still returns an explicit per-transfer refusal.
        val actionable = currentSources.filter { it.canClaimCompleteLiveInventory }
            .map { it.environment }.toSet()
        for (environment in targets.map { it.key.environment }.toSet()) {
            if (environment !in actionable) continue
            if (!reviewStillCurrent()) {
                refusals[environment] = expiredReview
                continue
            }
            if (environment == EnvironmentSnapshots.LOCAL) {
                val engine = localEngine()
                when {
                    engine == null -> refusals[environment] = "local engine is not running"
                    !LocalMutationFence.revision.beginMutation() ->
                        refusals[environment] = "waiting for a fresh local list"
                    else -> {
                        localLeased = true
                        adapters[environment] = UnifiedBatchLifecycle.Adapter { hash, on ->
                            withContext(Dispatchers.IO) {
                                val target = targets.singleOrNull {
                                    it.key.environment == environment && it.key.infoHash == hash
                                }?.key ?: return@withContext LifecycleReply.REFUSED
                                val observation = byKey[target] ?: return@withContext LifecycleReply.REFUSED
                                val row = engine.status(target.identity.legacyLocator())
                                    ?: return@withContext LifecycleReply.REFUSED
                                if (!observation.matchesLocalLifecycle(row) || row.stopped != on)
                                    return@withContext LifecycleReply.REFUSED
                                if (on && localStart != null) return@withContext localStart(
                                    engine, target, row.nativeReviewToken).toLifecycleReply()
                                val command = engine.toggleReviewed(row)
                                val outcome = command.outcome
                                if (!on && outcome == io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED) {
                                    val budget = localStopBudget
                                        ?: io.github.gamesbyian.chunks.model.LocalStoppedCheckpointBudget()
                                            .also { localStopBudget = it }
                                    val saved = budget.confirm(hash) { _, timeout ->
                                        command.status?.let { engine.saveReviewedStop(it, timeout) } == true
                                    }
                                    if (!saved) onLocalStopCheckpointUnconfirmed(hash)
                                }
                                // Failed persistence never changes a VERIFIED Stop into an
                                // unknown command or invites replay of that command.
                                outcome.toLifecycleReply()
                            }
                        }
                    }
                }
            } else if (environment == serverId && serverLifecycle != null) {
                // Pure lifecycle unit fixtures have no real authenticated adapter.
                // Production always supplies serverSource with a bound RPC owner.
                // Even duplicate valid hashes on other numbered routes are refused.
                val bound = serverLifecycle.ownerSession
                val requiresIdentity = serverSource != null || bound != null
                fun ownerMatches(): Boolean = !requiresIdentity ||
                    (bound != null && serverSource?.lifecycle === serverLifecycle &&
                        verifiedCombinedLifecycleOwner(serverSource, serverId) === bound)
                if (!ownerMatches()) {
                    refusals[environment] =
                        "Authenticated rTorrent account does not match this transfer; reconnect and review"
                    continue
                }
                // Capability RPC must use that exact owner, never a crosswired
                // callback that may have captured a foreign session.
                val exactProbe: (suspend () -> io.github.gamesbyian.chunks.rpc.RemoteProbe)? =
                    if (bound == null) serverLifecycle.probe else ({ bound.probe() })
                val capability = serverCapabilities(environment, exactProbe)
                    .decide(EnvironmentOperation.START_STOP, EnvironmentAvailability.LIVE)
                val source = currentSources.first { it.environment == environment }
                // The read-only method probe can suspend while the user changes
                // accounts or locks privacy. Check again before taking a lease.
                if (!reviewStillCurrent())
                    refusals[environment] = expiredReview
                else if (!ownerMatches())
                    refusals[environment] =
                        "Authenticated rTorrent account changed during capability check; review again"
                else if (EnvironmentSnapshots.serverInventoryIsOutOfDate(source.observedAtEpochMillis, nowEpochMillis()))
                    refusals[environment] = "Transfer list is out of date; refresh first"
                else if (!capability.allowed) refusals[environment] = capability.explanation
                else if (!serverLifecycle.begin()) refusals[environment] = "remote client is busy or refreshing"
                else {
                    serverLeased = true
                    adapters[environment] = UnifiedBatchLifecycle.Adapter { hash, on ->
                        // rTorrent identities are v1 only: refuse before any RPC rather than
                        // letting a local validation failure read as an uncertain mutation.
                        if (!hash.matches(Regex("[0-9a-f]{40}")) ||
                            !reviewStillCurrent() || !ownerMatches()) LifecycleReply.REFUSED
                        else (if (bound == null) serverLifecycle.setStarted(hash, on)
                            else bound.setStarted(hash, on)).toLifecycleReply(on)
                    }
                }
            } else typed[environment]?.let { adapters[environment] = it }
                ?: run { refusals[environment] = "only listed here; sign in to this remote client to change it" }
        }
        return UnifiedBatchLifecycle.run(targets, start, currentSources, adapters, refusals,
            // Check at each target, including no-ops, after any previous
            // command or read-only probe may have suspended. A write already
            // sent keeps its own reported result, but no later write escapes
            // a retired session/selection/privacy review.
            sourceIsFresh = { source -> reviewStillCurrent() &&
                (source.environment != serverId || serverSource == null ||
                    verifiedCombinedLifecycleOwner(serverSource, serverId) ===
                        serverLifecycle?.ownerSession) &&
                (source.environment == EnvironmentSnapshots.LOCAL ||
                    !EnvironmentSnapshots.serverInventoryIsOutOfDate(source.observedAtEpochMillis, nowEpochMillis())) },
            preflightRefusals = unsupportedServerTargets)
    } finally {
        if (localLeased) LocalMutationFence.revision.settledMutation()
        if (serverLeased) serverLifecycle?.settled?.invoke()
    }
}

internal suspend fun serverCapabilities(
    environment: EnvironmentId,
    probe: (suspend () -> io.github.gamesbyian.chunks.rpc.RemoteProbe)?
): EnvironmentCapabilitySnapshot {
    if (probe == null) return EnvironmentCapabilities.unprobed(environment)
    return try {
        EnvironmentCapabilities.fromProbe(environment, probe(), System.currentTimeMillis())
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (_: Exception) {
        EnvironmentCapabilities.unprobed(environment)
    }
}

@Composable
internal fun CombinedBatchSection(
    selected: Set<UnifiedTransferKey>,
    visible: Set<UnifiedTransferKey>,
    labels: Map<EnvironmentId, String>,
    running: Boolean,
    result: List<String>,
    onClear: () -> Unit,
    onRun: (Boolean) -> Unit,
    rows: () -> List<io.github.gamesbyian.chunks.model.UnifiedTransferObservation> = { emptyList() },
    onRemove: ((List<io.github.gamesbyian.chunks.model.UnifiedTransferObservation>) -> Unit)? = null,
    /** Whether the less common actions are open. They always are where [onMore] is null. */
    more: Boolean = true,
    onMore: (() -> Unit)? = null
) {
    var confirming by remember(io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision) {
        mutableStateOf<Boolean?>(null)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CombinedBatchFeedback(running = running, outcomes = result)
        if (selected.isEmpty()) return@Column
        val hidden = (selected - visible).size
        // Clear and More move to a line of their own where large text leaves no room beside the count.
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically) {
            Text("${selected.size} selected" + (if (hidden > 0) ", $hidden not shown by the current view" else ""),
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
            TextButton(onClick = { onClear(); confirming = null }, enabled = !running,
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear") }
            if (onMore != null) TextButton(onClick = onMore, modifier = Modifier.heightIn(min = 48.dp).testTag("transfers-selection-more")
                .semantics { stateDescription = if (more) "Expanded" else "Collapsed" }) { Text(if (more) "Fewer actions" else "More actions") }
        }
        ResponsiveActionGroup { actionModifier ->
            OutlinedButton(onClick = { confirming = true }, enabled = !running,
                modifier = actionModifier) { Text("Start…") }
            OutlinedButton(onClick = { confirming = false }, enabled = !running,
                modifier = actionModifier) { Text("Stop…") }
        }
        if (more && onRemove != null) CombinedBatchRemove(selected, rows, running, onRemove)
        val wanted = confirming ?: return@Column
        val confirmBroadChange = rememberBroadChangeGate()
        Text(combinedBatchPreview(wanted, selected, labels), style = MaterialTheme.typography.bodyMedium)
        ResponsiveActionGroup { actionModifier ->
            Button(onClick = { confirmBroadChange(selected.size) { confirming = null; onRun(wanted) } }, enabled = !running,
                modifier = actionModifier) { Text(if (wanted) "Start selected" else "Stop selected") }
            OutlinedButton(onClick = { confirming = null }, modifier = actionModifier) { Text("Cancel") }
        }
    }
}

/** Names every target environment and its count before anything runs. */
internal fun combinedBatchPreview(start: Boolean, selected: Set<UnifiedTransferKey>,
                                  labels: Map<EnvironmentId, String>): String {
    val perEnvironment = selected.groupingBy { it.environment }.eachCount().toList()
        .sortedBy { labels[it.first] ?: it.first.value }
        .joinToString("; ") { (id, n) -> (labels[id] ?: id.value) + ": " + n }
    return (if (start) "Start" else "Stop") + " ${selected.size} selected, one at a time, each only in its own " +
        "client: $perEnvironment. Transfers already in that state are skipped. The first uncertain " +
        "result stops the batch and nothing is retried."
}

internal fun Color.toArgbLong(): Long =
    (((alpha * 255).toInt() shl 24) or ((red * 255).toInt() shl 16) or
        ((green * 255).toInt() shl 8) or (blue * 255).toInt()).toLong() and 0xFFFFFFFFL

/** Decorative identity dot; the environment's name always accompanies it. */
@Composable
internal fun EnvironmentDot(hue: EnvironmentHue?, size: Int = 12) {
    Box(Modifier.size(size.dp).clip(CircleShape)
        .background(hue?.let { it.displayColor } ?: ChunksColors.TextSecondary))
}

/** Live-only totals in words, saying what is unknown or left out. */
/** "Showing 4", or "Showing 1 of 4" when search or a filter narrows the selected environments. */
internal fun combinedShowingText(shown: Int, inSelectedEnvironments: Int): String =
    if (shown >= inSelectedEnvironments) "Showing $shown" else "Showing $shown of $inSelectedEnvironments"

/** One scan-friendly summary above the first card. Only verified LIVE rates contribute.
 * Unknown rates and excluded sources remain visibly qualified, never rendered as live zeros.
 */
internal fun includedClientCount(result: io.github.gamesbyian.chunks.model.UnifiedTransferQueryResult): Int =
    (result.sources.map { it.environment }.toSet() + result.missingSelectedEnvironments).size

internal fun combinedCompactSummaryText(
    shown: Int,
    inSelectedEnvironments: Int,
    totals: io.github.gamesbyian.chunks.model.UnifiedTransferTotals,
    incompleteOrStale: Boolean,
    includedClients: Int
): String {
    val noun = if (inSelectedEnvironments == 1) "transfer" else "transfers"
    val count = if (shown >= inSelectedEnvironments) "$shown $noun"
        else "$shown of $inSelectedEnvironments transfers"
    val down = if (totals.downloadTotalBeyondRange) "above reporting range"
        else Units.bytes(totals.downloadBytesPerSecond) + "/s"
    val up = if (totals.uploadTotalBeyondRange) "above reporting range"
        else Units.bytes(totals.uploadBytesPerSecond) + "/s"
    val warnings = buildList {
        if (totals.rowsWithUnknownRate > 0)
            add("${totals.rowsWithUnknownRate} rates unknown")
        add(if (includedClients == 1) "1 client included" else "$includedClients clients included")
        if (incompleteOrStale) add("some clients incomplete")
    }
    // With every selected source excluded (out of date, offline, locked or
    // incomplete) there is no live rate to report: "Live ↓ 0 B/s" would present
    // last-known rows as measured live zeros.
    val rates = if (totals.liveRows == 0 && totals.excludedEnvironments > 0) "No live rates"
        else "Live ↓ $down · ↑ $up"
    return "$count · $rates" +
        if (warnings.isEmpty()) "" else " · " + warnings.joinToString(" · ")
}

internal fun combinedTotalsText(t: io.github.gamesbyian.chunks.model.UnifiedTransferTotals): String =
    "Live total: ↓ " + (if (t.downloadTotalBeyondRange) "exceeds reporting range"
                         else Units.bytes(t.downloadBytesPerSecond) + "/s") +
        " · ↑ " + (if (t.uploadTotalBeyondRange) "exceeds reporting range"
                    else Units.bytes(t.uploadBytesPerSecond) + "/s") +
        " across ${t.liveRows} transfers" +
        (if (t.rowsWithUnknownRate > 0) " · ${t.rowsWithUnknownRate} with rates not reported" else "") +
        (if (t.excludedEnvironments > 0) " · " + (if (t.excludedEnvironments == 1) "1 client" else "${t.excludedEnvironments} clients") + " excluded (not fully observed)" else "")


/** Progress colour shared with the local device and rTorrent cards; colour is never the only signal. */
internal fun combinedProgressTone(row: UnifiedTransferObservation): ChunksTone = when {
    row.hasError -> ChunksTone.ERROR
    row.started == true && row.checkingExistingData == true -> ChunksTone.CHECKING
    (row.progressPpm ?: 0) >= 1_000_000 -> ChunksTone.COMPLETE
    row.started == false -> ChunksTone.PAUSED
    else -> ChunksTone.ACTIVE
}

/** Status colour: running state first, so a stopped complete transfer reads as stopped. */
internal fun combinedStatusTone(row: UnifiedTransferObservation): ChunksTone = when {
    row.hasError -> ChunksTone.ERROR
    row.started == null || row.localQueueWait != null -> ChunksTone.INACTIVE
    row.started == false -> ChunksTone.PAUSED
    else -> combinedProgressTone(row)
}

/**
 * Exact view-only profile selection. Friendly display names never participate
 * in the scope key, so two servers with the same label remain independent.
 */
internal fun savedProfileViewScope(
    profileId: String,
    knownProfileIds: Set<String>
): EnvironmentViewScope? = profileId.takeIf { it.isNotBlank() && it in knownProfileIds }
    ?.let { EnvironmentViewScope.Only(setOf(EnvironmentId(it))) }
