package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Visual state family from the UI design sheet (05): one colour per kind of
 * transfer state. Always paired with a text label; colour is never the only
 * signal.
 */
internal enum class ChunksTone {
    /** Downloading, fetching metadata, checking. */
    ACTIVE,
    /** Stopped or paused by the user. */
    PAUSED,
    /** Complete and sharing. */
    COMPLETE,
    /** Checking data that is already there. */
    CHECKING,
    /** An engine or tracker error the user should look at. */
    ERROR,
    /** Waiting, unknown or not applicable. */
    INACTIVE;

    /** What a status badge and a progress bar in this state are coloured by. */
    val badge: ColourRole get() = when (this) {
        ACTIVE -> ColourRole.STATUS_ACTIVE
        PAUSED -> ColourRole.STATUS_PAUSED
        COMPLETE -> ColourRole.STATUS_COMPLETE
        CHECKING -> ColourRole.STATUS_CHECKING
        ERROR -> ColourRole.STATUS_ERROR
        INACTIVE -> ColourRole.STATUS_WAITING
    }
    val progress: ColourRole get() = when (this) {
        ACTIVE -> ColourRole.PROGRESS_ACTIVE
        PAUSED -> ColourRole.PROGRESS_PAUSED
        COMPLETE -> ColourRole.PROGRESS_COMPLETE
        CHECKING -> ColourRole.PROGRESS_CHECKING
        ERROR -> ColourRole.PROGRESS_ERROR
        INACTIVE -> ColourRole.PROGRESS_WAITING
    }
}

/** Glyphs beside words grow with the reader's text size, up to 1.6 times. */
@Composable
internal fun Dp.withText(): Dp = this * androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceIn(1f, 1.6f)

/** One single-ink library glyph in the surrounding content colour; decorative, its label or owner is spoken. */
@Composable
internal fun ChunksGlyph(
    @DrawableRes icon: Int, size: androidx.compose.ui.unit.Dp = 24.dp,
    tint: Color = androidx.compose.material3.LocalContentColor.current, modifier: Modifier = Modifier
) = androidx.compose.material3.Icon(painterResource(icon), contentDescription = null, tint = tint,
    modifier = modifier.size(size))

/** Compact rounded status label: accent fill with near-black text. */
@Composable
internal fun StatusPill(label: String, tone: ChunksTone, modifier: Modifier = Modifier,
    /** The colour chosen for this transfer state. Null keeps the theme's, for a pill about something else. */
    chosen: io.github.gamesbyian.chunks.model.EnvironmentHue? = ColourChoices.state.hues[tone.badge]) {
    Text(
        label,
        modifier = modifier
            .background(tone.badge.shown(chosen), StatusBadgeShape)
            .padding(horizontal = 9.dp, vertical = 2.dp),
        // The neutral badge is the one without an accent behind its words.
        color = if (tone == ChunksTone.INACTIVE && chosen == null) ChunksColors.Text else ChunksColors.OnAccent,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold
    )
}

// One outline for each kind of badge, whatever its words, so it never changes with a transfer's state or numbers.
private val StatusBadgeShape = MouldedShape("badge.status", ChunksMoulds.Badge)
internal val RatioBadgeShape = MouldedShape("badge.ratio", ChunksMoulds.Badge)

/** A ratio's label and value on the colour band of the rounded display value. */
@Composable
internal fun RatioBadge(thousandths: Long, modifier: Modifier = Modifier, prefix: String = tr("chunks_components.ratio", "Ratio "), fresh: Boolean = true,
                        style: androidx.compose.ui.text.TextStyle? = null) =
    RatioBadgeText(prefix + RatioDisplay.text(thousandths), RatioDisplay.reached(thousandths), modifier, fresh, style)

/** This ratio is computed from the Local capacity sample's byte counts. */
@Composable
internal fun RatioBadge(ratio: Double) =
    RatioBadgeText(tr("common.ratio", "Ratio {ratio}", RatioDisplay.text(ratio)), RatioDisplay.reached(ratio), Modifier, fresh = true)

@Composable
private fun RatioBadgeText(label: String, reached: Boolean, modifier: Modifier, fresh: Boolean,
                           style: androidx.compose.ui.text.TextStyle? = null) =
    Text(label, modifier.background(RatioDisplay.ground(reached, fresh), RatioBadgeShape).padding(horizontal = 7.dp, vertical = 1.dp),
        color = ChunksColors.Text, style = style ?: MaterialTheme.typography.bodySmall)

/** One wrapping pass over item sizes: which line each item is on, line heights and total size. */
private class WrapLines(widths: List<Int>, heights: List<Int>, maxWidth: Int, space: Int, val between: Int) {
    val lineOf = IntArray(widths.size)
    val lineHeights = mutableListOf<Int>()
    var width = 0
        private set

