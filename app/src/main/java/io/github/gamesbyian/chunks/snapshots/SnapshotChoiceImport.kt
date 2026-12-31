package io.github.gamesbyian.chunks.snapshots

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rememberGuardedSettingApply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Import suggestions alone. Even identical topics with different outer metadata are refused. */
internal fun SnapshotManifestV1.Verified.choicesFor(source: PendingLocalAdd): SnapshotAddChoices? {
    val identity = source.preview.identity
    val row = identity.v2?.let {
        manifest.bep52.singleOrNull { it.identity == identity && it.hasDefinition }
            ?: return null
    }
    val hash = identity.v2 ?: requireNotNull(identity.v1)
    val original = verifiedMetainfo(hash) ?: return null
    if (!source.stillMatchesReviewedSource(original) || !source.bytes.contentEquals(original)) return null
    return SnapshotAddChoices.from(this, hash, row, original)
}

@Composable
internal fun SnapshotChoiceImport(source: PendingLocalAdd, enabled: Boolean): SnapshotAddChoices? =
    key(source, RemoteCredentialLock.capture(), TransferPrivacyPolicyStore.revision) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val guard = rememberGuardedSettingApply(source) { enabled }
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        var choices by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<SnapshotAddChoices?>(null) }
        var notice by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf("") }
        var awaiting by remember { mutableStateOf(false) }
        var reading by remember { mutableStateOf(false) }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (!awaiting) return@rememberLauncherForActivityResult
            awaiting = false
            val witness = guard.capture()
            if (uri == null || !witness.current()) return@rememberLauncherForActivityResult
            reading = true
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        require(uri.scheme == "content")
                        SnapshotDocumentReaderV1.inspect(context.contentResolver, uri).choicesFor(source)
                    }
                    if (witness.current()) {
                        choices = result
                        if (result == null) notice = tr("snapshots.snapshot_choice_import.choose_a_snapshot_with_file_choices_for",
                            "Choose a snapshot with file choices for this exact .torrent document.")
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (witness.current()) notice = tr("snapshots.snapshot_choice_import.could_not_read_or_verify_this_snapshot",
                        "Could not read or verify this snapshot.")
                } finally { reading = false }
            }
        }
        OutlinedButton(enabled = enabled && !awaiting && !reading, modifier = Modifier.heightIn(min = 48.dp),
            onClick = {
                if (!awaiting && !reading && guard.capture().current()) {
                    notice = ""
                    choices = null
                    awaiting = true
                    try { picker.launch(arrayOf("*/*")) }
                    catch (_: Exception) {
                        awaiting = false
                        notice = tr("common.could_not_open_the_document_picker", "Could not open the document picker.")
                    }
                }
            }) {
            Text(if (reading) tr("common.checking_snapshot", "Checking snapshot…") else tr("snapshots.snapshot_choice_import.load_file_choices_from_chunksnap",
                "Load file choices from .chunksnap"))
        }
        if (notice.isNotEmpty()) Text(notice)
        choices
    }
