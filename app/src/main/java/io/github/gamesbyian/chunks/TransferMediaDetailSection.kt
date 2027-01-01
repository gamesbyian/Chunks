package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.ui.TransferArtworkDialog
import io.github.gamesbyian.chunks.media.ui.TransferIdentificationDialog
import io.github.gamesbyian.chunks.media.ui.TransferMediaSummaryRoute
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only media decoration and a user-requested identification editor for Combined details.
 * The caller must exclude privacy-locked observations. Never opens remote payloads, changes a
 * torrent, or sends a provider request simply because this section appears.
 */
@Composable
internal fun TransferMediaDetailSection(
    transfer: UnifiedTransferObservation,
    modifier: Modifier = Modifier,
    naming: TransferNaming? = null,
    identity: (@Composable () -> Unit)? = null,
    /**
     * The transfer's card summary; it stands under a wide banner, or beside the picture when there is none. It places the
     * media line it is given below its name. Null for a transfer without one.
     */
    summary: (@Composable (media: (@Composable () -> Unit)?) -> Unit)? = null
) {
    val key = transfer.privateRecordKey
    if (key != null) TransferMediaDetailSection(key, transfer.originalName, modifier, naming = naming, summary = summary,
        identity = identity, visibleName = transfer.displayName)
    else {
        summary?.invoke(null)
        identity?.invoke()
        if (naming != null) TransferNameRow(naming)
        Text(tr("transfer_media_detail_section.saved_labels_artwork_and_history_are_unavailable",
            "Saved labels, artwork and history are unavailable until the full torrent identity is verified."))
    }
}

/**
 * The same section for the local device and rTorrent list cards' expanded details, keyed by the exact
 * environment + infohash so an assignment made here is the one Combined shows, and vice versa.
 * [originalName] is the torrent's own name, never the user's display alias.
 */
@Composable
internal fun TransferMediaDetailSection(
    transferKey: io.github.gamesbyian.chunks.model.UnifiedTransferKey,
    originalName: String,
    modifier: Modifier = Modifier,
    /** Completed local files only; null for remote or Combined observations. */
    localFiles: LocalCompletedMediaFiles? = null,
    /** The name an authorized owner may edit here; null leaves the Name button out. */
    naming: TransferNaming? = null,
    identity: (@Composable () -> Unit)? = null,
    summary: (@Composable (media: (@Composable () -> Unit)?) -> Unit)? = null,
    /** The name [summary] shows. */
    visibleName: String? = null
) {
    val key = MediaTransferKey.of(transferKey)
    var editing by rememberSaveable(key.value) { mutableStateOf<String?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TransferMediaSummaryRoute(key = key, originalName = originalName, summary = summary, visibleName = visibleName,
            onEditArtwork = if (summary == null) null else ({ editing = ARTWORK }), artwork = {
            TransferRowArtwork(transferKey, originalName, modifier = Modifier.testTag("details-artwork"), fill = true)
        })
        identity?.invoke()
        TransferEditRow(naming, key) { editing = it }
    }
    // Remote listings never get a read callback: an rTorrent listing does not establish
    // device-side permission to read a payload. Local cards pass only verified completed files.
    val files = localFiles?.hints.orEmpty()
    when (editing) {
        IDENTIFICATION -> TransferIdentificationDialog(key, originalName, files) { editing = null }
        ARTWORK -> TransferArtworkDialog(key, originalName, files, readLocalFile = localFiles?.let { source -> { source.read(it) } },
            openLocalFile = localFiles?.let { source -> { source.open(it) } }) { editing = null }
    }
}

private const val IDENTIFICATION = "identification"
private const val ARTWORK = "artwork"

/** Only the Name button, for a transfer whose identity is not complete enough for media records yet. */
@Composable
internal fun TransferNameRow(naming: TransferNaming) = TransferEditRow(naming, null) {}

/** Name, Identification and Artwork: equal buttons in one row, each opening one focused editor. */
@Composable
private fun TransferEditRow(naming: TransferNaming?, media: MediaTransferKey?, onEdit: (String) -> Unit) {
    val session = naming?.let { rememberNamingSession(it) }
    EqualButtonRow(listOfNotNull(
        if (naming != null && session != null) EqualButton(tr("common.name", "Name"), R.drawable.chunks_glyph_rename, ChunksSemantics.DETAILS_NAME) {
            session.begin(naming.alias) } else null,
        if (media != null) EqualButton(tr("common.identification", "Identification"), R.drawable.chunks_glyph_search, ChunksSemantics.DETAILS_IDENTIFICATION) { onEdit(IDENTIFICATION) } else null,
        if (media != null) EqualButton(tr("transfer_media_detail_section.artwork", "Artwork"), R.drawable.chunks_glyph_image, ChunksSemantics.DETAILS_ARTWORK) { onEdit(ARTWORK) } else null))
    if (naming != null && session != null) TransferNameDialog(naming, session)
}

private class EqualButton(val label: String, @androidx.annotation.DrawableRes val icon: Int, val tag: String, val onClick: () -> Unit)

/**
 * Equal widths and heights with the icon above the label. One text size for all three: the reader's own, or
 * the largest at which the longest label still fits on one line, so no name is ever cut or broken.
 */
@Composable
private fun EqualButtonRow(buttons: List<EqualButton>) {
    if (buttons.isEmpty()) return
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
    val density = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 8.dp
        val inset = 6.dp
        val room = with(density) { ((maxWidth - gap * (buttons.size - 1)) / buttons.size - inset * 2 - 2.dp).toPx() }
        val widest = remember(buttons.map { it.label }, style, density) {
            buttons.maxOf { measurer.measure(it.label, style, maxLines = 1, softWrap = false).size.width } }
        val label = if (widest <= room) style else style.copy(fontSize = style.fontSize * (room / widest * .98f), letterSpacing = 0.sp)
        Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(gap)) {
            buttons.forEach { button ->
                OutlinedButton(onClick = button.onClick, modifier = Modifier.weight(1f).fillMaxHeight().heightIn(min = 56.dp).testTag(button.tag),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = inset, vertical = 8.dp)) {
                    Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                        ChunksGlyph(button.icon, 24.dp)
                        Text(button.label, style = label, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}