    init {
        var used = 0
        widths.forEachIndexed { index, item ->
            if (index == 0 || used + space + item > maxWidth) {
                lineHeights += 0
                used = item
            } else used += space + item
            lineOf[index] = lineHeights.lastIndex
            lineHeights[lineHeights.lastIndex] = maxOf(lineHeights.last(), heights[index])
            width = maxOf(width, used)
        }
    }

    val height: Int get() = lineHeights.sum() + between * (lineHeights.size - 1).coerceAtLeast(0)
}

/**
 * Wrapping row, centred per line. Its intrinsic height is exactly its measured height, which
 * FlowRow does not promise, so rows sized by IntrinsicSize.Min (the environment accent bar)
 * never clip what follows.
 */
@Composable
internal fun WrapRow(modifier: Modifier = Modifier, gap: Dp = 8.dp, lineGap: Dp = 2.dp,
                     content: @Composable () -> Unit) {
    Layout(content, modifier, remember(gap, lineGap) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
                val space = gap.roundToPx()
                val items = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }
                val lines = WrapLines(items.map { it.width }, items.map { it.height }, constraints.maxWidth, space,
                    lineGap.roundToPx())
                return layout(constraints.constrainWidth(lines.width), constraints.constrainHeight(lines.height)) {
                    var x = 0
                    var y = 0
                    items.forEachIndexed { index, item ->
                        val line = lines.lineOf[index]
                        if (index > 0 && line != lines.lineOf[index - 1]) {
                            y += lines.lineHeights[line - 1] + lines.between
                            x = 0
                        }
                        item.placeRelative(x, y + (lines.lineHeights[line] - item.height) / 2)
                        x += item.width + space
                    }
                }
            }

            override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int {
                val widths = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity).coerceAtMost(width) }
                return WrapLines(widths, measurables.mapIndexed { index, item -> item.minIntrinsicHeight(widths[index]) },
                    width, gap.roundToPx(), lineGap.roundToPx()).height
            }

            override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int =
                minIntrinsicHeight(measurables, width)
        }
    })
}

/** Rates, ratio and peers as one wrapping line: rates in their own colours (see [ColourRole]), the ratio on its badge. Moving rates take their colour too. */
@Composable
internal fun TransferMetrics(
    down: Long?, up: Long?, modifier: Modifier = Modifier,
    ratioThousandths: Long? = null, peers: Int? = null,
    /** Say so when a value is missing; false leaves it out. */
    showUnreported: Boolean = false,
    /** Last-known rates keep their words but lose the live colours. */
    fresh: Boolean = true
) {
    WrapRow(modifier, gap = 12.dp) {
        val quiet = ChunksColors.TextSecondary
        val rate: (Long?) -> String? = { value ->
            value?.let { io.github.gamesbyian.chunks.model.Units.bytes(it) + "/s" }
                ?: tr("common.not_reported", "not reported").takeIf { showUnreported }
        }
        rate(down)?.let { TransferMetric(R.drawable.chunks_glyph_rate_down, tr("common.download", "Download"), it,
            if (fresh && down != null) ColourRole.RATE_DOWN.color else quiet, fresh && down != null && down > 0) }
        rate(up)?.let { TransferMetric(R.drawable.chunks_glyph_rate_up, tr("common.upload", "Upload"), it,
            if (fresh && up != null) ColourRole.RATE_UP.color else quiet, fresh && up != null && up > 0) }
        // A last-known ratio is still the client's own figure, but it is not live. An unknown one has no badge at all.
        if (ratioThousandths != null) RatioBadge(ratioThousandths, fresh = fresh)
        else if (showUnreported) Text(tr("common.ratio_not_reported", "Ratio not reported"), style = MaterialTheme.typography.bodySmall, color = quiet)
        peers?.let { TransferMetric(R.drawable.chunks_glyph_peers, tr("common.connected_peers", "Connected peers"), it.toString(), quiet) }
    }
}

@Composable
private fun TransferMetric(@DrawableRes icon: Int, name: String, value: String, tint: Color,
                           emphasised: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        ChunksGlyph(icon, 18.dp.withText(), tint)
        Text(value, style = MaterialTheme.typography.labelLarge, maxLines = 1,
            color = if (emphasised) tint else ChunksColors.TextSecondary,
            modifier = Modifier.semantics { contentDescription = "$name $value" })
    }
}

/**
 * Coloured action tile from the design sheet: filled accent, near-black
 * label, rounded rectangle, at least 56dp tall. Destructive actions still
 * open their own confirmation; the colour only identifies the action.
 */
