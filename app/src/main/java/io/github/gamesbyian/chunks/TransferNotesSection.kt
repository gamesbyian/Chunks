package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import io.github.gamesbyian.chunks.model.TorrentIdentity
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Only compose inside the exact client's already-authorized Details route. */
@Composable
internal fun TransferNotesSection(scope: String, infoHash: String, copyOwner: DetailCopyOwner? = null,
                                  localRegistration: String? = null) {
    val context = LocalContext.current
    val store = remember(context) { TransferNotesStore(context) }
    key(scope, infoHash) {
        ScopedTransferNotes(scope, infoHash, store, copyOwner, localRegistration)
    }
}

@Composable
private fun ScopedTransferNotes(scope: String, infoHash: String, store: TransferNotesStore, copyOwner: DetailCopyOwner?,
                                localRegistration: String?) {
    // Private user text must never enter saved instance state. Leaving or locking Details
    // disposes the editor; a new authorized entry reads the exact persisted value.
    var observed by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var showFull by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    var writeUnverified by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    val coroutine = rememberCoroutineScope()

    LaunchedEffect(reload, store) {
        unavailable = false
        writeUnverified = false
        observed = null
        status = null
        try {
            val note = withContext(Dispatchers.IO) { store.read(scope, infoHash) }
            observed = note.text
            draft = note.text
            editing = false
            writeUnverified = note.writeUnverified
            if (reload != 0 && !writeUnverified) status = "Current saved note loaded."
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            unavailable = true
        }
    }

    fun requestSave(expected: String, proposed: String) {
        if (saving) return
        saving = true
        status = "Saving private note…"
        coroutine.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    store.save(scope, infoHash, expected, proposed)
                }
                observed = result.observed
                when (result.status) {
                    TransferNotesStore.SaveStatus.VERIFIED -> {
                        writeUnverified = false
                        draft = result.observed
                        editing = false
                        status = if (proposed.isEmpty()) "Private note cleared." else "Private note saved."
                    }
                    TransferNotesStore.SaveStatus.CONFLICT -> {
                        unavailable = true
                        status = "The note changed. Reload it before editing again."
                    }
                    TransferNotesStore.SaveStatus.UNVERIFIED -> {
                        writeUnverified = true
                        status = "Save could not be verified. Review the observed note before saving again."
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: RuntimeException) {
                unavailable = true
                observed = null
                status = "Save outcome uncertain. Reload the current note."
            } finally {
                saving = false
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Private note", style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() })
            Text("Stored in Chunks on this device for this client and transfer.",
                style = MaterialTheme.typography.bodySmall)
            val current = observed
            when {
                unavailable -> {
                    Text(if (current == null) "Saved note unavailable." else "Review required before editing.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (editing) Text("Reloading discards your unsaved draft.", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { reload++ }, enabled = !saving,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Reload current note") }
                }
                current == null -> Text("Loading saved note…",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                writeUnverified -> {
                    Text("Current note is not confirmed saved.",
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Text(if (current.isEmpty()) "No note text currently observed." else current)
                    if (editing && draft != current) {
                        Text("Your submitted draft:", style = MaterialTheme.typography.bodySmall)
                        Text(draft)
                        OutlinedButton(onClick = { requestSave(current, draft) }, enabled = !saving,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Save submitted draft instead") }
                    }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(onClick = { requestSave(current, current) }, enabled = !saving,
                            modifier = place) { Text("Confirm save observed note") }
                        OutlinedButton(onClick = { reload++ }, enabled = !saving,
                            modifier = place) { Text("Reload current note") }
                    }
                }
                editing -> {
                    Text("Unsaved changes are discarded when leaving or locking Details.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = draft, onValueChange = {
                            if (it.length <= TransferNotesStore.MAX_LENGTH && '\u0000' !in it) {
                                draft = it
                                status = null
                            }
                        }, label = { Text("Transfer note") }, enabled = !saving,
                        minLines = 3, maxLines = 8,
                        modifier = Modifier.fillMaxWidth().testTag("private-transfer-note-input")
                    )
                    Text("${draft.length} / ${TransferNotesStore.MAX_LENGTH}", style = MaterialTheme.typography.bodySmall)
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(
                            enabled = !saving && draft != current,
                            onClick = { requestSave(current, draft) },
                            modifier = place
                        ) { Text(if (saving) "Saving…" else if (draft.isEmpty()) "Save empty note (clear)" else "Save private note") }
                        OutlinedButton(onClick = { draft = current; editing = false; status = null },
                            enabled = !saving, modifier = place) { Text("Cancel note edit") }
                    }
                }
                else -> {
                    if (current.isEmpty()) {
                        Text("No private note")
                        if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && copyOwner != null &&
                            !localRegistration.isNullOrBlank()) {
                            EarlierLocalRecordReview(infoHash, localRegistration, copyOwner, "note",
                                store::earlierNote, store::copyEarlierNote, { reload++ }) { Text(it.text) }
                        }
                    }
                    else {
                        Text(current, maxLines = if (showFull) Int.MAX_VALUE else 3,
                            overflow = TextOverflow.Ellipsis)
                        OutlinedButton(onClick = { showFull = !showFull },
                            modifier = Modifier.heightIn(min = 48.dp).semantics {
                                stateDescription = if (showFull) "Expanded" else "Collapsed"
                            }) { Text(if (showFull) "Show less note" else "Show full note") }
                    }
                    OutlinedButton(onClick = { draft = current; editing = true; status = null },
                        modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_rename, "Edit private note") }
                    PrivateTransferNoteShare(scope, infoHash, current, store, copyOwner) { reload++ }
                }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}

