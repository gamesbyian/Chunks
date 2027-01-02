package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.Units
import kotlin.math.roundToInt
import io.github.gamesbyian.chunks.l10n.tr

private val StripeWidth = 6.dp
internal val TransferSummaryTitleSize = 15.sp
internal val TransferSummaryTitleLine = 19.sp

/** The one style of every number and word under a card's bar, so none of them competes with the title. */
private val StatisticStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)

/** A row's artwork is at least this tall. It grows with its card's text, never with an expanded card's controls. */
private fun leastArtworkHeight(density: TransferRowDensity, larger: Boolean): Dp = when (density) {
    TransferRowDensity.COMPACT -> 60.dp
    TransferRowDensity.STANDARD -> 72.dp
    TransferRowDensity.ROOMY -> 100.dp
} * if (larger) 1.25f else 1f

private fun cardSpacing(density: TransferRowDensity): Dp = when (density) {
    TransferRowDensity.COMPACT -> 3.dp
    TransferRowDensity.STANDARD -> 5.dp
    TransferRowDensity.ROOMY -> 8.dp
}

/**
 * The card of every transfer list. Its body expands in place and holds the artwork, title, bar and statistics, then the
 * expanded controls. Below a rule, its whole last row opens the one full Details destination of this exact transfer.
 */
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
    /** What stands below the statistics, told whether the card is expanded (see [TransferRowControls]). */
    controls: (@Composable (Boolean) -> Unit)? = null,
    /** The swipe's actions for a screen reader. */
    actions: Modifier = Modifier,
    presentation: TransferRowPresentation = TransferRowPresentation(),
    onStartSelection: (() -> Unit)? = null
) {
    val spacing = cardSpacing(presentation.density)
    val frame = remember(row.key) { TransferShapes.card(row.key) }
    val spoken = tr("combined_transfer_card.on", "{displayName} on {environmentLabel}", row.displayName, environmentLabel)
    // While selecting, the whole card is one choice, and Details keeps its place without acting.
    val choose = if (selection == null) Modifier else Modifier
        .toggleable(selection, role = Role.Checkbox, onValueChange = onSelect)
        .semantics { contentDescription = tr("combined_transfer_card.select", "Select {spoken}", spoken) }
    // The card brings its own ink, whatever ground it lies on.
    CompositionLocalProvider(LocalContentColor provides ChunksColors.Text) {
    Column(Modifier.fillMaxWidth().clip(frame).background(ChunksColors.Surface).clientStripe(hue).then(choose)) {
        val open = if (selection != null) Modifier else Modifier
            .combinedClickable(role = Role.Button, onLongClick = onStartSelection,
                onLongClickLabel = onStartSelection?.let { tr("combined_transfer_card.select_for_batch", "Select transfer for a batch") },
                onClickLabel = if (onToggleExpanded == null) tr("combined_transfer_card.open_full_transfer_details",
                "Open full transfer details")
                else if (expanded) tr("combined_transfer_card.collapse_transfer", "Collapse transfer") else tr("combined_transfer_card.expand_transfer_controls",
                    "Expand transfer controls"), onClick = onToggleExpanded ?: onDetails)
            .semantics {
                contentDescription = if (onToggleExpanded == null) tr("combined_transfer_card.open", "Open {spoken}", spoken) else spoken
                if (onToggleExpanded != null) stateDescription = if (expanded) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
            }.then(actions)
        Column(Modifier.fillMaxWidth().then(open).heightIn(min = 48.dp)
            .padding(start = 10.dp, end = 10.dp, top = spacing + 5.dp, bottom = spacing + 4.dp),
            verticalArrangement = Arrangement.spacedBy(spacing)) {
            CardSummary(row, hue, visibleEnvironmentLabel ?: environmentLabel, source, selection, presentation, spacing)
            CombinedExpertRowFields(row, if (expanded) presentation.fields - statisticsFields else presentation.fields)
            combinedRowFreshnessLabel(source)?.let { warning ->
                Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (row.hasError) Text(tr("combined_transfer_card.needs_attention_in_its_own_list", "Needs attention in its own list"),
                color = ChunksColors.Red, style = MaterialTheme.typography.bodySmall)
            controls?.invoke(expanded)
        }
        val tag = "${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${row.key.environment.value}.${row.key.infoHash}"
        CardDetails(if (selection != null) Modifier else Modifier.testTag(tag)
            .clickable(role = Role.Button, onClickLabel = tr("combined_transfer_card.open_full_transfer_details",
                "Open full transfer details"), onClick = onDetails)
            .semantics { contentDescription = tr("combined_transfer_card.details_for", "Details for {spoken}", spoken) })
    }
    }
}

/** The client's colour along the card's straight left edge. Without it the card has no gutter for it either. */
@Composable
private fun Modifier.clientStripe(hue: EnvironmentHue?): Modifier {
    if (!DisplayOption.CLIENT_STRIPE.on) return this
    val colour = hue?.displayColor ?: ChunksColors.TextSecondary
    return drawBehind {
        val width = StripeWidth.toPx()
        drawRect(colour, Offset(if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f, 0f), Size(width, size.height))
    }.padding(start = StripeWidth)
}

/** The card's own last row: a rule and the word. All of it is the target, and it never overlaps the body. */
@Composable
private fun CardDetails(open: Modifier) {
    Box(Modifier.fillMaxWidth().then(open)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(ChunksColors.Muted))
        Text(tr("combined_transfer_card.details", "Details"), Modifier.align(Alignment.Center).padding(top = 7.dp, bottom = 7.dp), style = StatisticStyle,
            color = ColourRole.ACCENT.color, textAlign = TextAlign.Center)
    }
}

