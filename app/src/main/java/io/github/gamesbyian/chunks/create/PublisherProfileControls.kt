package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PublisherProfileControls(
    entry: PublicShareManifest, verified: PublicPublisherProfile?, enabled: Boolean, current: () -> Boolean,
    onPublishing: (Boolean) -> Unit, apply: (PublicPublisherProfile) -> Unit
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(current)
    val latestVerified by rememberUpdatedState(verified)
    var open by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf<List<PublicPublisherProfile>?>(null) }
    var edit by remember { mutableStateOf<PublicPublisherProfile?>(null) }
    var remove by remember { mutableStateOf<PublicPublisherProfile?>(null) }
    val button = Modifier.heightIn(min = 48.dp)
    fun active() = open && latest() && lifecycle.currentState == Lifecycle.State.RESUMED
    OutlinedButton(enabled = enabled && !busy, modifier = button, onClick = {
        if (!latest()) return@OutlinedButton
        edit = null
        open = !open
        remove = null
        rows = null
    }) { Text(if (open) "Hide publisher profiles" else "Publisher profiles") }
    if (!open) return
    LaunchedEffect(Unit) {
        busy = true
        try {
            val saved = withContext(Dispatchers.IO) { PublicPublisherProfiles.read(context) }
            if (active()) rows = saved
        } finally { busy = false }
    }
    Text("Save a public repository and author after checking a release. Profiles stay on this device. " +
        "Using one clears the tag and check result. It never signs in or publishes.")
    val saved = rows
    if (busy) {
        Text("Checking saved profiles…")
        return
    }
    if (saved == null) {
        Text("Could not confirm saved profiles. Reopen to check.")
        return
    }
    fun change(row: PublicPublisherProfile, save: Boolean, label: String? = null) {
        if (busy || !active()) return
        busy = true
        scope.launch {
            try {
                rows = withContext(Dispatchers.IO) {
                    if (label != null) PublicPublisherProfiles.rename(context, saved, row, label, ::active)
                    else PublicPublisherProfiles.change(context, saved, row, save) {
                        active() && (!save || latestVerified == row)
                    }
                }
                edit = null
                remove = null
            } finally { busy = false }
        }
    }
    if (verified != null && saved.none(verified::sameAccount) && saved.size < PublicPublisherProfiles.LIMIT) {
        OutlinedButton(onClick = { change(verified, true) }, enabled = enabled, modifier = button) {
            Text("Save ${verified.login} · ${verified.repository}")
        }
    }
    if (saved.size >= 2) ComparePublicReleases(entry, saved, enabled, ::active, onPublishing)
    if (saved.isEmpty()) Text("No publisher profiles saved.")
    if (saved.size == PublicPublisherProfiles.LIMIT) Text("Remove a profile to save another.")
    for (row in saved) {
        if (row.label.isNotEmpty()) Text(row.label)
        Text("${row.repository} · ${row.login}")
        if (edit == row) {
            var name by remember(row) { mutableStateOf(row.label) }
            val valid = PublicPublisherProfile.validLabel(name.trim())
            OutlinedTextField(name, { name = it }, singleLine = true, isError = !valid, enabled = enabled,
                label = { Text("Publisher profile name") },
                supportingText = { Text("Local only. Use up to 64 letters, numbers or symbols. Leave blank to remove the name.") })
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { change(row, false, name.trim()) },
                    enabled = enabled && valid && name.trim() != row.label, modifier = place) { Text("Save profile name") }
                OutlinedButton(onClick = { edit = null }, modifier = place) { Text("Cancel naming") }
            }
        } else if (remove == row) {
            Text("Remove this local profile? Published releases will stay on the site.")
            OutlinedButton(onClick = { change(row, false) }, enabled = enabled, modifier = button) { Text("Confirm removal") }
            OutlinedButton(onClick = { remove = null }, modifier = button) { Text("Keep profile") }
        } else {
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = {
                    if (active()) {
                        apply(row.copy(label = ""))
                        open = false
                    }
                }, enabled = enabled, modifier = place) { Text("Use this profile") }
                OutlinedButton(onClick = { edit = row; remove = null }, enabled = enabled, modifier = place) {
                    Text(if (row.label.isEmpty()) "Name profile" else "Rename profile")
                }
                OutlinedButton(onClick = { edit = null; remove = row }, enabled = enabled, modifier = place) { Text("Remove profile") }
            }
        }
    }
}
