package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * An explicitly editable membership for a single scoped torrent.
 * No operation in this card calls rTorrent, edits paths or changes sharing.
 */
@Composable
internal fun TransferCollectionEditor(
    transfer: RemoteTransfer,
    scope: String,
    store: TransferCollectionStore,
    availableCollections: List<String> = emptyList(),
    onMembershipChanged: suspend (List<String>) -> Unit
) {
    TransferCollectionEditor(transfer.hash, transfer.name, scope, store,
        availableCollections, onMembershipChanged = onMembershipChanged)
}

/** Shows suggestions not [listed] already, tells the editor which ones ([shown]) and adds the one a person picks. */
internal typealias CollectionSuggestionSlot = @Composable (listed: (String) -> Boolean, shown: (List<String>) -> Unit, add: (String) -> Unit) -> Unit

/**
 * The one way into a transfer's Collections: a compact button naming its memberships, which opens one editor for
 * reviewing, assigning, removing and creating them. Local transfers use a distinct app-owned identity namespace,
 * never the rTorrent endpoint scope.
 */
@Composable
internal fun TransferCollectionEditor(
    infoHash: String,
    displayName: String,
    scope: String,
    store: TransferCollectionStore,
    availableCollections: List<String> = emptyList(),
    /** Shown above the button where several transfers are listed; Details already names its transfer. */
    title: String? = displayName,
    /** Names worth offering for this transfer. */
    suggestions: CollectionSuggestionSlot? = null,
    /** Less common membership tools for this exact transfer. */
    more: (@Composable () -> Unit)? = null,
    canEdit: () -> Boolean = { true },
    onMembershipChanged: suspend (List<String>) -> Unit
) {
    // Both editor state and its coroutine lifetime belong to this exact transfer.
    // Changing profiles with the same hash must not display the previous result.
    key(scope, infoHash) {
        val draft = rememberSaveable(saver = CollectionDraft.Saver) { CollectionDraft() }
        val read = remember(store) { CollectionRead(store, scope, infoHash) }
        val revision by TransferCollectionStore.membershipRevision.collectAsState()
        LaunchedEffect(read, revision) { read.load() }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (title != null) Text(title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge)
            CollectionsButton(read) { draft.open = true }
        }
        if (draft.open) CollectionsDialog(read, draft, availableCollections, suggestions, more, canEdit, onMembershipChanged)
    }
}

/** What this device has saved for one exact transfer, and the writes that change it. */
private class CollectionRead(private val store: TransferCollectionStore, private val scope: String, private val infoHash: String) {
    var names by mutableStateOf<List<String>?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    var unverified by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)

    suspend fun load(asked: Boolean = false) {
        // A write reads back its own result.
        if (saving) return
        try {
            show(withContext(Dispatchers.IO) { store.observeForEdit(scope, infoHash) })
            if (asked) message = if (unverified) tr("transfer_collection_editor.the_last_save_is_still_not_confirmed",
                "The last save is still not confirmed.") else tr("transfer_collection_editor.collections_reloaded",
                "Collections reloaded.")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            names = null
            failed = true
        }
    }

    /** Returns the exact confirmed memberships. A refused step stops the rest. */
    suspend fun save(remove: Set<String>, add: Set<String>, allowed: () -> Boolean): List<String>? {
        val before = names ?: return null
        if (saving || unverified || !allowed()) return null
        val wanted = (before.map { it.folded() }.toSet() - remove.map { it.folded() }.toSet()) + add.map { it.folded() }
        val confirmed = write(tr("transfer_collection_editor.some_changes_could_not_be_confirmed_the",
            "Some changes could not be confirmed. The list shows what is saved now."), {
            store.save(scope, infoHash, before, remove, add, allowed)
        }) { now -> now.map { it.folded() }.toSet() == wanted }
        return if (confirmed) names else null
    }

    /** Accepts what is stored now as the saved truth after a write whose result was unclear. */
    suspend fun confirm(allowed: () -> Boolean) {
        val shown = names ?: return
        if (saving || !allowed()) return
        if (write(tr("transfer_collection_editor.the_save_is_still_not_confirmed", "The save is still not confirmed."), { store.confirmObserved(scope, infoHash, shown, allowed) }) { it == shown })
            message = tr("transfer_collection_editor.collections_confirmed_saved", "Collections confirmed saved.")
    }

    private suspend fun write(problem: String, action: () -> Boolean, matches: (List<String>) -> Boolean): Boolean {
        saving = true
        message = null
        try {
            val (done, observed) = withContext(Dispatchers.IO) { action() to store.observeForEdit(scope, infoHash) }
            show(observed)
            if (done && !unverified && matches(observed.names)) return true
            message = problem
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            names = null
            failed = true
            message = tr("transfer_collection_editor.the_result_of_the_save_is_unknown",
                "The result of the save is unknown. Reload before trying again.")
        } finally {
            saving = false
        }
        return false
    }

    private fun show(observed: TransferCollectionStore.Observation) {
        names = observed.names
        unverified = observed.writeUnverified
        failed = false
    }
}