/** What a collapsed card shows above its rule, unchanged when it expands. */
@Composable
private fun CardSummary(
    row: UnifiedTransferObservation, hue: EnvironmentHue?, client: String, source: EnvironmentTransferSnapshot?,
    selection: Boolean?, presentation: TransferRowPresentation, spacing: Dp
) {
    val facts: @Composable () -> Unit = {
        // A time estimate needs a live, complete source; last-known facts never get one.
        val fresh = source?.canClaimCompleteLiveInventory == true
        TransferCoreSummary(row, hue, client, fresh, spacing, reserveTitle = !presentation.textOnly) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(compactTransferTitle(row.displayName), style = TransferTitleStyle, fontSize = TransferSummaryTitleSize,
                    lineHeight = TransferSummaryTitleLine, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).semantics { contentDescription = row.displayName })
                if (selection != null && presentation.textOnly) SelectionMark(selection, Modifier.overhangHeight(19.dp))
            }
        }
    }
    if (presentation.textOnly) return facts()
    ArtworkBesideSummary(presentation.density, artwork = {
        // The tick lies over the picture's corner, so nothing on the card moves when selecting begins.
        Box {
            TransferRowArtwork(row.privateRecordKey, row.originalName, modifier = Modifier.testTag("combined-card-artwork"),
                hidden = source?.availability == EnvironmentAvailability.LOCKED, fill = true)
            if (selection != null) SelectionMark(selection, Modifier.align(Alignment.TopStart).padding(2.dp))
        }
    }, facts)
}

/** The picture in its column at the left of a transfer's summary, on its card and in its Details. */
@Composable
internal fun ArtworkBesideSummary(density: TransferRowDensity, artwork: @Composable () -> Unit, summary: @Composable () -> Unit,
                                  /** The picture stays where it is while a part of the summary unfolds. */
                                  steady: Boolean = false) {
    val least = leastArtworkHeight(density, largerListArtwork())
    Layout({ artwork(); summary() }, Modifier.fillMaxWidth(), remember(least, steady) { artworkBesideFacts(least, steady) })
}

