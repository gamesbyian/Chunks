package io.github.gamesbyian.chunks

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
import io.github.gamesbyian.chunks.l10n.tr

// Routes the draft to the offline action only. browserPeerDraft validates the entire envelope.
internal fun isBrowserPeerInput(text: String) = text.startsWith("chunks-peer-v1:") ||
    (text.length <= 2048 && text.startsWith("https://") &&
        text.substringAfter('#', "").startsWith("chunks-peer-v1:"))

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

/** Review the exact field when present. Only the explicit Paste action reads clipboard text. Never resolve a clipboard URI or save the pasted code. */
@Composable
internal fun PasteBrowserDefinition(field: String, onReview: (PendingLocalAdd) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(onReview)
    TextButton(enabled = !busy, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        val revision = TransferPrivacyRuntime.lifecycleRevision
        val visibility = TransferPrivacyRuntime.visibilityRevision
        val text = if (field.isNotBlank()) field else AddSourceClipboard.localText(context)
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
    }) {
        Text(when {
            busy -> tr("paste_browser_definition.checking_browser_code", "Checking browser code…")
            field.isNotBlank() -> tr("paste_browser_definition.review_browser_definition_offline", "Review browser definition offline")
            else -> tr("paste_browser_definition.paste_browser_peer_code_or_link", "Paste browser peer code or link")
        })
    }
    if (failed) Text(tr("paste_browser_definition.copy_one_public_browser_code_or_definition",
        "Copy one public browser code or definition link for a single file up to 64 MiB. The site is never opened."))
}