@Composable
internal fun ActionTile(
    label: String,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** Solid library glyph, drawn in the tile's ink; decorative, the label carries meaning. */
    @DrawableRes icon: Int? = null,
    /** Icon above the label (tiles in a row) or beside it (full-width tiles). */
    stacked: Boolean = true,
    /** Can't act yet: a neutral tile that still opens its explanation, never the bright "go" colour. */
    unavailable: Boolean = false,
    /** Up to four across: a smaller label and less side room, icon above. */
    compact: Boolean = false,
    /** What the tile is for, wherever its label also tells its state. It decides the tile's outline. */
    identity: String = label,
    ink: Color = ChunksColors.OnAccent,
    /** A label already fitted to its tile, which then keeps only a narrow rim above and below. */
    fitted: androidx.compose.ui.text.TextStyle? = null
) {
    Button(
        onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 56.dp),
        shape = MouldedShape(identity, ChunksMoulds.Tile),
        colors = if (unavailable) ButtonDefaults.buttonColors(ChunksColors.Muted, ChunksColors.TextSecondary)
            // In a dashboard row a disabled tile's own words stay as readable as an unavailable one's.
            else if (compact) ButtonDefaults.buttonColors(color, ink, ChunksColors.Muted, ChunksColors.TextSecondary)
            else ButtonDefaults.buttonColors(containerColor = color, contentColor = ink),
        contentPadding = PaddingValues(horizontal = if (compact) 4.dp else 10.dp, vertical = if (fitted != null) FittedRim else 8.dp)
    ) {
        if (stacked) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (icon != null) ChunksGlyph(icon, (if (compact) 24.dp else 28.dp).withText())
            TileLabel(label, fitted ?: if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge)
        } else Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (icon != null) ChunksGlyph(icon, 24.dp.withText())
            TileLabel(label)
        }
    }
}

internal val FittedRim = 3.dp

@Composable
private fun TileLabel(label: String, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.labelLarge) {
    Text(label, style = style, fontWeight = FontWeight.ExtraBold,
        textAlign = TextAlign.Center)
}

/** Decorative file-type icon chosen from the file extension only, outlined for the applied theme. */
@DrawableRes
internal fun fileTypeIcon(path: String): Int {
    val onDark = fileTypeIconOnDark(path)
    return if (ChunksColors.palette !== ChunksLightPalette) onDark else when (onDark) {
        R.drawable.chunks_ic_file_video_on_dark -> R.drawable.chunks_ic_file_video
        R.drawable.chunks_ic_file_audio_on_dark -> R.drawable.chunks_ic_file_audio
        R.drawable.chunks_ic_file_image_on_dark -> R.drawable.chunks_ic_file_image
        R.drawable.chunks_ic_file_archive_on_dark -> R.drawable.chunks_ic_archive
        else -> R.drawable.chunks_ic_document
    }
}

@DrawableRes
private fun fileTypeIconOnDark(path: String): Int =
    when (path.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)) {
        "mkv", "mp4", "avi", "mov", "webm", "m4v", "ts", "wmv" -> R.drawable.chunks_ic_file_video_on_dark
        "mp3", "flac", "ogg", "opus", "m4a", "m4b", "wav", "aac" -> R.drawable.chunks_ic_file_audio_on_dark
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> R.drawable.chunks_ic_file_image_on_dark
        "zip", "rar", "7z", "tar", "gz", "xz", "bz2" -> R.drawable.chunks_ic_file_archive_on_dark
        else -> R.drawable.chunks_ic_file_document_on_dark
    }

/**
 * Slim per-file progress line for file rows. Decorative: the row's text
 * already states the percentage, so it adds no separate semantics.
 */
@Composable
internal fun FileProgressLine(fraction: Float, wanted: Boolean, modifier: Modifier = Modifier) {
    val value = safeProgressFraction(fraction)
    val fill = when {
        !wanted -> ChunksColors.Outline
        value >= 1f -> ColourRole.PROGRESS_COMPLETE.color
        else -> ColourRole.PROGRESS_ACTIVE.or(ChunksColors.Purple)
    }
    androidx.compose.foundation.layout.Box(modifier.height(6.dp).clip(RoundedCornerShape(3.dp))
        .background(ChunksColors.Muted)) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth(value).fillMaxHeight().background(fill))
    }
}

/**
 * Warning/error banner from the design sheet: dark card, tone-coloured
 * border and title, library status icon. Text carries the meaning; the
 * icon is decorative.
 */