/**
 * Title, bar and statistics: the one summary of a transfer, on its card and in its Details. [reserveTitle] keeps the
 * room of a two-line title, which a card or Details with artwork beside it does.
 */
@Composable
internal fun TransferCoreSummary(
    row: UnifiedTransferObservation, hue: EnvironmentHue?, client: String, fresh: Boolean,
    spacing: Dp = cardSpacing(TransferRowDensity.STANDARD), reserveTitle: Boolean = true,
    /** Details always says which client; the cards can hide it. */
    nameClient: Boolean = DisplayOption.CLIENT_NAME.on,
    /** Details says what the media is between the name and the bar. */
    belowTitle: (@Composable () -> Unit)? = null, title: @Composable () -> Unit
) {
    val all: @Composable () -> Unit = {
        title()
        belowTitle?.invoke()
        CardProgress(row, fresh)
        CardStatistics(row, hue, client, fresh, nameClient)
    }
    if (reserveTitle) Layout(all, measurePolicy = remember(spacing) { roomForTwoTitleLines(spacing) })
    else Column(verticalArrangement = Arrangement.spacedBy(spacing)) { all() }
}

/**
 * The title and what follows it, together at the top. A card with artwork is as tall for a title of one line as for one
 * of two, so the picture keeps its size; the unused line is left below the last of them.
 */
private fun roomForTwoTitleLines(spacing: Dp) = object : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val gap = spacing.roundToPx()
        val placed = measurables.map { it.measure(constraints.copy(minWidth = constraints.maxWidth, minHeight = 0)) }
        val spare = (TransferSummaryTitleLine.roundToPx() * 2 - placed.first().height).coerceAtLeast(0)
        val height = placed.sumOf { it.height } + gap * (placed.size - 1) + spare
        return layout(constraints.maxWidth, maxOf(height, constraints.minHeight)) {
            var y = 0
            placed.forEach { it.placeRelative(0, y); y += it.height + gap }
        }
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
        measurables.mapIndexed { index, part ->
            part.minIntrinsicHeight(width).let { if (index == 0) maxOf(it, TransferSummaryTitleLine.roundToPx() * 2) else it }
        }.sum() + spacing.roundToPx() * (measurables.size - 1)
}

/**
 * The picture beside the facts, as tall as they are and at least [least], at its own proportions. A wide one is held to
 * a third of the card and is then as much shorter.
 */
private fun artworkBesideFacts(least: Dp, steady: Boolean) = MeasurePolicy { (artwork, facts), constraints ->
    val gap = 10.dp.roundToPx()
    val width = constraints.maxWidth
    val most = minOf(width * .32f, 112.dp.toPx(), (width - 164.dp.toPx()).coerceAtLeast(48.dp.toPx()))
    val tall = artwork.maxIntrinsicHeight(Constraints.Infinity).coerceAtLeast(1)
    val proportion = artwork.maxIntrinsicWidth(Constraints.Infinity).toFloat() / tall
    fun widthAt(height: Int) = minOf(height * proportion, most).roundToInt().coerceAtLeast(1)
    val start = least.roundToPx()
    val height = maxOf(start, facts.minIntrinsicHeight(width - widthAt(start) - gap))
    val across = widthAt(height)
    val words = facts.measure(Constraints.fixedWidth(width - across - gap).copy(minHeight = height))
    val picture = artwork.measure(Constraints.fixed(across, minOf(height, (across / proportion).roundToInt()).coerceAtLeast(1)))
    layout(width, words.height) {
        picture.placeRelative(0, ((if (steady) height else words.height) - picture.height) / 2)
        words.placeRelative(across + gap, 0)
    }
}

