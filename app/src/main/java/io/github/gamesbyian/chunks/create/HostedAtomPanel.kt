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
internal fun HostedAtomPanel(enabled: Boolean, expected: () -> ByteArray?, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var matched by remember { mutableStateOf<Check?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Text("Already hosting this Atom export? Enter a public HTTPS file URL you control, without tokens or sign-in. " +
        "The host sees your IP address. Chunks downloads the file once and compares it on this device.")
    OutlinedTextField(address, { address = it; matched = null }, singleLine = true,
        label = { Text("Public Atom URL") }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    OutlinedButton(onClick = {
        if (checking || !authorized()) return@OutlinedButton
        val target = address
        checking = true
        matched = null
        scope.launch {
            try {
                matched = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        authorized() && address == target
                    val bytes = expected() ?: return@withContext Check.Unconfirmed
                    HostedAtom().inspect(target, bytes, ::active)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                matched = Check.Unconfirmed
            } finally { checking = false }
        }
    }, enabled = enabled && !checking && address.isNotBlank(), modifier = button) {
        Text(if (checking) "Checking hosted feed…" else "Check hosted Atom feed")
    }
    matched?.let { check ->
        val message = when (check) {
            Check.Exact -> "The public file matched this selection at last check. Seeding is unverified."
            Check.Unconfirmed -> "Could not confirm the public file. Check the URL and access before retrying."
            Check.Different -> "The public file differs. Could not compare all entries. Upload the unchanged export."
            is Check.Changes -> "The public file differs. Comparing listings readable by Discovery, " +
                "${check.missing} selected torrents are missing, ${check.additional} are extra and " +
                "${check.revised} have a different title or date. Descriptions or formatting can also differ."
        }
        Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (check == Check.Exact) {
            val verified = address
            val stillChecked: () -> Boolean = {
                authorized() && matched == Check.Exact && address == verified
            }
            val clipboard = rememberInformationClipboard(verified, sensitive = true) { stillChecked() }
            OutlinedButton(onClick = { clipboard.copy(verified) }, enabled = enabled, modifier = button) {
                Text("Copy checked feed URL")
            }
            if (enabled) CheckedLinkQr(verified, "feed", stillChecked)
        }
    }
}