@Composable
internal fun ChunksBanner(title: String, message: String, tone: ChunksTone, modifier: Modifier = Modifier) {
    val (icon, accent) = when (tone) {
        ChunksTone.ERROR -> R.drawable.chunks_ic_error to ChunksColors.Red
        ChunksTone.COMPLETE -> R.drawable.chunks_ic_completed to ChunksColors.Green
        else -> R.drawable.chunks_ic_warning to ChunksColors.Yellow
    }
    val shape = MouldedShape(title, ChunksMoulds.Panel)
    Row(modifier.fillMaxWidth().clip(shape).background(ChunksColors.Surface).border(2.dp, accent, shape).padding(14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Image(painterResource(icon), contentDescription = null, modifier = Modifier.size(32.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = accent, fontWeight = FontWeight.ExtraBold,
                style = MaterialTheme.typography.titleSmall)
            Text(message, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text)
        }
    }
}

/**
 * Card for panels that hold interactive controls: dark surface with an
 * accent border. Default chip, button and error colours are tuned for dark
 * surfaces, so they stay readable here (on a filled accent card they fell
 * below 2:1).
 */
@Composable
internal fun AccentOutlineCard(accent: Color, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    androidx.compose.material3.Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = ChunksColors.Surface, contentColor = ChunksColors.Text),
        border = androidx.compose.foundation.BorderStroke(2.dp, accent)
    ) { content() }
}

/** A titled card for related secondary tools, so a page isn't one long run of equal buttons. */
@Composable
internal fun ToolGroup(title: String, modifier: Modifier = Modifier,
                       content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    androidx.compose.material3.Card(modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
            content()
        }
    }
}

/**
 * Which environment a list, review or confirmation belongs to (UNIFIED-ENVIRONMENTS):
 * "On this device" or the exact server account and address. Text carries the
 * identity; the icon is decorative.
 */
@Composable
internal fun EnvironmentBadge(
    label: String,
    server: Boolean,
    modifier: Modifier = Modifier,
    /** Stable environment ID; its saved identity colour replaces the default accent. */
    environment: io.github.gamesbyian.chunks.model.EnvironmentId? = null
) {
    val appearance = LocalEnvironmentAppearance.current
    val accent = if (!appearance.shown) ChunksColors.TextSecondary
        else appearance.displayedHue(environment)?.displayColor ?: if (server) ChunksColors.Blue else ChunksColors.Cyan
    val shape = MouldedShape("environment-badge", ChunksMoulds.Panel)
    Row(modifier.clip(shape).background(ChunksColors.SurfaceRaised).border(2.dp, accent, shape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ChunksGlyph(if (server) R.drawable.chunks_glyph_connections else R.drawable.chunks_glyph_phone, 20.dp, accent)
        Text(label, style = MaterialTheme.typography.labelLarge, color = ChunksColors.Text)
    }
}

/** "Server · user @ host/path" from an authenticated alias scope (endpoint + NUL + username); never a password. */
internal fun serverEnvironmentLabel(aliasScope: String): String {
    val endpoint = aliasScope.substringBefore('\u0000')
    val user = aliasScope.substringAfter('\u0000', "").trim()
    val address = RememberedRemoteProfileRoster.addressOf(endpoint)
    return remoteLabel(if (user.isEmpty()) address else "$user @ $address")
}

/** "Remote · name", and the name alone again. A label kept from before a change of language may still be English. */
internal fun remoteLabel(name: String): String = tr("common.remote", "Remote · {detail}", name)
internal fun String.withoutRemotePrefix(): String {
    val before = remoteLabel("\u0000").substringBefore('\u0000')
    return if (before.isNotEmpty() && startsWith(before)) removePrefix(before) else removePrefix("Remote · ")
}

internal val LOCAL_ENVIRONMENT_LABEL: String get() = tr("common.on_this_device", "On this device")

/**
 * States exactly which environment a setting applies to (UNIFIED-ENVIRONMENTS
 * "Settings and scope"), beside the setting itself. Text carries the scope.
 */
@Composable
internal fun SettingScopeNote(environmentLabel: String, modifier: Modifier = Modifier) {
    Text(tr("chunks_components.applies_to_only_other_clients_keep_their",
        "Applies to: {environmentLabel} only. Other clients keep their own settings.",
        environmentLabel),
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, modifier = modifier)
}


/**
 * An outlined button inside a coloured (accent) card. Material's default
 * outlined content is the lavender primary, which measured near-invisible on
 * the lavender result card and pale on the green confirmation card. This uses
 * the card's own content colour (dark [ChunksColors.OnAccent] on accents) for
 * the text and outline; a disabled button is dimmed but keeps its words.
 */
@androidx.compose.runtime.Composable
internal fun AccentCardOutlinedButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
    content: @androidx.compose.runtime.Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
    val ink = androidx.compose.material3.LocalContentColor.current
    OutlinedButton(
        onClick = onClick, enabled = enabled, modifier = modifier,
        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
            contentColor = ink, disabledContentColor = ink.copy(alpha = 0.6f)),
        border = androidx.compose.foundation.BorderStroke(1.5.dp, if (enabled) ink else ink.copy(alpha = 0.45f)),
        content = content
    )
}
