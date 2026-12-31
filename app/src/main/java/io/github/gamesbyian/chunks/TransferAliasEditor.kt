package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferDisplayNames

internal class TransferAliasEditSession(initialAlias: String?) {
    var editing by mutableStateOf(false)
    var draft by mutableStateOf(initialAlias.orEmpty())
    var problem by mutableStateOf<String?>(null)
}

private val TransferAliasEditSessionSaver = Saver<TransferAliasEditSession, List<String?>>(
    save = { listOf(if (it.editing) "1" else "0", it.draft, it.problem) },
    restore = { fields ->
        TransferAliasEditSession(fields.getOrNull(1)).apply {
            editing = fields.getOrNull(0) == "1"
            problem = fields.getOrNull(2)
        }
    }
)

/** What the Name button of one transfer edits: only the name Chunks shows, for this exact owner and torrent. */
internal class TransferNaming(
    val originalName: String,
    val hash: String,
    val alias: String?,
    val onSave: (String?) -> Boolean,
    /** Held above a list by screens whose rows can be disposed while the editor is open. */
    val session: TransferAliasEditSession? = null,
    /** Confidently identified media (title, year) offered ahead of filename-only suggestions. */
    val identifiedSuggestions: List<io.github.gamesbyian.chunks.model.DisplayNameSuggestion> = emptyList()
)

@Composable
internal fun rememberNamingSession(naming: TransferNaming): TransferAliasEditSession = naming.session
    ?: rememberSaveable(naming.hash, naming.alias, saver = TransferAliasEditSessionSaver) { TransferAliasEditSession(naming.alias) }

internal fun TransferAliasEditSession.begin(alias: String?) {
    problem = null
    draft = alias.orEmpty()
    editing = true
}

/**
 * Changes only Chunks' transfer-list alias. No RPC, data/file rename, or metadata edits.
 * Save is explicit; tapping an automatic suggestion just fills the editable draft.
 */
@Composable
internal fun TransferNameDialog(naming: TransferNaming, editor: TransferAliasEditSession) {
    if (!editor.editing) return
    val original = naming.originalName
    val suggestions = remember(original, naming.identifiedSuggestions) {
        (naming.identifiedSuggestions + TransferDisplayNames.suggestions(original))
            .distinctBy { it.name }.filter { it.name != original }.take(3)
    }
    fun close() {
        editor.editing = false
        editor.problem = null
    }
    fun save(name: String?) {
        try {
            val proposed = name?.let(TransferDisplayNames::validateAlias)
            if (naming.onSave(proposed.takeUnless { it == original })) close()
            else editor.problem = "Could not save the local display name."
        } catch (failure: IllegalArgumentException) {
            editor.problem = failure.message ?: "Invalid display name."
        }
    }
    ChunksModal("Name", ::close, tall = false, footer = {
        ModalActions("Cancel", ::close, "Save name", editor.draft.isNotBlank()) { save(editor.draft) }
    }) { place ->
        Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = editor.draft,
                onValueChange = { editor.draft = it; editor.problem = null },
                label = { Text("Name shown in Chunks") },
                placeholder = { Text(original) },
                modifier = Modifier.fillMaxWidth().testTag("transfer-name-input"),
                maxLines = 3,
                isError = editor.problem != null
            )
            editor.problem?.let { Text(it, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            suggestions.forEach { suggestion ->
                OutlinedButton(
                    onClick = { editor.draft = suggestion.name; editor.problem = null },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .semantics { contentDescription = "Use list-name suggestion: " + suggestion.name }
                ) {
                    // Never conceal the significant suffix of a long episode
                    // or movie title after two lines, especially at large text.
                    Text(suggestion.name, maxLines = Int.MAX_VALUE)
                }
            }
            Text("Original: $original", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            // Also offered while the original shows, because choosing it is what keeps automatic naming away.
            OutlinedButton(onClick = { save(null) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("transfer-name-restore")) { Text("Restore original name") }
            Text("Automatic naming leaves a restored name alone.", style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.TextSecondary)
            Text("Files and sharing keep the original name.", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        }
    }
}
