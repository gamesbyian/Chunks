package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.create.PublicReleaseListing.Result
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.*

/** Independently check the first public page for each selected account. No token or tag lookup. */
internal fun PublicReleaseListing.compareProfiles(entry: PublicShareManifest,
    targets: Map<PublicPublisherProfile, String>, current: () -> Boolean): Map<PublicPublisherProfile, Result>? {
    if (targets.size !in 2..4 || targets.keys.distinctBy { it.repository }.size != targets.size ||
        targets.values.any { !PublicReleaseListing.segment.matches(it) }) return null
    val results = linkedMapOf<PublicPublisherProfile, Result>()
    for ((profile, tag) in targets) {
        if (!current()) return null
        results[profile] = try {
            inspect(profile.repository, profile.login, tag, entry, current = current)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Result.UNCONFIRMED
        }
    }
    return results.takeIf { current() }
}

@Composable
internal fun ComparePublicReleases(entry: PublicShareManifest, saved: List<PublicPublisherProfile>,
                                  enabled: Boolean, current: () -> Boolean) {
    val context = LocalContext.current.applicationContext
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val latest by rememberUpdatedState(current)
    val available by rememberUpdatedState(enabled)
    var open by remember(entry, saved, foreground) { mutableStateOf(false) }
    var busy by remember(entry, saved, foreground, open) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ open = !open }, button, enabled = enabled) {
        Text(if (!open) "Compare public releases" else if (busy) "Stop checking releases" else "Hide comparison")
    }
    if (!open) return
    val scope = rememberCoroutineScope()
    var tags by remember(entry, saved, foreground) { mutableStateOf(emptyMap<PublicPublisherProfile, String>()) }
    var results by remember(entry, saved, foreground) { mutableStateOf<Map<PublicPublisherProfile, Result>?>(null) }
    var failed by remember(entry, saved, foreground) { mutableStateOf(false) }
    Text("Enter tags for two to four different repositories. Leave others blank. Each selected site sees your IP, " +
        "repository and requests for its newest ten public releases and any matching detail. GitHub uses api.github.com. " +
        "Chunks compares the tags and this draft on your device. No sign-in or publishing.")
    for (profile in saved) {
        val tag = tags[profile].orEmpty()
        Text(listOf(profile.label, profile.repository, profile.login).filter { it.isNotEmpty() }.joinToString(" · "))
        OutlinedTextField(tag, {
            tags = if (it.isEmpty()) tags - profile else tags + (profile to it.take(101))
            results = null
            failed = false
        }, label = { Text("Tag for ${profile.repository}") }, singleLine = true, enabled = enabled && !busy,
            isError = tag.isNotEmpty() && !PublicReleaseListing.segment.matches(tag))
        results?.get(profile)?.let { Text(it.description) }
    }
    val chosen = tags
    val distinct = chosen.keys.distinctBy { it.repository }.size == chosen.size
    if (!distinct) Text("Choose just one author per repository.")
    if (failed) Text("The comparison stopped. Check your saved profiles before trying again.")
    OutlinedButton({
        if (busy || !latest() || !open || chosen != tags) return@OutlinedButton
        busy = true
        results = null
        failed = false
        scope.launch {
            try {
                val checked = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && open && latest() && available && chosen == tags &&
                        foreground == TransferPrivacyRuntime.lifecycleRevision
                    PublicReleaseListing().compareProfiles(entry, chosen) {
                        active() && PublicPublisherProfiles.read(context) == saved && active()
                    }
                }
                if (open && latest() && chosen == tags) {
                    results = checked
                    failed = checked == null
                }
            } finally { busy = false }
        }
    }, button, enabled = enabled && !busy && distinct && chosen.size in 2..4 &&
        chosen.values.all { PublicReleaseListing.segment.matches(it) }) {
        Text(if (busy) "Checking public listings…" else "Check ${chosen.size} repositories")
    }
}
