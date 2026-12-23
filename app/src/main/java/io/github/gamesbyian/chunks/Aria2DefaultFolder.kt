package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.Aria2FolderOption
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientDefaultFolderEditor
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** aria2's default download folder: shown, reviewed, written once and read back. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Aria2DefaultFolder(label: String, owner: Aria2Rpc.RegistrationRead, current: () -> Boolean) {
    val scope = rememberCoroutineScope()
    var folder by remember(owner) { mutableStateOf<Aria2FolderOption?>(null) }
    var draft by remember(owner) { mutableStateOf<String?>(null) }
    var review by remember(owner) { mutableStateOf<String?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }
    var message by remember(owner) { mutableStateOf("") }
    var revision by remember(owner) { mutableIntStateOf(0) }
    LaunchedEffect(owner, revision) {
        folder = try {
            owner.defaultFolder()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
    val shown = folder
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (shown != null) {
            Text("Default folder · ${shown.path}")
            val chosen = review
            val typed = draft
            when {
                chosen != null -> {
                    Text("Save new downloads on $label to $chosen instead of ${shown.path}?")
                    Text("This changes the daemon. Existing downloads are not moved, restarting aria2 can restore " +
                        "its startup folder, and Chunks does not check that the folder exists or can be written.")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            if (!busy && current() && folder === shown) {
                                busy = true
                                message = ""
                                scope.launch {
                                    val outcome = withTimeoutOrNull(90_000) {
                                        owner.folderEditor(current).apply(shown, Unit, chosen)
                                    }
                                    message = when {
                                        !current() -> "Account changed. Reconnect to check the result."
                                        outcome is SettingEditOutcome.Verified -> "Verified on aria2 · default folder"
                                        outcome is SettingEditOutcome.Refused -> "Nothing sent. " + outcome.reason
                                        outcome is SettingEditOutcome.ChangedSinceReview ->
                                            "Settings changed or could not be read. Nothing sent."
                                        outcome is SettingEditOutcome.Unchanged -> "Already set. Nothing sent."
                                        else -> "Change unconfirmed. Check the folder before trying again."
                                    }
                                    draft = null
                                    review = null
                                    busy = false
                                    revision++
                                }
                            }
                        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply folder") }
                        OutlinedButton(onClick = { review = null }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Back") }
                    }
                }
                typed != null -> {
                    OutlinedTextField(value = typed, onValueChange = { draft = it.take(4096) },
                        label = { Text("Default folder on $label") }, singleLine = true,
                        isError = !ClientDefaultFolderEditor.validDefaultFolder(typed))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { review = typed },
                            enabled = ClientDefaultFolderEditor.validDefaultFolder(typed) && typed != shown.path,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review folder") }
                        OutlinedButton(onClick = { draft = null },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                    }
                }
                else -> OutlinedButton(onClick = { message = ""; draft = shown.path },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Change default folder") }
            }
        }
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
