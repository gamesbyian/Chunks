package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalV2ShareReview(reviewed: LocalVerifiedInfohashes, engine: () -> LocalDetailsPort?, current: () -> Boolean) {
    val provider by rememberUpdatedState(engine)
    VerifiedV2ShareReview(reviewed, current) {
        withContext(Dispatchers.IO) { LocalV2Share.prepare(provider(), reviewed) }
    }
    VerifiedV2AddressedShare(reviewed, current) {
        withContext(Dispatchers.IO) { V2AddressedShare.read(provider(), reviewed) }
    }
}

/** A separate choice after tracker-free sharing: the same definition with its addresses, confirmed again. */
@Composable
internal fun VerifiedV2AddressedShare(reviewed: Any, current: () -> Boolean, read: suspend () -> V2AddressedShare?) =
    key(reviewed) {
        val scope = rememberCoroutineScope()
        val allowed by rememberUpdatedState(current)
        val latest by rememberUpdatedState(read)
        var shown by remember { mutableStateOf<V2AddressedShare?>(null) }
        var busy by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf("") }
        OutlinedButton(onClick = {
            if (!busy && allowed()) {
                busy = true
                scope.launch {
                    try {
                        val fresh = latest()
                        shown = fresh.takeIf { allowed() }
                        message = if (shown == null)
                            "There are no tracker or web seed addresses that can be reviewed and shared." else ""
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        shown = null
                        message = "The definition could not be read. Nothing was shared."
                    } finally { busy = false }
                }
            }
        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Review sharing with addresses") }
        shown?.let { share ->
            androidx.compose.runtime.key(share) {
                SensitiveDefinitionShare(share, ADDRESSED_V2_SHARE_TAG, { latest()?.document }, null, ::offerIdentityMagnet,
                    current = { shown === share && allowed() }, busy = { busy }, setBusy = { busy = it },
                    report = { message = it })
            }
        }
        if (message.isNotEmpty()) Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }

internal const val ADDRESSED_V2_SHARE_TAG = "chunks.details.share_addressed_v2"

@Composable
internal fun VerifiedV2ShareReview(reviewed: Any, current: () -> Boolean, prepare: suspend () -> LocalV2Share?) = key(reviewed) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    val latestPrepare by rememberUpdatedState(prepare)
    var shown by remember { mutableStateOf<LocalV2Share?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val touch = Modifier.heightIn(min = 48.dp)
    fun check(offer: (suspend (LocalV2Share) -> String)? = null) {
        if (busy || !allowed()) return
        val prior = shown
        busy = true
        message = "Checking the definition and piece layers…"
        scope.launch {
            try {
                val fresh = latestPrepare()
                if (!allowed()) {
                    shown = null
                    message = "This transfer is no longer current. Review it again before sharing."
                    return@launch
                }
                if (fresh == null || offer != null && (prior == null || !fresh.bytes.contentEquals(prior.bytes))) {
                    shown = null
                    message = "The exact definition and piece layers could not be confirmed for sharing. Nothing shared."
                } else {
                    shown = fresh
                    message = offer?.invoke(fresh).orEmpty()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = "Android sharing could not be confirmed. No action was repeated."
            } finally { busy = false }
        }
    }
    OutlinedButton(onClick = { check() }, enabled = !busy, modifier = touch) {
        Text("Review tracker-free sharing")
    }
    shown?.let { review ->
        val definition = review.preview
        Text("${definition.name} · ${definition.fileCount} files · ${definition.sizeBytes} bytes")
        Text("The copy contains file names, the original info dictionary and verified piece layers. " +
            "Tracker addresses, web seeds and comments are left out. The receiving app controls the copy.")
        if (definition.isPrivate) Text("Private torrent. The recipient needs their own tracker access. " +
            "Share only if your tracker permits it.")
        OutlinedButton(modifier = touch, enabled = !busy, onClick = {
            check {
                offerMetainfoShareCopy(context, it.filename, it.bytes) { allowed() }
                "Opened Android sharing for a tracker-free copy."
            }
        }) { Text("Share copy without trackers") }
        if (review.magnet != null) {
            var includeName by remember(review) { mutableStateOf(false) }
            Text("The magnet contains the full info hashes. A recipient may still need the .torrent for piece layers.")
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = includeName, onCheckedChange = { includeName = it }, enabled = !busy,
                    modifier = touch.semantics { contentDescription = "Include the torrent name in the magnet" })
                Text("Include the torrent name in the magnet")
            }
            for (copy in listOf(false, true)) {
                OutlinedButton(modifier = touch, enabled = !busy, onClick = {
                    val named = includeName
                    check {
                        val offered = offerIdentityMagnet(context, requireNotNull(it.publicMagnet(named)), copy)
                        when {
                            !offered && copy -> "Could not copy the magnet."
                            !offered -> "Android sharing could not be opened. Nothing was shared."
                            copy -> "Copied the tracker-free magnet."
                            else -> "Opened Android sharing for the magnet."
                        }
                    }
                }) { Text(if (copy) "Copy magnet link" else "Share magnet link") }
            }
        }
    }
    if (message.isNotEmpty()) Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
