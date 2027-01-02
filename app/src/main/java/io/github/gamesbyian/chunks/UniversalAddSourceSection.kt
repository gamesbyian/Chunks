package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The ONE source-first intake block of Universal Add, identical for Local,
 * rTorrent, Transmission, qBittorrent and Deluge: a magnet or HTTPS torrent
 * link field, Open .torrent, clipboard and QR entry, and either the
 * HTTPS link review (fetched only when tapped) or the magnet check.
 *
 * It delegates changes to the Add draft: each client body supplies its
 * existing source/witness handlers, so the reviewed-source precedence,
 * stale-fetch refusal and one-Add fences stay where they are proven.
 * Nothing here authorizes an Add.
 */
internal object UniversalAddSourceText {
    val FIELD_LABEL: String get() = tr("universal_add_source_section.magnet_or_torrent_link", "Magnet or torrent link")
    val HEADING: String get() = tr("universal_add_source_section.torrent_source", "Torrent source")
    const val OPEN_TORRENT = "Open .torrent"
    val NOTHING_TO_PASTE: String get() = tr("universal_add_source_section.the_clipboard_has_no_text_to_paste",
        "The clipboard has no text to paste. Copy a magnet or torrent link first.")
}

@Composable
internal fun UniversalAddSourceSection(
    text: String,
    onTextChange: (String) -> Unit,
    enabled: Boolean,
    onOpenTorrent: () -> Unit,
    onFetchLink: (TorrentLinkCheck.Fetchable) -> Unit,
    onNothingToPaste: () -> Unit,
    captureQrSource: () -> (() -> Boolean),
    onDiscover: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** A document is being read: Open .torrent stays visible but disabled. */
    readingTorrent: Boolean = false,
    linkFetching: Boolean = false,
    /** Paste replaces the draft through the same handler unless a client needs its own. */
    onPaste: (String) -> Unit = onTextChange,
    /** False while a reviewed .torrent (not the text) is the selected source. */
    textIsSelectedSource: Boolean = true,
    sourceLink: TorrentLinkCheck? = null,
    localDraft: Boolean = false,
    reportedTopics: io.github.gamesbyian.chunks.model.TorrentIdentity? = null,
    onBrowserDefinition: ((PendingLocalAdd) -> Unit)? = null,
    /** Client-neutral notes under the field (clipboard prefill note, etc.). */
    belowField: @Composable ColumnScope.() -> Unit = {}
) {
    val typing = LocalAddSourceTyping.current
    val magnetCheck = remember(text) { MagnetDraftCheck.inspect(text) }
    // A web link is a different source: fetched only on request, then reviewed as a .torrent.
    val linkCheck = sourceLink ?: remember(text) { TorrentLinkCheck.inspect(text, allowHttp = true) }
    val isLink = linkCheck !is TorrentLinkCheck.NotALink
    val browserInput = localDraft && onBrowserDefinition != null && isBrowserPeerInput(text)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(UniversalAddSourceText.HEADING, style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() })
        OutlinedTextField(
            value = text,
            onValueChange = { next ->
                // Letters typed one at a time are not an accepted source yet; a paste is.
                typing?.value = next.isNotEmpty() && kotlin.math.abs(next.length - text.length) <= 1
                onTextChange(next)
            },
            enabled = enabled,
            label = { Text(UniversalAddSourceText.FIELD_LABEL) },
            singleLine = true,
            isError = textIsSelectedSource && !browserInput && (if (isLink) linkCheck is TorrentLinkCheck.Problem
                else reportedTopics == null && magnetCheck is MagnetDraftCheck.Problem),
            // Autocorrect must never rewrite a magnet's hash or trackers.
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                autoCorrectEnabled = false,
                imeAction = androidx.compose.ui.text.input.ImeAction.Done),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = {
                typing?.value = false
                defaultKeyboardAction(androidx.compose.ui.text.input.ImeAction.Done)
            }),
            modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.ADD_SOURCE_FIELD)
        )
        // A stable label: reading is a disabled state with its own description, so the
        // one Open .torrent action never disappears while a document is read.
        // Two equal primary sources, then two equal quieter ones; one column at large text.
        AddSourcePair({ each -> ActionTile(UniversalAddSourceText.OPEN_TORRENT,
            ChunksColors.Cyan, onClick = onOpenTorrent,
            enabled = enabled && !readingTorrent,
            modifier = each.testTag(ChunksSemantics.ADD_OPEN_TORRENT)
                .semantics { if (readingTorrent) stateDescription = tr("universal_add_source_section.reading_torrent", "Reading torrent") },
            icon = R.drawable.chunks_glyph_folder, stacked = false) }, { each ->
            PasteMagnetButton(localDraft = localDraft, enabled = enabled, onPaste = onPaste,
                onNothingToPaste = onNothingToPaste, modifier = each) })
        AddSourcePair({ each -> QrAddSourceButton(
                modifier = each,
                enabled = enabled && !readingTorrent && !linkFetching,
                captureSource = captureQrSource,
                localDraft = localDraft,
                onBrowserDefinition = onBrowserDefinition.takeIf { text.isBlank() },
                onUseLink = onTextChange
            ) }, onDiscover?.let { discover -> { each -> OutlinedButton(onClick = discover,
                enabled = enabled && !readingTorrent && !linkFetching,
                contentPadding = CompactButtonPadding,
                modifier = each.heightIn(min = 48.dp).testTag("chunks.add.discover")) {
                GlyphLabel(R.drawable.chunks_glyph_search, tr("universal_add_source_section.discover_torrents", "Discover torrents"))
            } } })
        if (localDraft && onBrowserDefinition != null && (browserInput || text.isBlank())) {
            androidx.compose.runtime.key(text) { PasteBrowserDefinition(text, onBrowserDefinition) }
        }
        belowField()
        if (textIsSelectedSource && !browserInput) {
            if (isLink) TorrentLinkPanel(linkCheck, fetching = linkFetching, enabled = enabled,
                onFetch = onFetchLink)
            else if (reportedTopics != null) {
                Text(tr("universal_add_source_section.magnet_sha_256", "Magnet · SHA-256 {v2}", reportedTopics.v2))
                reportedTopics.v1?.let { Text(tr("common.sha_1", "SHA-1 {value}", it)) }
            } else MagnetDraftSummary(magnetCheck)
        }
    }
}

