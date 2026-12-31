package io.github.gamesbyian.chunks.media.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksModal
import io.github.gamesbyian.chunks.ModalActions
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.media.ArtworkPickerChoice
import io.github.gamesbyian.chunks.media.ArtworkPickerImage
import io.github.gamesbyian.chunks.media.ArtworkPickerState
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.TransferMediaAssignment
import io.github.gamesbyian.chunks.l10n.tr

/** An image from outside the providers. Each only adds to the grid; "Use this image" still applies it. */
internal class OwnImageSource(val label: String, val busy: Boolean = false, val add: () -> Unit)

/**
 * Choose artwork: one grid that fills by itself. Closing it changes nothing.
 * [current] is what the transfer uses now, so the grid can mark it.
 */
@Composable
internal fun ArtworkPickerDialog(
    state: ArtworkPickerState, current: TransferMediaAssignment?, onChoose: (ArtworkPickerChoice) -> Unit,
    ownImages: List<OwnImageSource>, onImageLink: (String) -> Unit,
    onDismiss: () -> Unit, onApply: () -> Unit,
    grid: LazyGridState = rememberLazyGridState()
) {
    val apply = when (state.choice) {
        ArtworkPickerChoice.Automatic -> tr("ui.artwork_picker_dialog.use_automatic_artwork", "Use automatic artwork")
        is ArtworkPickerChoice.BuiltIn -> tr("ui.artwork_picker_dialog.use_built_in_art", "Use built-in art")
        else -> tr("ui.artwork_picker_dialog.use_this_image", "Use this image")
    }
    ChunksModal(tr("ui.artwork_picker_dialog.choose_artwork", "Choose artwork"), onDismiss, status = { PickerStatus(state) }, footer = {
        ModalActions(tr("common.cancel", "Cancel"), onDismiss, if (state.applying) tr("ui.artwork_picker_dialog.applying", "Applying…") else apply, state.usable, onApply)
    }) { place ->
        val covers = state.images.filterNot { it.wide }
        val wide = state.images.filter { it.wide }
        var builtIn by rememberSaveable { mutableStateOf(false) }
        LazyVerticalGrid(GridCells.Adaptive(100.dp), place.testTag("artwork-grid"), state = grid,
            contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            line("own") { OwnImages(ownImages, state.adding, customised(current), state.choice == ArtworkPickerChoice.Automatic,
                onImageLink) { onChoose(ArtworkPickerChoice.Automatic) } }
            if (covers.isNotEmpty()) line("covers-title") { SectionTitle(tr("ui.artwork_picker_dialog.posters_and_covers",
                "Posters and covers"), tr("ui.artwork_picker_dialog.shown_in_the_transfer_list",
                "Shown in the transfer list")) }
            items(covers, key = { "c|" + it.id }) { image ->
                PickerTile(image, state.choice, inUse = current?.userArtwork?.url == image.id, onChoose)
            }
            if (wide.isNotEmpty()) line("wide-title") { SectionTitle(tr("ui.artwork_picker_dialog.wide_images", "Wide images"), tr("ui.artwork_picker_dialog.shown_at_the_top_of_details",
                "Shown at the top of Details")) }
            items(wide, key = { "w|" + it.id }, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { image ->
                PickerTile(image, state.choice, inUse = current?.userBannerUrl == image.id, onChoose)
            }
            if (state.images.isEmpty() && !state.loading) line("empty") {
                Text(if (state.limit == null) tr("ui.artwork_picker_dialog.no_artwork_was_found", "No artwork was found.") else tr("ui.artwork_picker_dialog.no_saved_artwork_to_show",
                    "No saved artwork to show."),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 12.dp))
            }
            line("built-in-title") {
                OutlinedButton(onClick = { builtIn = !builtIn }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics { stateDescription = if (builtIn) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
                    Text(if (builtIn) tr("ui.artwork_picker_dialog.hide_built_in_art", "Hide built-in art") else tr("ui.artwork_picker_dialog.built_in_art", "Built-in art"))
                }
            }
            if (builtIn) items(categoryChoices, key = { "b|" + it.name }) { kind ->
                BuiltInTile(kind, state.choice == ArtworkPickerChoice.BuiltIn(kind)) { onChoose(ArtworkPickerChoice.BuiltIn(kind)) }
            }
        }
    }
}

private fun LazyGridScope.line(key: String, content: @Composable () -> Unit) =
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }

private fun customised(a: TransferMediaAssignment?) = a != null && (a.userArtwork != null || a.userBannerUrl != null ||
    a.userPosterUrl != null || a.categoryOverride != null)

