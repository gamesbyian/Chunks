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
    var matched by remember { mutableStateOf<Boolean?>(null) }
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
                    val bytes = expected() ?: return@withContext false
                    HostedAtom().matches(target, bytes, ::active)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                matched = false
            } finally { checking = false }
        }
    }, enabled = enabled && !checking && address.isNotBlank(), modifier = button) {
        Text(if (checking) "Checking hosted feed…" else "Check hosted Atom feed")
    }
    matched?.let { ok ->
        Text(if (ok) "The public file matched this selection at last check. Seeding is unverified."
             else "No exact match confirmed. Check the public URL and upload the unchanged Atom export.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (ok) {
            val verified = address
            val stillChecked: () -> Boolean = {
                authorized() && matched == true && address == verified
            }
            val clipboard = rememberInformationClipboard(verified, sensitive = true) { stillChecked() }
            OutlinedButton(onClick = { clipboard.copy(verified) }, enabled = enabled, modifier = button) {
                Text("Copy checked feed URL")
            }
            if (enabled) CheckedLinkQr(verified, "feed", stillChecked)
        }
    }
}
