package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalTransferConfirmationActions
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.shareReviewedPrivateDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PublicShareFeedPanel(result: TorrentMetainfoBuilder.Result?, canReviewCurrent: () -> Boolean,
                                  isCreateCurrent: () -> Boolean) {
    val context = LocalContext.current
    val store = remember(context) { PublicShareFeedStore(context) }
    val scope = rememberCoroutineScope()
    val currentResult by rememberUpdatedState(result)
    val currentCreation by rememberUpdatedState(canReviewCurrent)
    val currentScreen by rememberUpdatedState(isCreateCurrent)
    var opened by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<PublicShareFeedStore.Read?>(null) }
    var candidate by remember(result) { mutableStateOf<PublicShareFeed.Entry?>(null) }
    var candidateRead by remember(result) { mutableStateOf(false) }
    var reviewAdd by remember(result) { mutableStateOf(false) }
    var reviewShare by remember { mutableStateOf(false) }
    var reviewRemoval by remember { mutableStateOf<PublicShareFeed.Entry?>(null) }
    var working by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun allowed() = opened && currentScreen()

    LaunchedEffect(opened) {
        if (opened) saved = withContext(Dispatchers.IO) { store.read() }
    }
    LaunchedEffect(opened, result) {
        if (opened && result != null && currentCreation()) {
            val reviewed = withContext(Dispatchers.IO) { PublicShareFeed.fromCreated(result) }
            if (allowed() && currentResult === result && currentCreation()) {
                candidate = reviewed
                candidateRead = true
            }
        }
    }

    fun change(success: String, apply: () -> Boolean) {
        if (working || !allowed()) return
        working = true
        scope.launch {
            try {
                val (committed, latest) = withContext(Dispatchers.IO) { apply() to store.read() }
                if (!allowed()) return@launch
                saved = latest
                notice = if (committed) success else "The feed change could not be confirmed. Review the saved entries again."
                reviewAdd = false
                reviewRemoval = null
                reviewShare = false
            } finally {
                working = false
            }
        }
    }

    OutlinedButton(onClick = {
        opened = !opened
        reviewAdd = false
        reviewRemoval = null
        reviewShare = false
    }, enabled = !working, modifier = target.semantics {
        stateDescription = if (opened) "Expanded" else "Collapsed"
    }) { Text("More sharing options") }
    if (!opened) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Public subscription feed", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text("Build an Atom file from public torrents you choose here. The feed shares each title, size and magnet identity. " +
            "Anyone with the file or a published copy can see those entries.", style = MaterialTheme.typography.bodySmall)
        val snapshot = saved as? PublicShareFeedStore.Read.Ready
        if (snapshot == null) {
            Text(if (saved == PublicShareFeedStore.Read.Unavailable) "The saved feed could not be read."
                else "Reading the subscription feed…")
            return@Column
        }
        val draft = snapshot.draft
        val item = candidate
        if (result?.magnet == null && result != null) Text("Private torrents are kept out of public feeds.")
        if (result?.magnet != null && candidateRead && item == null)
            Text("This torrent’s title or definition could not be verified for a public feed.")
        if (item != null && draft?.items.orEmpty().none { it.entry.id == item.id }) {
            if (draft?.items.orEmpty().size >= PublicShareFeed.MAX_ENTRIES) {
                Text("This feed has ${PublicShareFeed.MAX_ENTRIES} entries. Remove an entry to make room.")
            } else if (reviewAdd) {
                Text(item.title)
                Text("${Units.bytes(item.sizeBytes)} · ${item.id}")
                Text("The magnet includes only the torrent identity. Recipients still need a reachable peer.")
                LocalTransferConfirmationActions("Add this public entry", "Cancel", enabled = !working,
                    onConfirm = {
                        change("Public entry added to the feed draft.") {
                            store.add(snapshot, item) { allowed() && currentResult === result && currentCreation() }
                        }
                    }, onCancel = { reviewAdd = false })
            } else OutlinedButton(onClick = {
                reviewShare = false
                reviewRemoval = null
                reviewAdd = true
            }, enabled = !working, modifier = target) { Text("Review this torrent for the feed") }
        }
        if (draft != null) {
            Text(if (draft.items.size == 1) "1 public entry" else "${draft.items.size} public entries")
            for ((entry) in draft.items) {
                Text(entry.title, style = MaterialTheme.typography.bodyMedium)
                Text("${Units.bytes(entry.sizeBytes)} · ${entry.id}", style = MaterialTheme.typography.bodySmall)
                if (reviewRemoval == entry) {
                    Text("Remove this entry from future exports? Existing copies stay with their recipients.")
                    LocalTransferConfirmationActions("Remove feed entry", "Cancel", enabled = !working,
                        onConfirm = { change("Entry removed from future exports.") { store.remove(snapshot, entry.id, ::allowed) } },
                        onCancel = { reviewRemoval = null })
                } else OutlinedButton(onClick = {
                    reviewRemoval = entry
                    reviewAdd = false
                    reviewShare = false
                }, enabled = !working, modifier = target) { Text("Remove ${entry.title}…") }
            }
            if (reviewShare) {
                Text("Share this ${if (draft.items.isEmpty()) "empty" else "reviewed"} feed file with an Android app. " +
                    "The receiving app decides where it is saved or published.")
                LocalTransferConfirmationActions("Share Atom file", "Cancel", enabled = !working, onConfirm = {
                    if (working || !allowed()) return@LocalTransferConfirmationActions
                    working = true
                    scope.launch {
                        try {
                            val shared = shareReviewedPrivateDocument(context, PublicShareFeed.FILE_NAME,
                                reviewedBytes = { if (allowed() && reviewShare && store.read() == snapshot)
                                    PublicShareFeed.encode(draft) else null }) { uri ->
                                check(allowed() && reviewShare)
                                OwnedDiagnosticShare.openChooser(context, uri, PublicShareFeed.MIME, "subscription feed")
                            }
                            if (!shared && allowed()) saved = withContext(Dispatchers.IO) { store.read() }
                            notice = if (shared) "Subscription feed is available in the Android share sheet."
                                else "The feed changed. Review the saved entries before sharing."
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            notice = "The subscription feed could not be prepared for sharing."
                        } finally {
                            reviewShare = false
                            working = false
                        }
                    }
                }, onCancel = { reviewShare = false })
            } else OutlinedButton(onClick = {
                reviewShare = true
                reviewAdd = false
                reviewRemoval = null
            }, enabled = !working, modifier = target) { Text("Review subscription feed export") }
        } else Text("Create a public torrent to choose the first entry.")
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}