private fun String.folded() = lowercase(java.util.Locale.ROOT)

/** Unsaved changes, kept as differences so a list that is read again can't undo or invent one. */
private class CollectionDraft(open: Boolean = false, name: String = "", adds: List<String> = emptyList(), removes: List<String> = emptyList()) {
    var open by mutableStateOf(open)
    var name by mutableStateOf(name)
    var adds by mutableStateOf(adds)
    var removes by mutableStateOf(removes)

    fun selected(name: String, saved: List<String>): Boolean =
        adds.any { it.equals(name, true) } || saved.any { it.equals(name, true) } && removes.none { it.equals(name, true) }

    fun change(name: String, on: Boolean, saved: List<String>) {
        adds = adds.filterNot { it.equals(name, true) }
        removes = removes.filterNot { it.equals(name, true) }
        val member = saved.any { it.equals(name, true) }
        if (on && !member) adds = adds + name
        if (!on && member) removes = removes + name
    }

    fun close() { open = false; name = ""; adds = emptyList(); removes = emptyList() }

    companion object {
        val Saver = androidx.compose.runtime.saveable.Saver<CollectionDraft, ArrayList<Any>>(
            save = { arrayListOf(it.open, it.name, ArrayList(it.adds), ArrayList(it.removes)) },
            restore = { CollectionDraft(it[0] as Boolean, it[1] as String, (it[2] as List<*>).map(Any?::toString), (it[3] as List<*>).map(Any?::toString)) })
    }
}

@Composable
private fun CollectionsButton(read: CollectionRead, onOpen: () -> Unit) {
    val names = read.names
    val state = when {
        read.failed -> "unavailable"
        names == null -> null
        read.unverified -> tr("transfer_collection_editor.save_not_confirmed", "save not confirmed")
        names.isEmpty() -> "none"
        names.size <= 2 -> names.joinToString(", ")
        else -> names.size.toString()
    }
    OutlinedButton(onClick = onOpen, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_COLLECTIONS)) {
        GlyphLabel(R.drawable.chunks_glyph_collection, tr("transfer_collection_editor.collections",
            "Collections{state}",
            (state?.let { ": $it" } ?: "")))
    }
}

