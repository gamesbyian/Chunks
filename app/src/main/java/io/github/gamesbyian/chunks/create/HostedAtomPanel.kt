package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.create.HostedAtom.Check
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun HostedAtomPanel(enabled: Boolean, expected: () -> ByteArray?, snapshotName: String? = null, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var matched by remember { mutableStateOf<Triple<String, Check, String?>?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val input = address
    val candidate = if (snapshotName == null) input else publicSnapshotAddress(input, snapshotName)
    if (snapshotName != null) Text("If this file is already public, enter its public HTTPS folder without tokens or sign-in. " +
        "The host sees your IP address and snapshot filename. Chunks checks the file once without your WebDAV credentials.")
    else Text("Already hosting this Atom export? Enter a public HTTPS file URL you control, without tokens or sign-in. " +
        "The host sees your IP address. Chunks downloads the file once and compares it on this device.")
    OutlinedTextField(address, { address = it.take(4097); matched = null }, singleLine = true,
        label = { Text(if (snapshotName == null) "Public Atom URL" else "Public HTTPS folder") }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    if (snapshotName != null && address.isNotEmpty()) Text(candidate ?: "Check the public folder URL and remove any query or fragment.")
    OutlinedButton(onClick = {
        if (checking || address != input || !authorized()) return@OutlinedButton
        val target = candidate ?: return@OutlinedButton
        checking = true
        matched = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        authorized() && address == input
                    val bytes = expected() ?: return@withContext Triple(target, Check.Unconfirmed, null)
                    val check = HostedAtom().inspect(target, bytes, ::active)
                    Triple(target, check, if (check == Check.Exact) io.github.gamesbyian.chunks.storage.sha256(bytes) else null)
                }
                if (address == input && authorized() && lifecycle.currentState == Lifecycle.State.RESUMED)
                    matched = result
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (address == input) matched = Triple(target, Check.Unconfirmed, null)
            } finally { checking = false }
        }
    }, enabled = enabled && !checking && !candidate.isNullOrBlank(), modifier = button) {
        Text(if (checking) "Checking hosted feed…" else "Check hosted Atom feed")
    }
    val observed = remember(matched) { matched?.third?.let { it to java.time.Instant.now() } }
    if (candidate != null) AtomMatchControls(candidate, expected, enabled && !checking,
        observed?.takeIf { matched?.first == candidate }) {
        authorized() && address == input && lifecycle.currentState == Lifecycle.State.RESUMED
    }
    matched?.takeIf { it.first == candidate }?.let { outcome ->
        val (verified, check, digest) = outcome
        val message = when (check) {
            Check.Exact -> "The public file matched this selection at last check. Seeding is unverified."
            Check.Unconfirmed -> "Could not confirm the public file. Check the URL and access before retrying."
            Check.Different -> "The public file differs. Could not compare all entries. Upload the unchanged export."
            is Check.Changes -> "The public file differs. Comparing complete Chunks entries, " +
                "${check.missing} selected torrents are missing, ${check.additional} are extra and " +
                "${check.revised} have a different title, description or date. Entry order can also differ."
        }
        Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (check == Check.Exact && digest != null) {
            val stillChecked: () -> Boolean = {
                authorized() && matched === outcome && address == input
            }
            val clipboard = rememberInformationClipboard(verified, sensitive = true) { stillChecked() }
            OutlinedButton(onClick = { clipboard.copy(verified) }, enabled = enabled, modifier = button) {
                Text("Copy checked feed URL")
            }
            Text("Collection SHA-256 · $digest")
            OutlinedButton(onClick = { clipboard.copy(digest) }, enabled = enabled, modifier = button) {
                Text("Copy collection SHA-256")
            }
            if (enabled) CheckedLinkQr(verified, "feed", stillChecked)
        }
    }
}
