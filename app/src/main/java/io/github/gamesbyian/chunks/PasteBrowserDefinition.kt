package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun browserPeerDraft(text: String): PendingLocalAdd? {
    if (text.length !in 16..140_000 || !text.startsWith("chunks-peer-v1:")) return null
    return try {
        val encoded = text.substringAfter(':')
        val bytes = Base64.getDecoder().decode(encoded)
        if (Base64.getEncoder().encodeToString(bytes) != encoded) return null
        PendingLocalAdd(TorrentMetainfoReader.browserDefinition(bytes), bytes)
    } catch (_: RuntimeException) {
        null
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
}

/** Explicit text paste only. Never resolve a clipboard URI or save the pasted code. */
@Composable
internal fun PasteBrowserDefinition(onReview: (PendingLocalAdd) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(onReview)
    TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        val revision = TransferPrivacyRuntime.lifecycleRevision
        val visibility = TransferPrivacyRuntime.visibilityRevision
        val text = try {
            context.getSystemService(ClipboardManager::class.java)?.primaryClip
                ?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text
                ?.takeIf { it.length <= 140_000 }?.toString()?.trim()
        } catch (_: RuntimeException) { null }
        busy = true
        failed = false
        scope.launch {
            val draft = withContext(Dispatchers.Default) { text?.let(::browserPeerDraft) }
            busy = false
            if (lifecycle.currentState == Lifecycle.State.RESUMED &&
                revision == TransferPrivacyRuntime.lifecycleRevision &&
                visibility == TransferPrivacyRuntime.visibilityRevision) {
                if (draft == null) failed = true else latest(draft)
            }
        }
    }) { Text(if (busy) "Checking browser code…" else "Paste browser peer code") }
    if (failed) Text("Copy one complete public browser peer code for a single file up to 64 MiB.")
}
