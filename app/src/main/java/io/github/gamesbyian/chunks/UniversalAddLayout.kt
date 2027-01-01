package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferDisplayNames
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The source an Add would use now. [key] is its identity in memory only: a different one closes the source controls.
 * Showing it never fetches, sends or authorizes anything.
 */
internal data class UniversalAddChosen(
    val key: Any,
    val name: String,
    val facts: String,
    val canChange: Boolean = true,
    /** Forgets this draft. Nothing was added, and the original file is left alone. */
    val onClear: (() -> Unit)? = null
) {
    companion object {
        fun torrent(key: Any, name: String, sizeBytes: Long, files: Int, canChange: Boolean, onClear: (() -> Unit)? = null) =
            UniversalAddChosen(key, name, Units.bytes(sizeBytes) + " · " + files.coerceAtLeast(1).let { tr("universal_add_layout.file",
                "{value} file{value, plural, one {} other {s}}",
                it) },
                canChange, onClear)

        fun magnet(text: String, name: String?, canChange: Boolean) = UniversalAddChosen(text, name ?: tr("common.magnet_link",
            "Magnet link"),
            tr("universal_add_layout.size_and_files_arrive_later", "Size and files arrive later"), canChange)
    }
}

/** Where the files would go, in one line. [problem]: the person has to choose before Add can work. */
internal data class UniversalAddPlaceLine(val text: String, val problem: Boolean = false)

/** True while the source is being typed letter by letter, so the form doesn't move on in the middle of a link. */
internal val LocalAddSourceTyping = staticCompositionLocalOf<MutableState<Boolean>?> { null }

/** Lets a screen that owns the scrolling keep Add transfer outside it, above the navigation. */
internal class UniversalAddFooterHost(val scroll: androidx.compose.foundation.ScrollState) {
    var submit by mutableStateOf<UniversalAddAction?>(null)
        internal set
}

internal const val ADD_CHANGE_SOURCE = "chunks.add.source.change"
internal const val ADD_KEEP_SOURCE = "chunks.add.source.keep"
internal const val ADD_CHOSEN_SOURCE = "chunks.add.source.chosen"
internal const val ADD_CHANGE_PLACE = "chunks.add.place.change"
internal const val ADD_MORE_OPTIONS = "chunks.add.more_options"

/**
 * Reads the host in a scope of its own. The Add pane writes it while composing; a screen that read it directly would
 * recompose that pane, which writes it again, and never settle.
 */
@Composable
internal fun UniversalAddHostedFooter(host: UniversalAddFooterHost) = UniversalAddFooter(host.submit)

/** Always on screen. It says why Add isn't possible yet instead of leaving a silent grey button. */
@Composable
internal fun UniversalAddFooter(submit: UniversalAddAction?, modifier: Modifier = Modifier) {
    if (submit == null) return
    Column(modifier.fillMaxWidth().background(ChunksColors.Canvas).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        submit.unavailableReason?.takeIf { !submit.enabled && it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        UniversalAddSubmitAction(submit.onSubmit, submit.enabled, unavailableReason = submit.unavailableReason)
    }
}

@Composable
internal fun UniversalAddHeader(onBack: (() -> Unit)?, backEnabled: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(tr("common.add_a_transfer", "Add a transfer"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
        if (onBack != null) TextButton(onClick = onBack, enabled = backEnabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag(ChunksSemantics.ADD_BACK_TO_TRANSFERS)
                .semantics { contentDescription = tr("common.back_to_transfers", "Back to transfers") }) { Text(tr("common.back", "Back")) }
    }
}

/** The accepted source in place of the source controls. */
@Composable
internal fun UniversalAddChosenSource(chosen: UniversalAddChosen, onChange: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised, RoundedCornerShape(16.dp))
        .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 4.dp).testTag(ADD_CHOSEN_SOURCE)) {
        Text(chosen.name, style = MaterialTheme.typography.titleMedium, maxLines = 4, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 6.dp))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically) {
            Text(chosen.facts, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.TextSecondary)
            Row {
                chosen.onClear?.let { clear ->
                    TextButton(onClick = clear, enabled = chosen.canChange, modifier = Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = tr("universal_add_layout.clear_this_source_nothing_has_been_added",
                            "Clear this source. Nothing has been added.") }) { Text(tr("common.clear", "Clear")) }
                }
                TextButton(onClick = onChange, enabled = chosen.canChange,
                    modifier = Modifier.heightIn(min = 48.dp).testTag(ADD_CHANGE_SOURCE)
                        .semantics { contentDescription = tr("universal_add_layout.change_source", "Change source") }) { Text(tr("universal_add_layout.change", "Change")) }
            }
        }
    }
}

/** One line for where files go, and one place to change it. */
@Composable
internal fun UniversalAddPlace(line: UniversalAddPlaceLine, open: Boolean, onOpen: (Boolean) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val shown = open || line.problem
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(tr("universal_add_layout.save_to", "Save to"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text(line.text, style = MaterialTheme.typography.bodyMedium,
                    color = if (line.problem) MaterialTheme.colorScheme.error else ChunksColors.TextSecondary,
                    modifier = Modifier.testTag(ChunksSemantics.ADD_REMOTE_SAVE_TO))
            }
            if (!line.problem) OutlinedButton(onClick = { onOpen(!shown) },
                modifier = Modifier.heightIn(min = 48.dp).testTag(ADD_CHANGE_PLACE).semantics {
                    contentDescription = if (shown) tr("universal_add_layout.close_the_destination_choices",
                        "Close the destination choices") else tr("universal_add_layout.change_destination",
                        "Change destination")
                    stateDescription = if (shown) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed")
                }) { Text(if (shown) tr("common.done", "Done") else tr("universal_add_layout.change", "Change")) }
        }
        if (shown) content()
    }
}

/** The name shown in Chunks only. Saved after a verified new Add. */
@Composable
internal fun UniversalAddDisplayName(text: String, onText: (String) -> Unit, sourceName: String?, enabled: Boolean) {
    val valid = validUniversalAddAlias(text)
    OutlinedTextField(value = text, onValueChange = { onText(it.take(TransferDisplayNames.MAX_ALIAS_LENGTH + 1)) },
        label = { Text(tr("universal_add_layout.display_name_in_chunks_optional", "Display name in Chunks (optional)")) }, maxLines = 3, enabled = enabled, isError = !valid,
        modifier = Modifier.fillMaxWidth())
    val suggestions = remember(sourceName) {
        sourceName?.let { name -> TransferDisplayNames.suggestions(name)
            .filter { it.name != name && validUniversalAddAlias(it.name) } }.orEmpty()
    }
    if (suggestions.isNotEmpty()) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        suggestions.forEach { suggestion ->
            FilterChip(selected = text == suggestion.name, onClick = { onText(suggestion.name) }, enabled = enabled,
                label = { Text(suggestion.name) }, modifier = Modifier.heightIn(min = 48.dp).semantics {
                    contentDescription = tr("universal_add_layout.use_display_name_suggestion",
                        "Use display-name suggestion: {suggestionName}",
                        suggestion.name) })
        }
    }
    Text(if (valid) tr("universal_add_layout.changes_only_the_name_in_chunks_after",
        "Changes only the name in Chunks, after the transfer is added.")
        else tr("universal_add_layout.use_a_visible_name_of_at_most",
            "Use a visible name of at most 160 characters without control characters."),
        color = if (valid) ChunksColors.TextSecondary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}
