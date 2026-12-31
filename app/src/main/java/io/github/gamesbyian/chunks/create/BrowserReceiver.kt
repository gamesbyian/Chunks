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
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.l10n.tr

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
        OutlinedButton({ if (current()) open = true }, button) { Text(tr("create.browser_receiver.set_up_a_browser_receiver_link",
            "Set up a browser receiver link")) }
        return
    }
    var page by remember(plan) { mutableStateOf("") }
    var approved by remember(plan, page) { mutableStateOf(false) }
    var error by remember(plan, page) { mutableStateOf(false) }
    // The address is often copied from a browser: leaving keeps the typed page but needs a new approval.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { approved = false }
    Text(tr("create.browser_receiver.use_only_your_trusted_copy_of_the",
        "Use only your trusted copy of the Chunks browser peer. Enter its lowercase HTTPS address, ending in / without a path or " +
        "port."))
    OutlinedTextField(page, { approved = false; page = it.take(263) }, singleLine = true,
        label = { Text(tr("create.browser_receiver.browser_peer_address", "Browser peer address")) })
    OutlinedButton({ open = false }, button) { Text(tr("create.browser_receiver.clear_receiver", "Clear receiver")) }
    val receiver = page
    val link = remember(plan, receiver) { plan.receiverLink(receiver) }
    if (link == null) {
        if (page.isNotEmpty()) Text(tr("create.browser_receiver.check_the_address_for_links_over_2",
            "Check the address. For links over 2,048 characters, use the code or .torrent."))
        return
    }
    Text(tr("create.browser_receiver.anyone_with_this_link_and_scripts_at",
        "Anyone with this link and scripts at {receiver} can read the filename, size and piece hashes. Apps, history and synced " +
        "clipboards may keep copies. No tracker is included. This opens setup only. The page, signaling and seeder are unverified.",
        receiver))
    fun valid() = open && receiver == page && lifecycle.currentState == Lifecycle.State.RESUMED && current()
    if (!approved) {
        OutlinedButton({ if (valid()) approved = true }, button) { Text(tr("create.browser_receiver.i_trust_for_this_definition",
            "I trust {receiver} for this definition",
            receiver)) }
        return
    }
    Text(tr("create.browser_receiver.scanning_in_a_browser_can_contact_local",
        "Scanning in a browser can contact {receiver}. Local Add can read this QR offline. Share signaling separately.",
        receiver))
    CheckedLinkQr(link, tr("create.browser_receiver.browser_setup", "browser setup")) { approved && valid() }
    val clipboard = rememberInformationClipboard(link, sensitive = true) { approved && valid() }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ error = !clipboard.copy(link) }, place) { Text(tr("create.browser_receiver.copy_browser_setup_link",
            "Copy browser setup link")) }
        OutlinedButton({
            if (approved && valid()) try {
                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), tr("create.browser_receiver.share_browser_setup_link",
                        "Share browser setup link")))
            } catch (_: android.content.ActivityNotFoundException) {
                error = true
            } catch (_: SecurityException) {
                error = true
            }
        }, place) { Text(tr("create.browser_receiver.share_browser_setup_link", "Share browser setup link")) }
    }
    if (error) Text(tr("create.browser_receiver.could_not_hand_off_the_link", "Could not hand off the link."))
}
