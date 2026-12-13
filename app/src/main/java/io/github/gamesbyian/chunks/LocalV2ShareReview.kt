package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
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
}

@Composable
internal fun VerifiedV2ShareReview(reviewed: Any, current: () -> Boolean, prepare: suspend () -> LocalV2Share?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    val latestPrepare by rememberUpdatedState(prepare)
    var shown by remember(reviewed) { mutableStateOf<LocalV2Share?>(null) }
    var busy by remember(reviewed) { mutableStateOf(false) }
    var message by remember(reviewed) { mutableStateOf("") }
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
            Text("The magnet contains only the full info hashes. A recipient may still need the .torrent for piece layers.")
            for (copy in listOf(false, true)) {
                OutlinedButton(modifier = touch, enabled = !busy, onClick = {
                    check {
                        offerIdentityMagnet(context, requireNotNull(it.magnet), copy)
                        if (copy) "Copied the tracker-free magnet." else "Opened Android sharing for the magnet."
                    }
                }) { Text(if (copy) "Copy magnet link" else "Share magnet link") }
            }
        }
    }
    if (message.isNotEmpty()) Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}