/** The bar, with its percentage at its end. */
@Composable
private fun CardProgress(row: UnifiedTransferObservation, fresh: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        val ppm = row.progressPpm
        if (ppm != null) ChunkedProgressBar(
            progress = ppm / 1_000_000f,
            modifier = Modifier.weight(1f).testTag("combined-card-progress"),
            fresh = fresh,
            // Same colour meaning as the local device and rTorrent cards: green complete, paused stopped.
            tone = combinedProgressTone(row),
            chunkEnds = TransferProgressChunks.of(row.privateRecordKey),
            shape = TransferProgressChunks.shape(row.privateRecordKey)
        )
        Text(ppm?.let { "${it / 10_000}%" } ?: tr("common.progress_unknown", "Progress unknown"), style = StatisticStyle, color = ChunksColors.Text,
            maxLines = 1, textAlign = TextAlign.End,
            // Room for three digits, so the bar keeps its length while the number grows.
            modifier = Modifier.widthIn(min = if (ppm == null) 0.dp else 33.dp * LocalDensity.current.fontScale)
                .exactValues { percent(tr("common.progress", "Progress"), ppm) })
    }
}

/** State, client, rates and ratio in one style. One line where they fit, and as many as they need where they don't. */
@Composable
private fun CardStatistics(row: UnifiedTransferObservation, hue: EnvironmentHue?, client: String, fresh: Boolean, nameClient: Boolean) {
    WrapRow(Modifier.exactRowRates(row), gap = 7.dp) {
        val tone = combinedStatusTone(row)
        Text(combinedRowPill(row, fresh), style = StatisticStyle,
            color = if (tone == ChunksTone.INACTIVE && !tone.badge.chosen) ChunksColors.TextSecondary else tone.badge.color)
        if (nameClient) Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            EnvironmentDot(hue, size = 8)
            // The short profile name beside its colour. The exact client stays in the spoken name, Details and Connections.
            Text(environmentToggleName(row.key.environment, client), style = StatisticStyle, maxLines = 1,
                color = hue?.displayColor ?: ChunksColors.TextSecondary, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 104.dp * LocalDensity.current.fontScale))
        }
        CardRate(R.drawable.chunks_glyph_rate_down, tr("common.download", "Download"), row.downloadBytesPerSecond, ColourRole.RATE_DOWN.color, fresh)
        CardRate(R.drawable.chunks_glyph_rate_up, tr("common.upload", "Upload"), row.uploadBytesPerSecond, ColourRole.RATE_UP.color, fresh)
        val ratio = row.ratioThousandths?.toLong()
        if (ratio != null) RatioBadge(ratio, Modifier.semantics { contentDescription = tr("common.ratio",
            "Ratio {ratio}",
            RatioDisplay.text(ratio)) },
            prefix = "", fresh = fresh, style = StatisticStyle)
        else Text("–", style = StatisticStyle, color = ChunksColors.TextSecondary,
            modifier = Modifier.semantics { contentDescription = tr("common.ratio_not_reported", "Ratio not reported") })
    }
}

/** Last-known rates keep their number but lose the live colour, as does a rate of nothing. */
@Composable
private fun CardRate(@DrawableRes icon: Int, name: String, rate: Long?, live: Color, fresh: Boolean) {
    val quiet = ChunksColors.TextSecondary
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        ChunksGlyph(icon, 14.dp.withText(), if (fresh && rate != null) live else quiet)
        Text(rate?.let(::compactRate) ?: "–", style = StatisticStyle, maxLines = 1,
            color = if (fresh && rate != null && rate > 0) live else quiet, modifier = Modifier.semantics {
                contentDescription = "$name " + (rate?.let { Units.bytes(it) + "/s" } ?: tr("common.not_reported", "not reported")) })
    }
}

/** "3.4M/s": the unit's first letter is enough between two arrows, and leaves room for one line of statistics. */
internal fun compactRate(bytesPerSecond: Long): String {
    val (number, unit) = Units.bytes(bytesPerSecond).split(' ').let { it.first() to it.getOrElse(1) { "" } }
    return if (bytesPerSecond == 0L) number else number + unit.take(1) + "/s"
}
