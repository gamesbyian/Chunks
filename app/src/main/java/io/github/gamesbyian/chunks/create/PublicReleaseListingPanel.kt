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
internal fun PublicReleaseListingPanel(entry: PublicShareManifest, enabled: Boolean, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val authorized by rememberUpdatedState(current)
    var address by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var matched by remember { mutableStateOf<Boolean?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    var expanded by remember { mutableStateOf(false) }
    var author by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(1) }
    var tag by remember { mutableStateOf("") }
    OutlinedButton(onClick = { expanded = !expanded }, enabled = enabled && !checking, modifier = button) {
        Text(if (expanded) "Hide release options" else "Prepare a Gitea or GitHub release")
    }
    if (!expanded) return
    Text("Use a public repository you control and an existing neutral tag. Check email visibility first. " +
        "Your account, email, release title and tag may remain in activity feeds after withdrawal.")
    val draft = PublicReleaseListing.body(entry)
    val copy = rememberInformationClipboard(entry, sensitive = true) { authorized() }
    Text(entry.title)
    Text(draft)
    OutlinedButton(onClick = { copy.copy(entry.title) }, enabled = enabled, modifier = button) {
        Text("Copy release title")
    }
    OutlinedButton(onClick = { copy.copy(draft) }, enabled = enabled, modifier = button) {
        Text("Copy release body")
    }
    Text("Publish or edit in Gitea or GitHub. Check one page of 10 public releases and the matching details " +
        "without signing in. The site sees your IP and requested repository.")
    val github = address.startsWith("https://github.com/")
    OutlinedTextField(address, { address = it; matched = null; page = 1 }, singleLine = true,
        label = { Text("https://host/owner/repository") }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(author, { author = it; matched = null }, singleLine = true,
        label = { Text("Release author login") }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(tag, { tag = it; matched = null }, singleLine = true,
        label = { Text("Release tag") }, enabled = enabled && !checking, modifier = Modifier.fillMaxWidth())
    Text(if (github) "GitHub · Anonymous requests to api.github.com" else "Gitea · Anonymous requests to the repository host")
    Text("Release page $page")
    if (page > 1) OutlinedButton(onClick = { page--; matched = null },
        enabled = enabled && !checking, modifier = button) { Text("Newer releases") }
    if (page < 100) OutlinedButton(onClick = { page++; matched = null },
        enabled = enabled && !checking, modifier = button) { Text("Older releases") }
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
                    PublicReleaseListing().verify(target, author, tag, entry, page, ::active)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                matched = false
            } finally { checking = false }
        }
    }, enabled = enabled && !checking && address.isNotBlank() && author.isNotBlank() && tag.isNotBlank(), modifier = button) {
        Text(if (checking) "Checking listing…" else "Check public release listing")
    }
    matched?.let { ok ->
        Text(if (ok) "The public listing and release matched at last check. Seeding is unverified."
             else "No exact match confirmed on this page. Check the page, repository, author, tag and release text.",
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (ok) {
            val verified = "$address/releases/tag/$tag"
            val stillChecked: () -> Boolean = {
                authorized() && matched == true && "$address/releases/tag/$tag" == verified
            }
            val clipboard = rememberInformationClipboard(verified, sensitive = true) { stillChecked() }
            OutlinedButton(onClick = { clipboard.copy(verified) }, enabled = enabled, modifier = button) {
                Text("Copy checked release URL")
            }
            if (enabled) CheckedLinkQr(verified, "release", stillChecked)
        }
    }
}
