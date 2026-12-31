package io.github.gamesbyian.chunks

import androidx.annotation.DrawableRes
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class FooterDestination(
    private val labelMessage: Message, @DrawableRes val icon: Int, val testTag: String, shapeKey: String,
    /** This destination's own bright colour: a whole button under black ink, or an accent on a black one. */
    val colour: Color
) {
    TRANSFERS(message("common.transfers", "Transfers"), R.drawable.chunks_glyph_transfers, ChunksSemantics.FOOTER_TRANSFERS, "transfers", Color(0xFF00E5FF)),
    ADD(message("common.add", "Add"), R.drawable.chunks_glyph_add, ChunksSemantics.FOOTER_ADD, "add", Color(0xFF3DFF8B)),
    CONNECTIONS(message("common.connections", "Connections"), R.drawable.chunks_glyph_connections, ChunksSemantics.FOOTER_CONNECTIONS, "connections", Color(0xFFC08CFF)),
    OPTIONS(message("common.options", "Options"), R.drawable.chunks_glyph_settings, ChunksSemantics.FOOTER_OPTIONS, "options", Color(0xFFFFB02E));
    val label: String get() = labelMessage.text

    // The tight corner leaves space for one line of enlarged text.
    val shape = MouldedButtonShape("footer.$shapeKey", 12.dp)
}

/**
 * The root destination is a navigation fact, never a deduction from a
 * button's colour. Detail and filtered-scope routes remain Transfers.
 */
internal fun footerDestinationForRoute(section: String, origin: String? = null): FooterDestination = when (section) {
    "SERVER" -> FooterDestination.CONNECTIONS
    "ADD_CHOOSE", "LOCAL_ADD", "ADD" -> FooterDestination.ADD
    "OPTIONS" -> FooterDestination.OPTIONS
    "MEDIA", "SEEDING", "ARCHIVES", "CREATE", "SNAPSHOT", "SNAPSHOT_INSPECT",
    "PLACES", "ORGANIZE", "NAMES" -> when (origin) {
        "SERVER" -> FooterDestination.CONNECTIONS
        "ADD", "ADD_CHOOSE", "LOCAL_ADD" -> FooterDestination.ADD
        "LOCAL", "TRANSFERS", "COMBINED" -> FooterDestination.TRANSFERS
        else -> FooterDestination.OPTIONS
    }
    else -> FooterDestination.TRANSFERS
}


/**
 * Persistent, measured navigation beneath the authenticated server inventory.
 * The parent owns the actual Transfers/Add/Connections/Options callbacks; this UI
 * cannot change a server or torrent. All destinations occupy one stable row
 * at 320dp and 200% font scale; labels stay whole on one line and never disappear.
 * Tabs are equal while every label fits an equal tab. Enlarged text shares the row by label
 * length instead, so the short names give their spare room to the long ones.
 * The parent measures this bar outside its scrollable content.
 */
@Composable
internal fun AuthenticatedTransfersFooter(
    /** Null when Options is a destination rather than an expandable panel. */
    optionsOpen: Boolean?,
    onTransfers: () -> Unit,
    onAdd: () -> Unit,
    onOptions: () -> Unit,
    /** A shared Connections destination, independent of current transfer environment. */
    onConnections: (() -> Unit)? = null,
    /** Supplied by the local device route; a null scope preserves existing remote labels. */
    environmentLabel: String? = null,
    /** Spoken name for Add where no single environment owns it (Combined). */
    addDescription: String? = null,
    /** Retained for independent keyboard regression tests; never hides navigation. */
    imeVisible: Boolean = false,
    activeDestination: FooterDestination = FooterDestination.TRANSFERS
) {
    val destinations = if (onConnections == null) FooterWithoutConnections else FooterDestination.entries
    Surface(color = ChunksColors.Surface) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val widths = remember(measurer, density, destinations) {
            with(density) {
                destinations.map { destination ->
                    measurer.measure(destination.label, FooterMeasureStyle, maxLines = 1, softWrap = false)
                        .size.width.toDp() + 1.dp
                }
            }
        }
        BoxWithConstraints {
            val available = maxWidth - ScreenInset * 2 - 4.dp * (destinations.size - 1)
            val sizing = remember(widths, available) { footerSizing(widths, available) }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = ScreenInset, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                destinations.forEachIndexed { index, destination ->
                    val action = when (destination) {
                        FooterDestination.TRANSFERS -> onTransfers
                        FooterDestination.ADD -> onAdd
                        FooterDestination.CONNECTIONS -> requireNotNull(onConnections)
                        FooterDestination.OPTIONS -> onOptions
                    }
                    val spoken = when (destination) {
                        FooterDestination.TRANSFERS -> environmentLabel?.let { tr("authenticated_transfers_footer.show_transfers_on",
                            "Show transfers on {value}",
                            it) }
                        FooterDestination.ADD -> addDescription ?: environmentLabel?.let { tr("authenticated_transfers_footer.add_torrent_on",
                            "Add torrent on {value}",
                            it) } ?: tr("common.add_torrent",
                            "Add torrent")
                        FooterDestination.CONNECTIONS -> destination.label
                        FooterDestination.OPTIONS -> environmentLabel?.let { tr("authenticated_transfers_footer.options_on",
                            "Options on {value}",
                            it) } ?: destination.label
                    }
                    FooterButton(destination, action, spoken, optionsOpen.takeIf { destination == FooterDestination.OPTIONS },
                        activeDestination == destination, sizing.labelSize, Modifier.weight(sizing.weights[index]))
                }
            }
        }
    }
}

