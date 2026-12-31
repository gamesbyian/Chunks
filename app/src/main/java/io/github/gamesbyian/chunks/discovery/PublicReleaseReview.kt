package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.ExternalAddSource
import io.github.gamesbyian.chunks.PublicQr
import io.github.gamesbyian.chunks.QrAddSourceButton
import io.github.gamesbyian.chunks.create.PublicReleaseListing
import io.github.gamesbyian.chunks.rememberInformationClipboard
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun PublicReleaseReview(gate: DiscoveryGate, onReview: (ExternalAddSource) -> Unit) {
    var permission by remember(gate) { mutableStateOf<DiscoveryGate.Ticket?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(modifier = button, onClick = { permission = gate.begin() }) {
        Text(tr("discovery.public_release_review.check_a_public_chunks_release", "Check a public Chunks release"))
    }
    val ticket = permission?.takeIf(gate::stillAllowed) ?: return
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var url by remember { mutableStateOf("") }
    var expected by remember { mutableStateOf("") }
    var login by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(false) }
    var first by remember(ticket) { mutableStateOf<PublicReleaseListing.Received?>(null) }
    var result by remember { mutableStateOf<PublicReleaseListing.Received?>(null) }
    fun current() = permission === ticket && gate.stillAllowed(ticket) &&
        !DiscoveryResults.changingEnabled.value && lifecycle.currentState == Lifecycle.State.RESUMED
    fun clear() {
        first = null
        result = null
        checked = false
    }
    val found = result
    ReviewableAlertDialog(onDismissRequest = { permission = null }, title = { Text(tr("discovery.public_release_review.check_a_shared_release",
        "Check a shared release")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(tr("discovery.public_release_review.scan_or_paste_a_checked_github_or",
                "Scan or paste a checked GitHub or Gitea release URL from the sender. Confirm the expected author separately."))
            if (url.isEmpty()) QrAddSourceButton(
                enabled = !checking, publicQr = PublicQr.RELEASE,
                captureSource = {
                    { permission === ticket && gate.stillAllowed(ticket) && url.isEmpty() && !checking }
                },
                onUseLink = { address ->
                    if (current() && url.isEmpty()) {
                        clear()
                        url = address
                    }
                }
            )
            OutlinedTextField(url, { url = it; clear() }, enabled = !checking, singleLine = true,
                label = { Text(tr("discovery.public_release_review.public_https_release_url", "Public HTTPS release URL")) }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(login, { login = it; clear() }, enabled = !checking, singleLine = true,
                label = { Text(tr("discovery.public_release_review.expected_author_login", "Expected author login")) }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(expected, { expected = it.take(65) }, enabled = !checking, singleLine = true,
                label = { Text(tr("discovery.public_release_review.expected_release_sha_256_optional",
                    "Expected release SHA-256 (optional)")) }, modifier = Modifier.fillMaxWidth())
            Text(tr("discovery.public_release_review.use_all_64_characters_from_a_trusted",
                "Use all 64 characters from a trusted sender. This comparison stays on your device."))
            val host = if (url.startsWith("https://github.com/")) "api.github.com" else tr("discovery.public_release_review.the_gitea_host_in_the_url",
                "the Gitea host in the URL")
            Text(tr("discovery.public_release_review.checking_contacts_without_signing_in_it_sees",
                "Checking contacts {host} without signing in. It sees your IP, repository, tag and release ID.",
                host))
            OutlinedButton(enabled = !checking && url.isNotBlank() && login.isNotBlank(), modifier = button, onClick = {
                if (!current() || checking) return@OutlinedButton
                val target = url
                val author = login
                fun unchanged() = current() && url == target && login == author
                result = null
                checked = false
                checking = true
                scope.launch {
                    try {
                        val release = withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()
                            PublicReleaseListing().receive(target, author) { job.isActive && unchanged() }
                        }
                        if (unchanged()) {
                            if (first == null) first = release
                            result = release
                            checked = true
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (unchanged()) checked = true
                    } finally { checking = false }
                }
            }) { Text(if (checking) tr("common.checking", "Checking…") else if (first != null) tr("discovery.public_release_review.check_release_again",
                "Check release again") else tr("discovery.public_release_review.check_release",
                "Check release")) }
            if (found != null) {
                Text(tr("discovery.public_release_review.release_sha_256", "Release SHA-256 · {revision}", found.revision))
                if (expected.isNotEmpty()) Text(if (found.accepts(expected)) tr("discovery.public_release_review.release_revision_matches",
                    "Release revision matches.")
                    else tr("discovery.public_release_review.release_revision_differs_or_is_incomplete_check",
                        "Release revision differs or is incomplete. Check the sender’s SHA-256 before Add."))
                first?.takeUnless { it === found }?.let { original ->
                    Text(found.changesSince(original))
                    if (original.revision != found.revision) Text(tr("discovery.public_release_review.first_release_sha_256",
                        "First release SHA-256 · {revision}",
                        original.revision))
                }
                val clipboard = rememberInformationClipboard(found, sensitive = true) {
                    current() && result === found && found.accepts(expected)
                }
                OutlinedButton({ clipboard.copy(found.revision) }, modifier = button, enabled = found.accepts(expected)) {
                    Text(tr("common.copy_release_sha_256", "Copy release SHA-256"))
                }
                Text(found.title)
                if (found.description.isNotBlank()) {
                    Text(tr("discovery.public_release_review.publisher_description", "Publisher description"))
                    Text(found.description)
                }
                Text(found.magnet)
                OutlinedButton({ clipboard.copy(found.magnet) }, modifier = button, enabled = found.accepts(expected)) {
                    Text(tr("discovery.public_release_review.copy_release_magnet", "Copy release magnet"))
                }
                Text(tr("discovery.public_release_review.tag_and_release_details_agreed_at_last",
                    "Tag and release details agreed at last check. Compare the hash with the sender. Availability and contents are " +
                    "unverified."))
            } else if (checked) Text(tr("discovery.public_release_review.no_matching_chunks_release_confirmed_check_the",
                "No matching Chunks release confirmed. Check the URL, login and public access."))
        }
    }, confirmButton = {
        if (found != null) TextButton(modifier = button, enabled = found.accepts(expected), onClick = {
            gate.publishIfAllowed(ticket) {
                if (current() && found === result && found.accepts(expected)) {
                    permission = null
                    onReview(ExternalAddSource.Magnet(found.magnet))
                }
            }
        }) { Text(tr("common.review_in_add", "Review in Add")) }
    }, dismissButton = {
        TextButton(modifier = button, onClick = { permission = null }) { Text(tr("common.close", "Close")) }
    })
}