@Composable
internal fun <T : Any> EarlierLocalRecordReview(
    hash: String, token: String, owner: DetailCopyOwner, label: String,
    load: (io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes) -> T?,
    copy: (T, io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes, () -> Boolean) -> Boolean,
    reload: () -> Unit, display: @Composable (T) -> Unit
) {
    val pair = remember(hash) { TorrentIdentity.decode(hash) } ?: return
    val v1 = pair.v1 ?: return
    if (pair.v2 == null) return
    val engine = LocalEngineHolder.current() ?: return
    val allowed by rememberUpdatedState(owner.current)
    key(pair, token, engine, owner.generation) {
        var choice by remember { mutableStateOf<T?>(null) }
        var busy by remember { mutableStateOf(false) }
        var problem by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        fun current() = allowed() && LocalEngineHolder.current() === engine
        fun review(selected: T?) {
            if (busy || !current()) return
            choice = null
            problem = false
            busy = true
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        synchronized(engine) {
                            val proof = engine.readVerifiedInfohashes(v1)
                            if (!isActive || proof == null || proof.identity != pair || proof.nativeRegistration != token || !current()) null
                            else if (selected == null) load(proof)
                            else selected.takeIf { copy(it, proof) { isActive && current() } }
                        }
                    }
                    if (current()) {
                        if (result == null) problem = true
                        else if (selected == null) choice = result
                        else reload()
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { problem = true }
                finally { busy = false }
            }
        }
        val selected = choice
        val touch = Modifier.heightIn(min = 48.dp)
        if (selected == null) {
            OutlinedButton(onClick = { review(null) }, enabled = !busy, modifier = touch) {
                Text("Review earlier Local $label")
            }
        } else if (current()) {
            Text("Saved under the v1 hash, possibly for an earlier registration. Copy only what you recognize. The original stays unchanged.")
            display(selected)
            ResponsiveActionGroup(maxColumns = 2) { cell ->
                OutlinedButton(onClick = { review(selected) }, modifier = cell) { Text("Copy $label to this hybrid transfer") }
                OutlinedButton(onClick = { choice = null }, modifier = cell) { Text("Cancel $label copy") }
            }
        }
        if (problem) Text("Could not confirm earlier $label for this transfer. Reload to check saved values.")
    }
}