/** Names who is still being asked and who could not answer. An unanswered provider never holds up the rest. */
@Composable
private fun PickerStatus(state: ArtworkPickerState) {
    val waiting = state.sources.filter { it.loading }.map { it.name }
    val problems = state.sources.mapNotNull { s -> s.problem?.let { "${s.name} $it." } }
    val text = listOfNotNull(state.message, state.limit,
        waiting.takeIf { it.isNotEmpty() }?.let { tr("ui.artwork_picker_dialog.getting_images_from",
            "Getting images from {value}…",
            it.joinToString(", ")) }) + problems
    if (state.loading || state.adding) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ChunksColors.Cyan, trackColor = ChunksColors.Muted)
    if (text.isNotEmpty()) Text(text.joinToString(" "), style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag("artwork-status")
            // Spoken for a result or a problem, not for every provider that finishes.
            .semantics { if (waiting.isEmpty()) liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun SectionTitle(title: String, use: String) {
    Column(Modifier.padding(top = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text(use, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    }
}

@Composable
private fun PickerTile(image: ArtworkPickerImage, choice: ArtworkPickerChoice?, inUse: Boolean, onChoose: (ArtworkPickerChoice) -> Unit) {
    val selected = choice == ArtworkPickerChoice.Image(image.id)
    val shape = RoundedCornerShape(12.dp)
    val bitmap = remember(image.thumbnail) { image.thumbnail.asImageBitmap() }
    val ratio = image.thumbnail.width.toFloat() / image.thumbnail.height
    val what = tr("ui.artwork_picker_dialog.wide_image_from_in_use_now",
        "{wide, select, yes {Wide image} other {Cover}} from {sourceName}{imageFacts}{workTitle}{inUse, select, yes {, in use now} " +
        "other {}}",
        image.wide, image.sourceName, imageFacts(image.candidate), (image.workTitle?.let { ", $it" } ?: ""), inUse)
    Column(Modifier.clip(shape).selectable(selected, role = Role.RadioButton) { onChoose(ArtworkPickerChoice.Image(image.id)) }
        .semantics { contentDescription = what }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // Whole image at its own shape inside an even tile: nothing is stretched or cut off.
        Box(Modifier.fillMaxWidth().aspectRatio(if (image.wide) 16f / 9f else 2f / 3f).clip(shape)
            .background(ChunksColors.Surface)
            .border(if (selected) 3.dp else 1.dp, if (selected) ChunksColors.Green else ChunksColors.Outline, shape),
            contentAlignment = Alignment.Center) {
            Image(bitmap, contentDescription = null, contentScale = ContentScale.Fit,
                modifier = Modifier.padding(3.dp).aspectRatio(ratio, matchHeightConstraintsFirst = ratio < (if (image.wide) 16f / 9f else 2f / 3f)))
            if (selected) Badge("✓ Selected", ChunksColors.Green, Modifier.align(Alignment.BottomCenter))
            else if (inUse) Badge(tr("ui.artwork_picker_dialog.in_use", "In use"), ChunksColors.Cyan, Modifier.align(Alignment.BottomCenter))
        }
        Text(listOfNotNull(image.workTitle, image.sourceName).joinToString(" · "), style = MaterialTheme.typography.labelSmall,
            color = ChunksColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp))
    }
}

@Composable
private fun Badge(text: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier) =
    Text(text, modifier.padding(6.dp).background(color, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
        color = ChunksColors.OnAccent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)

@Composable
private fun BuiltInTile(kind: MediaKind, selected: Boolean, onChoose: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.clip(shape).selectable(selected, role = Role.RadioButton, onClick = onChoose)
        .border(if (selected) 3.dp else 1.dp, if (selected) ChunksColors.Green else ChunksColors.Outline, shape)
        .padding(8.dp).fillMaxWidth().semantics { contentDescription = tr("ui.artwork_picker_dialog.built_in_art_2",
            "Built-in {kindLabel} art",
            kind.label) },
        horizontalAlignment = Alignment.CenterHorizontally) {
        MediaCategoryTile(kind, 56.dp, showLabel = false)
        Text(if (selected) "✓ ${kind.label}" else kind.label, style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OwnImages(sources: List<OwnImageSource>, adding: Boolean, customised: Boolean, automaticChosen: Boolean,
                      onLink: (String) -> Unit, onAutomatic: () -> Unit) {
    var linkOpen by rememberSaveable { mutableStateOf(false) }
    var link by rememberSaveable { mutableStateOf("") }
    fun useLink() { if (link.isNotBlank() && !adding) { onLink(link.trim()); link = ""; linkOpen = false } }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            sources.forEach { s ->
                OutlinedButton(onClick = s.add, enabled = !adding && !s.busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(s.label) }
            }
            OutlinedButton(onClick = { linkOpen = !linkOpen }, modifier = Modifier.heightIn(min = 48.dp)
                .semantics { stateDescription = if (linkOpen) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) { Text(tr("common.image_link", "Image link")) }
            if (customised) OutlinedButton(onClick = onAutomatic, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (automaticChosen) tr("ui.artwork_picker_dialog.automatic_artwork", "✓ Automatic artwork") else tr("ui.artwork_picker_dialog.automatic_artwork_2", "Automatic artwork"))
            }
        }
        if (linkOpen) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(link, { link = it.take(2_000) }, label = { Text(tr("ui.artwork_picker_dialog.https_image_link",
                "https:// image link")) }, singleLine = true,
                modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { useLink() }))
            OutlinedButton(onClick = ::useLink, enabled = link.isNotBlank() && !adding, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.add",
                "Add")) }
        }
    }
}
