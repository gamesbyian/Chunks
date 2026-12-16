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
    if (text.length !in 16..140_000) return null
    return try {
        // A browser link is an envelope only. Never fetch it or keep the host with the draft.
        val code = if (text.startsWith("https://") && text.length <= 2048) {
            val link = java.net.URI.create(text)
            val host = link.host ?: return null
            if (host != host.lowercase() || '%' in host) return null
            val port = when (link.port) {
                -1 -> ""
                443 -> return null
                in 1..65535 -> ":${link.port}"
                else -> return null
            }
            val fragment = link.rawFragment ?: return null
            if (text != "https://$host$port/#$fragment") return null
            fragment
        } else text
        if (!code.startsWith("chunks-peer-v1:")) return null
        val encoded = code.substringAfter(':')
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
    }) { Text(if (busy) "Checking browser code…" else "Paste browser peer code or link") }
    if (failed) Text("Copy one public browser code or definition link for a single file up to 64 MiB. The site is never opened.")
}
