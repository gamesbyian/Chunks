package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun EarlierLocalMemberships(hash: String, token: String, store: TransferCollectionStore,
                                    allowed: () -> Boolean) {
    val pair = remember(hash) { TorrentIdentity.decode(hash) } ?: return
    val owner = io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes(pair, token)
    if (owner.earlierV1 == null) return
    val engine = LocalEngineHolder.current() ?: return
    val active by rememberUpdatedState(allowed)
    val scope = rememberCoroutineScope()
    var review by remember(engine, owner) { mutableStateOf<TransferCollectionStore.EarlierMemberships?>(null) }
    var busy by remember(engine, owner) { mutableStateOf(false) }
    var message by remember(engine, owner) { mutableStateOf("") }
    fun current() = active() && engine === LocalEngineHolder.current()
    fun check(name: String?) {
        if (busy || !current()) return
        val selected = review
        review = null
        busy = true
        message = ""
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    fun authorized() = isActive && current()
                    engine.withEarlierLocalOwner(owner, ::authorized) {
                        if (name == null) store.earlierMemberships(owner)
                        else selected?.takeIf { store.copyMembership(it, owner, name, ::authorized) }
                    }
                }
                if (current()) {
                    if (name == null) review = result
                    message = when {
                        result != null && name != null -> tr("earlier_local_memberships.added_to", "Added to {name}.", name)
                        result != null -> ""
                        name == null -> tr("earlier_local_memberships.no_earlier_local_memberships_available_to_copy",
                            "No earlier Local memberships available to copy.")
                        else -> tr("earlier_local_memberships.could_not_confirm_the_change_check_the",
                            "Could not confirm the change. Check the current collections.")
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message = tr("earlier_local_memberships.could_not_verify_these_local_collections",
                "Could not verify these Local collections.") }
            finally { busy = false }
        }
    }
    val target = Modifier.heightIn(min = 48.dp)
    val selection = review
    if (selection == null) {
        OutlinedButton(onClick = { check(null) }, enabled = !busy, modifier = target) {
            Text(tr("earlier_local_memberships.review_earlier_local_collections", "Review earlier Local collections"))
        }
    } else if (current()) {
        Text(tr("earlier_local_memberships.these_collections_were_saved_under_the_v1",
            "These collections were saved under the v1 hash and may belong to an earlier transfer. Choose one to add this hybrid " +
            "transfer to. Existing memberships stay unchanged."))
        for (name in selection.available) {
            OutlinedButton(onClick = { check(name) }, modifier = target) { Text(tr("earlier_local_memberships.add_to",
                "Add to {name}",
                name)) }
        }
        OutlinedButton(onClick = { review = null }, modifier = target) { Text(tr("earlier_local_memberships.cancel_collection_copy",
            "Cancel collection copy")) }
    }
    if (message.isNotEmpty()) Text(message)
}