/** When a saved login is reconnecting, TRANSFERS temporarily renders Connections. */
internal fun footerDestinationForVisibleScreen(
    section: String, authenticated: Boolean, origin: String? = null
): FooterDestination = if (section == "TRANSFERS" && !authenticated)
    FooterDestination.CONNECTIONS else footerDestinationForRoute(section, origin)

private val FooterWithoutConnections = listOf(FooterDestination.TRANSFERS, FooterDestination.ADD, FooterDestination.OPTIONS)
private val FooterMeasureStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)
private val FooterPadding = PaddingValues(horizontal = 1.dp, vertical = 6.dp)

private data class FooterSizing(val labelSize: TextUnit, val weights: List<Float>)

private fun footerSizing(widths: List<Dp>, available: Dp): FooterSizing {
    // The outline must clear the label at its widest inward curve.
    val outline = 10.dp
    fun required(width: Dp, scale: Float) = maxOf(width * scale + outline, 48.dp)
    val equal = widths.all { it + outline <= available / widths.size }
    var scale = 1f
    while (!equal && scale > .5f && widths.fold(0.dp) { sum, width -> sum + required(width, scale) } > available)
        scale -= .02f
    return FooterSizing(11.sp * scale, widths.map { if (equal) 1f else required(it, scale).value })
}

/** Black ink on every destination colour, and the ground of the uncoloured buttons in both themes. */
private val FooterInk = Color(0xFF05070C)
private val FooterDarkText = Color(0xFFD7DDE8)

@Composable
private fun FooterButton(
    destination: FooterDestination, onClick: () -> Unit, spoken: String?, optionsOpen: Boolean?,
    isCurrent: Boolean, labelSize: TextUnit, modifier: Modifier
) {
    val coloured = DisplayOption.FOOTER_COLOURED.on
    val shown = isCurrent && DisplayOption.FOOTER_HIGHLIGHT.on
    Button(onClick = onClick, shape = destination.shape, contentPadding = FooterPadding,
        modifier = modifier.heightIn(min = 48.dp).testTag(destination.testTag)
            .then(if (shown) Modifier.footerSelection(destination, coloured) else Modifier)
            .semantics {
                selected = isCurrent
                if (spoken != null) contentDescription = spoken
                if (optionsOpen != null) stateDescription = if (optionsOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
            },
        colors = ButtonDefaults.buttonColors(
            containerColor = if (coloured) destination.colour else FooterInk,
            contentColor = if (coloured) FooterInk else if (shown) destination.colour else FooterDarkText)) {
        FooterLabel(destination, labelSize)
    }
}

/** A dark button is outlined in its own colour. A coloured one gets the text colour outside black, which shows on any fill. */
private fun Modifier.footerSelection(destination: FooterDestination, coloured: Boolean): Modifier =
    if (!coloured) border(2.dp, destination.colour, destination.shape)
    else border(2.dp, ChunksColors.Text, destination.shape).border(4.dp, FooterInk, destination.shape)

@Composable
private fun FooterLabel(destination: FooterDestination, size: TextUnit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ChunksGlyph(destination.icon, 24.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.5f))
        Text(destination.label, fontWeight = FontWeight.Bold,
            fontSize = size, lineHeight = size * 1.28f,
            maxLines = 1, softWrap = false, textAlign = TextAlign.Center, overflow = TextOverflow.Clip)
    }
}
