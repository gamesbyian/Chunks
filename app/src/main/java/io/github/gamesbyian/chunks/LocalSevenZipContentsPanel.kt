package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

@Composable
internal fun LocalSevenZipContentsPanel(
    review: LocalSevenZipInventory.Review, candidate: SevenZipVolumeReview.Group,
    engine: () -> LocalDetailsPort?, owner: DetailCopyOwner, clipboard: InformationClipboard
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var attempt by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<LocalArchiveOutputManifest.Member?>(null) }
    var refused by remember { mutableStateOf(false) }
    if (!open) {
        OutlinedButton(onClick = { if (owner.current()) open = true },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review 7z contents check") }
    } else {
        Text("Verify one regular file up to 16 MiB from the current archive. The check creates no extracted file.")
        if (attempt == null) {
            OutlinedTextField(
                value = password,
                onValueChange = { if (it.length <= LocalSevenZipWorkerService.MAX_PASSWORD) password = it },
                label = { Text("Archive password (optional)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                visualTransformation = PasswordVisualTransformation()
            )
            OutlinedButton(onClick = {
                if (attempt != null || !owner.current()) return@OutlinedButton
                val secret = password.toCharArray()
                password = ""
                result = null
                refused = false
                attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val observed = runInterruptible(Dispatchers.IO) {
                            engine()?.verifySevenZipContents(context, review, candidate, secret, owner.current)
                        }
                        if (owner.current()) {
                            result = observed
                            refused = observed == null
                        }
                    } finally {
                        secret.fill('\u0000')
                        attempt = null
                    }
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Verify archive contents") }
        } else Text("Verifying archive contents…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = {
            attempt?.cancel()
            password = ""
            result = null
            refused = false
            open = false
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close contents check") }
    }
    if (refused) Text("Could not verify the exact archive. Check the password, volumes or file format.",
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    result?.let { member ->
        SelectableInformation(clipboard) {
            Text("Verified ${member.path} · ${member.size} bytes\nSHA-256 ${member.sha256}",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        OutlinedButton(
            onClick = { if (result === member && owner.current()) clipboard.copy(member.sha256) },
            modifier = Modifier.heightIn(min = 48.dp)
        ) { Text("Copy verified SHA-256") }
    }
}
