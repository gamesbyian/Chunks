package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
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

@Composable
internal fun EarlierLocalMemberships(hash: String, token: String, store: TransferCollectionStore,
                                    allowed: () -> Boolean) {
    val pair = remember(hash) { TorrentIdentity.decode(hash) } ?: return
    val v1 = pair.v1 ?: return
    if (pair.v2 == null) return
    val engine = LocalEngineHolder.current() ?: return
    val active by rememberUpdatedState(allowed)
    val scope = rememberCoroutineScope()
    var review by remember(engine, token) { mutableStateOf<TransferCollectionStore.EarlierMemberships?>(null) }
    var busy by remember(engine, token) { mutableStateOf(false) }
    var message by remember(engine, token) { mutableStateOf("") }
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
                    synchronized(engine) {
                        val proof = engine.readVerifiedInfohashes(v1)
                        if (!isActive || proof == null || proof.identity != pair ||
                            proof.nativeRegistration != token || !current()) null
                        else if (name == null) store.earlierMemberships(proof)
                        else selected?.takeIf { store.copyMembership(it, proof, name) { isActive && current() } }
                    }
                }
                if (current()) {
                    if (name == null) review = result
                    message = when {
                        result != null && name != null -> "Added to $name."
                        result != null -> ""
                        name == null -> "No earlier Local memberships available to copy."
                        else -> "Could not confirm the change. Check the current collections."
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { message = "Could not verify these Local collections." }
            finally { busy = false }
        }
    }
    val target = Modifier.heightIn(min = 48.dp)
    val selection = review
    if (selection == null) {
        OutlinedButton(onClick = { check(null) }, enabled = !busy, modifier = target) {
            Text("Review earlier Local collections")
        }
    } else if (current()) {
        Text("These collections were saved under the v1 hash and may belong to an earlier transfer. " +
            "Choose one to add this hybrid transfer to. Existing memberships stay unchanged.")
        for (name in selection.available) {
            OutlinedButton(onClick = { check(name) }, modifier = target) { Text("Add to $name") }
        }
        OutlinedButton(onClick = { review = null }, modifier = target) { Text("Cancel collection copy") }
    }
    if (message.isNotEmpty()) Text(message)
}
