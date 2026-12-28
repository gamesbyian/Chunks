package io.github.gamesbyian.chunks

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Shape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class FooterDestination { TRANSFERS, ADD, CONNECTIONS, OPTIONS }

/**
 * The root destination is a navigation fact, never a deduction from the Add
 * button's permanent accent. Detail and filtered-scope routes remain Transfers.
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
    Surface(color = ChunksColors.Surface) {
        // One size for every tab: the reader's own size, or the largest at which every name still
        // fits on one line. Selection never changes a width.
        val base = androidx.compose.ui.text.TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold)
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        val density = androidx.compose.ui.platform.LocalDensity.current
        androidx.compose.foundation.layout.BoxWithConstraints {
        val tabs = if (onConnections != null) 4 else 3
        val row = maxWidth - 8.dp - 4.dp * (tabs - 1)
        val names = if (onConnections != null) listOf("Transfers", "Add", "Connections", "Options")
            else listOf("Transfers", "Add", "Options")
        val widths = with(density) { names.map {
            measurer.measure(it, base, maxLines = 1, softWrap = false).size.width.toDp() + 1.dp } }
        // The current tab's 2dp outline leans up to 2.4dp inward on each side, and must not touch the name.
        val outline = 10.dp
        fun tab(width: androidx.compose.ui.unit.Dp, scale: Float) = maxOf(width * scale + outline, 48.dp)
        val equal = widths.all { it + outline <= row / tabs }
        var scale = 1f
        while (!equal && scale > .5f && widths.fold(0.dp) { sum, it -> sum + tab(it, scale) } > row) scale -= .02f
        val label = 11.sp * scale
        val shares = widths.map { if (equal) 1f else tab(it, scale).value }
        androidx.compose.runtime.CompositionLocalProvider(LocalFooterLabelSize provides label) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FooterTransfers(onTransfers, Modifier.weight(shares[0]), environmentLabel,
                FourItemPadding, compact = true, isCurrent = activeDestination == FooterDestination.TRANSFERS)
            FooterAdd(onAdd, Modifier.weight(shares[1]), environmentLabel, addDescription,
                FourItemPadding, compact = true, isCurrent = activeDestination == FooterDestination.ADD)
            if (onConnections != null) {
                FooterConnections(onConnections, Modifier.weight(shares[2]), FourItemPadding, compact = true,
                    isCurrent = activeDestination == FooterDestination.CONNECTIONS)
            }
            FooterOptions(optionsOpen, onOptions, Modifier.weight(shares.last()), environmentLabel,
                FourItemPadding, compact = true, isCurrent = activeDestination == FooterDestination.OPTIONS)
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

private fun Modifier.currentDestination(isCurrent: Boolean, tab: Shape): Modifier =
    this.then(if (isCurrent) Modifier.border(2.dp, ChunksColors.Text, tab) else Modifier)
        .semantics { selected = isCurrent }

/**
 * Each tab's own outline, the same whether or not it is the current one. The corner is tighter than an action tile's,
 * so that the widest curve stays clear of the label when a tab is narrow and text is large.
 */
private fun footerShape(tab: String): Shape = MouldedButtonShape("footer.$tab", 12.dp)
private val TransfersShape = footerShape("transfers")
private val AddShape = footerShape("add")
private val ConnectionsShape = footerShape("connections")
private val OptionsShape = footerShape("options")

private val FourItemPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 1.dp, vertical = 6.dp)

private val LocalFooterLabelSize = androidx.compose.runtime.compositionLocalOf { 11.sp }

/** One tab's glyph and label. The current tab is bolder and coloured; the outline and semantics also mark it. */
@Composable
private fun FooterTab(@androidx.annotation.DrawableRes icon: Int, label: String, isCurrent: Boolean, compact: Boolean) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val size = if (compact) LocalFooterLabelSize.current else 14.sp
        ChunksGlyph(icon, 24.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceIn(1f, 1.5f))
        Text(label, fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
            fontSize = size, lineHeight = size * 1.28f,
            maxLines = 1, softWrap = false, textAlign = TextAlign.Center, overflow = TextOverflow.Clip)
    }
}

/** Unselected tabs are quiet tiles without an outline; the selected one carries the brand purple and the outline. */
@Composable
private fun footerTabColors(isCurrent: Boolean) = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
    containerColor = ChunksColors.Text.copy(alpha = .05f),
    contentColor = if (isCurrent) ChunksColors.PurpleLight else ChunksColors.TextSecondary)

@Composable
private fun FooterTransfers(
    onClick: () -> Unit, modifier: Modifier, environmentLabel: String?,
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.material3.ButtonDefaults.ContentPadding,
    compact: Boolean = false,
    isCurrent: Boolean = false
) {
    OutlinedButton(onClick = onClick, shape = TransfersShape, colors = footerTabColors(isCurrent), border = null, contentPadding = contentPadding, modifier = modifier.heightIn(min = 48.dp)
        .testTag(ChunksSemantics.FOOTER_TRANSFERS)
        .currentDestination(isCurrent, TransfersShape)
        .then(if (environmentLabel == null) Modifier else Modifier.semantics {
            contentDescription = "Show transfers on $environmentLabel"
        })) {
        FooterTab(R.drawable.chunks_glyph_transfers, "Transfers", isCurrent, compact)
    }
}

@Composable
private fun FooterAdd(
    onClick: () -> Unit, modifier: Modifier, environmentLabel: String?, description: String?,
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.material3.ButtonDefaults.ContentPadding,
    compact: Boolean = false,
    isCurrent: Boolean = false
) {
    val spoken = description ?: environmentLabel?.let { "Add torrent on $it" } ?: "Add torrent"
    Button(onClick = onClick, shape = AddShape, contentPadding = contentPadding, modifier = modifier.heightIn(min = 48.dp)
        .testTag(ChunksSemantics.FOOTER_ADD)
        .currentDestination(isCurrent, AddShape)
        .semantics { contentDescription = spoken }) {
        FooterTab(R.drawable.chunks_glyph_add, "Add", isCurrent, compact)
    }
}

@Composable
private fun FooterConnections(onClick: () -> Unit, modifier: Modifier,
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.material3.ButtonDefaults.ContentPadding,
    compact: Boolean = false,
    isCurrent: Boolean = false) {
    OutlinedButton(onClick = onClick, shape = ConnectionsShape, colors = footerTabColors(isCurrent), border = null, contentPadding = contentPadding,
        modifier = modifier.heightIn(min = 48.dp)
        .testTag(ChunksSemantics.FOOTER_CONNECTIONS)
        .currentDestination(isCurrent, ConnectionsShape)
        .semantics { contentDescription = "Connections" }) {
        FooterTab(R.drawable.chunks_glyph_connections, "Connections", isCurrent, compact)
    }
}

@Composable
private fun FooterOptions(
    open: Boolean?, onClick: () -> Unit, modifier: Modifier, environmentLabel: String?,
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.material3.ButtonDefaults.ContentPadding,
    compact: Boolean = false,
    isCurrent: Boolean = false
) {
    OutlinedButton(
        shape = OptionsShape,
        colors = footerTabColors(isCurrent),
        border = null,
        contentPadding = contentPadding,
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp)
            .testTag(ChunksSemantics.FOOTER_OPTIONS)
        .currentDestination(isCurrent, OptionsShape)
            .semantics {
                contentDescription = if (environmentLabel == null) "Options"
                    else "Options on $environmentLabel"
                if (open != null) stateDescription = if (open) "Expanded" else "Collapsed"
            }
    ) {
        FooterTab(R.drawable.chunks_glyph_settings, "Options", isCurrent, compact)
    }
}