/** Two equal-width source actions side by side; stacked at large text or when narrow. */
@Composable
private fun AddSourcePair(first: @Composable (Modifier) -> Unit, second: (@Composable (Modifier) -> Unit)?) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        val sideBySide = maxWidth >= 320.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale < 1.3f
        if (second != null && sideBySide) androidx.compose.foundation.layout.Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            first(Modifier.weight(1f)); second(Modifier.weight(1f))
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            first(Modifier.fillMaxWidth()); second?.invoke(Modifier.fillMaxWidth())
        }
    }
}

/**
 * The one "Start when added" choice of Universal Add, identical for every
 * client (48dp row, switch semantics, ChunksSemantics.ADD_START_PREFERENCE).
 * It edits the draft only; the frozen ticket carries the reviewed value.
 */
@Composable
internal fun UniversalAddStartChoice(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    stoppedOnly: Boolean = false
) {
    // Preserve a carried Start preference until the person explicitly clears it.
    val canToggle = enabled && (!stoppedOnly || checked)
    androidx.compose.foundation.layout.Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .testTag(ChunksSemantics.ADD_START_PREFERENCE)
            .toggleable(value = checked, enabled = canToggle,
                role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onCheckedChange),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
    ) {
        Text(tr("universal_add_source_section.start_when_added", "Start when added"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).padding(end = 8.dp))
        ChunksSwitch(identity = "start-when-added", checked = checked, onCheckedChange = null, enabled = canToggle)
    }
    if (stoppedOnly) {
        Text(if (checked) tr("universal_add_source_section.turn_off_start_to_add_to_this",
            "Turn off Start to add to this client. You can start the transfer later from Details.")
            else tr("universal_add_source_section.this_client_adds_transfers_stopped_start_later",
                "This client adds transfers stopped. Start later from Details."),
            style = MaterialTheme.typography.bodySmall)
    }
}