@Composable
private fun CollectionsDialog(read: CollectionRead, draft: CollectionDraft, available: List<String>,
                              suggestions: CollectionSuggestionSlot?,
                              more: (@Composable () -> Unit)?, canEdit: () -> Boolean, onMembershipChanged: suspend (List<String>) -> Unit) {
    val coroutines = rememberCoroutineScope()
    val saved = read.names.orEmpty()
    val editable = canEdit()
    val ready = editable && read.names != null && !read.unverified && !read.saving
    val typed = CollectionMembershipRules.cleanName(draft.name)
    val total = saved.size - draft.removes.size + draft.adds.size
    val typedIsNew = typed != null && !draft.selected(typed, saved)
    val fits = total + (if (typedIsNew) 1 else 0) <= CollectionMembershipRules.MAX_PER_TRANSFER
    fun change(name: String, on: Boolean) { if (ready) { read.message = null; draft.change(name, on, saved) } }
    // A save under way can no longer be cancelled, so the editor stays until its result is known.
    fun close() { if (!read.saving) draft.close() }
    ChunksModal(tr("common.collections", "Collections"), ::close, footer = {
        ModalActions(tr("common.cancel", "Cancel"), ::close, if (read.saving) tr("common.saving", "Saving…") else tr("common.save", "Save"),
            ready && fits && (draft.adds.isNotEmpty() || draft.removes.isNotEmpty() || typedIsNew)) {
            // A name still in the field is meant too; pressing Save must not drop it.
            if (typed != null && typedIsNew) { draft.change(typed, true, saved); draft.name = "" }
            // Leaving the screen must not lose the result of a write that already happened.
            coroutines.launch { withContext(kotlinx.coroutines.NonCancellable) {
                val confirmed = read.save(draft.removes.toSet(), draft.adds.toSet(), canEdit)
                if (confirmed != null) {
                    draft.close()
                    onMembershipChanged(confirmed)
                } else {
                    // Keep only what is still to do against the memberships just read.
                    val now = read.names.orEmpty()
                    draft.adds = draft.adds.filter { a -> now.none { it.equals(a, true) } }
                    draft.removes = draft.removes.filter { r -> now.any { it.equals(r, true) } }
                }
            } }
        }
    }) { place ->
        Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CollectionsNotice(read, editable, fits) { reload -> coroutines.launch { if (reload) read.load(true) else read.confirm(canEdit) } }
            val chosen = saved + draft.adds.filter { a -> saved.none { it.equals(a, true) } }
            if (chosen.isNotEmpty()) CollectionsHeading(tr("transfer_collection_editor.this_transfer", "This transfer"))
            chosen.forEach { name -> CollectionCheck(name, draft.selected(name, saved), ready) { change(name, it) } }
            if (read.names != null && chosen.isEmpty()) Text(tr("transfer_collection_editor.not_in_any_collection_yet",
                "Not in any collection yet."), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(draft.name, { draft.name = it; read.message = null }, label = { Text(tr("transfer_collection_editor.new_collection",
                    "New collection")) }, enabled = !read.saving,
                    singleLine = true, modifier = Modifier.weight(1f).testTag("collection-name-input"),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (typedIsNew && ready) { change(typed!!, true); draft.name = "" } }))
                OutlinedButton(onClick = { change(typed!!, true); draft.name = "" }, enabled = ready && typedIsNew && fits,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.add", "Add")) }
            }
            fun listed(name: String) = chosen.any { it.equals(name, true) }
            var suggested by remember { mutableStateOf(emptyList<String>()) }
            suggestions?.invoke(::listed, { suggested = it }) { change(it, true) }
            val others = available.mapNotNull(CollectionMembershipRules::cleanName).distinctBy { it.folded() }
                .filter { name -> !listed(name) && suggested.none { it.equals(name, true) } }.sortedWith(String.CASE_INSENSITIVE_ORDER)
            if (others.isNotEmpty()) CollectionsHeading(tr("common.your_collections", "Your collections"))
            others.forEach { name -> CollectionCheck(name, false, ready) { change(name, it) } }
            more?.invoke()
            Text(tr("transfer_collection_editor.collections_are_kept_on_this_device_files",
                "Collections are kept on this device. Files and sharing don't change."), style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.TextSecondary)
        }
    }
}

@Composable
private fun CollectionsNotice(read: CollectionRead, editable: Boolean, fits: Boolean, act: (reload: Boolean) -> Unit) {
    val text = when {
        read.message != null -> read.message
        read.failed -> tr("transfer_collection_editor.this_transfers_collections_could_not_be_read",
            "This transfer's collections could not be read.")
        read.names == null -> tr("common.loading", "Loading…")
        read.unverified -> tr("transfer_collection_editor.the_last_save_was_not_confirmed_check",
            "The last save was not confirmed. Check the list, then confirm it or reload.")
        !editable -> tr("transfer_collection_editor.refresh_or_reconnect_to_edit_collections_your",
            "Refresh or reconnect to edit collections. Your changes here are kept.")
        !fits -> tr("transfer_collection_editor.a_transfer_can_be_in_up_to",
            "A transfer can be in up to {maxPERTRANSFER} collections.",
            CollectionMembershipRules.MAX_PER_TRANSFER)
        else -> null
    }
    if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (!read.failed && !read.unverified) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (editable && read.unverified && !read.failed) OutlinedButton(onClick = { act(false) }, enabled = !read.saving,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("transfer_collection_editor.confirm_this_list",
                "Confirm this list")) }
        OutlinedButton(onClick = { act(true) }, enabled = !read.saving, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(tr("transfer_collection_editor.reload",
            "Reload")) }
    }
}

@Composable
internal fun CollectionsHeading(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
    modifier = Modifier.padding(top = 8.dp).semantics { heading() })

@Composable
internal fun CollectionCheck(name: String, checked: Boolean, enabled: Boolean, evidence: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled, Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Checkbox("TransferCollectionEditor.1", checked, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            evidence?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary) }
        }
    }
}
