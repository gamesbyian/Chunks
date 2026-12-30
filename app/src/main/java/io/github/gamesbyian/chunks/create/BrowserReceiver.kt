package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.OutlinedButton
import android.content.Intent
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.*
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rememberInformationClipboard

/** Conservative subset of browser-peer/site/definition.mjs definitionLink. No navigation or DNS. */
internal fun BrowserSeederExport.receiverLink(page: String): String? {
    if (page.length !in 12..262 || !page.startsWith("https://") || !page.endsWith('/')) return null
    val labels = page.substring(8, page.lastIndex).split('.')
    if (labels.size < 2 || !labels.last().matches(Regex("[a-z]{2,63}"))) return null
    if (labels.any { it.length !in 1..63 || it.startsWith("xn--") || it.startsWith('-') || it.endsWith('-') ||
            it.any { c -> c !in 'a'..'z' && c !in '0'..'9' && c != '-' } }) return null
    val code = peerCode() ?: return null
    return if (page.length + 1 + code.length <= 2048) "$page#$code" else null
}

@Composable
internal fun BrowserReceiver(plan: BrowserSeederExport, current: () -> Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val button = Modifier.heightIn(min = 48.dp)
    var open by remember(plan) { mutableStateOf(false) }
    if (!open) {
        OutlinedButton({ if (current()) open = true }, button) { Text("Set up a browser receiver link") }
        return
    }
    var page by remember(plan) { mutableStateOf("") }
    var approved by remember(plan, page) { mutableStateOf(false) }
    var error by remember(plan, page) { mutableStateOf(false) }
    // The address is often copied from a browser: leaving keeps the typed page but needs a new approval.
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) approved = false }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Text("Use only your trusted copy of the Chunks browser peer. Enter its lowercase HTTPS address, ending in / without a path or port.")
    OutlinedTextField(page, { approved = false; page = it.take(263) }, singleLine = true,
        label = { Text("Browser peer address") })
    OutlinedButton({ open = false }, button) { Text("Clear receiver") }
    val receiver = page
    val link = remember(plan, receiver) { plan.receiverLink(receiver) }
    if (link == null) {
        if (page.isNotEmpty()) Text("Check the address. For links over 2,048 characters, use the code or .torrent.")
        return
    }
    Text("Anyone with this link and scripts at $receiver can read the filename, size and piece hashes. " +
        "Apps, history and synced clipboards may keep copies. No tracker is included. " +
        "This opens setup only. The page, signaling and seeder are unverified.")
    fun valid() = open && receiver == page && lifecycle.currentState == Lifecycle.State.RESUMED && current()
    if (!approved) {
        OutlinedButton({ if (valid()) approved = true }, button) { Text("I trust $receiver for this definition") }
        return
    }
    Text("Scanning in a browser can contact $receiver. Local Add can read this QR offline. Share signaling separately.")
    CheckedLinkQr(link, "browser setup") { approved && valid() }
    val clipboard = rememberInformationClipboard(link, sensitive = true) { approved && valid() }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ error = !clipboard.copy(link) }, place) { Text("Copy browser setup link") }
        OutlinedButton({
            if (approved && valid()) try {
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), "Share browser setup link"))
            } catch (_: android.content.ActivityNotFoundException) {
                error = true
            } catch (_: SecurityException) {
                error = true
            }
        }, place) { Text("Share browser setup link") }
    }
    if (error) Text("Could not hand off the link.")
}
