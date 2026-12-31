package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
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
import io.github.gamesbyian.chunks.l10n.tr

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
            Text(tr("aria2_default_folder.default_folder", "Default folder · {path}", shown.path))
            val chosen = review
            val typed = draft
            when {
                chosen != null -> {
                    Text(tr("aria2_default_folder.save_new_downloads_on_to_instead_of",
                        "Save new downloads on {label} to {chosen} instead of {path}?",
                        label, chosen, shown.path))
                    Text(tr("aria2_default_folder.this_changes_the_daemon_existing_downloads_are",
                        "This changes the daemon. Existing downloads are not moved, restarting aria2 can restore its startup folder, " +
                        "and Chunks does not check that the folder exists or can be written."))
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
                                        !current() -> tr("common.account_changed_reconnect_to_check_the_result",
                                            "Account changed. Reconnect to check the result.")
                                        outcome is SettingEditOutcome.Verified -> tr("aria2_default_folder.verified_on_aria2_default_folder",
                                            "Verified on aria2 · default folder")
                                        outcome is SettingEditOutcome.Refused -> tr("common.nothing_sent",
                                            "Nothing sent. {reason}",
                                            outcome.reason)
                                        outcome is SettingEditOutcome.ChangedSinceReview ->
                                            tr("aria2_default_folder.settings_changed_or_could_not_be_read",
                                                "Settings changed or could not be read. Nothing sent.")
                                        outcome is SettingEditOutcome.Unchanged -> tr("common.already_set_nothing_sent",
                                            "Already set. Nothing sent.")
                                        else -> tr("aria2_default_folder.change_unconfirmed_check_the_folder_before_trying",
                                            "Change unconfirmed. Check the folder before trying again.")
                                    }
                                    draft = null
                                    review = null
                                    busy = false
                                    revision++
                                }
                            }
                        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.apply_folder", "Apply folder")) }
                        OutlinedButton(onClick = { review = null }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back", "Back")) }
                    }
                }
                typed != null -> {
                    OutlinedTextField(value = typed, onValueChange = { draft = it.take(4096) },
                        label = { Text(tr("common.default_folder_on", "Default folder on {label}", label)) }, singleLine = true,
                        isError = !ClientDefaultFolderEditor.validDefaultFolder(typed))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { review = typed },
                            enabled = ClientDefaultFolderEditor.validDefaultFolder(typed) && typed != shown.path,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_folder", "Review folder")) }
                        OutlinedButton(onClick = { draft = null },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                    }
                }
                else -> OutlinedButton(onClick = { message = ""; draft = shown.path },
                    modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_folder, tr("common.change_default_folder",
                        "Change default folder")) }
            }
        }
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
