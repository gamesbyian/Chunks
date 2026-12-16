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
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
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
    var result by remember { mutableStateOf<List<LocalArchiveOutputManifest.Member>?>(null) }
    var refused by remember { mutableStateOf(false) }
    var reviewedMember by remember { mutableStateOf<LocalArchiveOutputManifest.Member?>(null) }
    var publication by remember { mutableStateOf<LocalSevenZipDownloadsPublication.Outcome?>(null) }
    fun currentReviewedMember() = reviewedMember?.takeIf { member -> result.orEmpty().any { it === member } }
    val memberToSave = currentReviewedMember()
    if (!open) {
        OutlinedButton(onClick = { if (owner.current()) open = true },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review 7z contents check") }
    } else {
        if (memberToSave == null) {
            Text("Verify up to 32 files in the current archive, up to 64 GiB in total. The check decodes privately and creates no extracted files.")
        } else {
            SelectableInformation(clipboard) {
                val saveAs = LocalSevenZipDownloadsPublication.requestedName(memberToSave.path)
                Text("Save " + memberToSave.path + " (" + memberToSave.size +
                    " bytes) as a new file in Downloads / Chunks Exports? The source volumes will be kept." +
                    if (saveAs != memberToSave.path) " It is saved as $saveAs with a unique suffix if needed." else "")
            }
        }
        if (attempt == null) {
            OutlinedTextField(
                value = password,
                onValueChange = { if (it.length <= LocalSevenZipWorkerService.MAX_PASSWORD) password = it },
                label = { Text(if (memberToSave == null) "Archive password (optional)" else "Re-enter archive password if required") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                visualTransformation = PasswordVisualTransformation()
            )
            OutlinedButton(onClick = {
                if (!open || attempt != null || !owner.current() || memberToSave !== currentReviewedMember())
                    return@OutlinedButton
                val secret = password.toCharArray()
                password = ""
                if (memberToSave == null) result = null
                refused = false
                publication = null
                attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (memberToSave == null) {
                            val observed = runInterruptible(Dispatchers.IO) {
                                engine()?.verifySevenZipContents(context, review, candidate, secret, owner.current)
                            }
                            if (owner.current()) {
                                result = observed
                                refused = observed == null
                            }
                        } else {
                            val saved = runInterruptible(Dispatchers.IO) {
                                engine()?.publishSevenZipMember(context, review, candidate, memberToSave, secret,
                                    owner.current) ?: LocalSevenZipDownloadsPublication.Outcome.Refused
                            }
                            if (owner.current()) {
                                publication = saved
                                reviewedMember = null
                            }
                        }
                    } finally {
                        secret.fill('\u0000')
                        attempt = null
                    }
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (memberToSave == null) "Verify archive contents" else "Save verified archive file")
            }
            if (memberToSave != null) {
                OutlinedButton(onClick = {
                    password = ""
                    reviewedMember = null
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel save review") }
            }
        } else {
            val progress = when {
                memberToSave != null -> "Saving verified archive file…"
                publication != null -> "Checking save receipt…"
                else -> "Verifying archive contents…"
            }
            Text(progress, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        OutlinedButton(onClick = {
            attempt?.cancel()
            password = ""
            result = null
            refused = false
            reviewedMember = null
            publication = null
            open = false
        }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close contents check") }
    }
    if (refused) Text("Could not verify the exact archive. Check the password, volumes or file format.",
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val verified = result.orEmpty()
    verified.forEach { member ->
        SelectableInformation(clipboard) {
            Text("Verified ${member.path} · ${member.size} bytes\nSHA-256 ${member.sha256}",
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        OutlinedButton(
            onClick = { if (result === verified && owner.current()) clipboard.copy(member.sha256) },
            modifier = Modifier.heightIn(min = 48.dp)
        ) { Text(if (verified.size == 1) "Copy verified SHA-256" else "Copy SHA-256 for " + member.path) }
        if (reviewedMember == null && attempt == null) {
            if (OwnedMediaStoreDocumentPublication.zipMemberMime(LocalSevenZipDownloadsPublication.requestedName(member.path)) != null) {
                OutlinedButton(onClick = {
                    if (result !== verified || !owner.current()) return@OutlinedButton
                    password = ""
                    publication = null
                    reviewedMember = member
                }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (verified.size == 1) "Review save to Downloads" else "Review save for " + member.path)
                }
            } else Text("This verified file type is unavailable for saving to Downloads.")
        }
    }
    val receipt = when (val saved = publication) {
        is LocalSevenZipDownloadsPublication.Outcome.Published ->
            "Saved to Downloads / Chunks Exports: " + saved.receipt.publishedName
        is LocalSevenZipDownloadsPublication.Outcome.PreviouslyPublished ->
            "This exact archive file was already saved."
        is LocalSevenZipDownloadsPublication.Outcome.NeedsAttention ->
            (if (saved.pendingBytesVerified) "The bytes match, but the file is still pending in Downloads."
            else "Could not confirm this save.") + " Operation " + saved.operationId + "."
        LocalSevenZipDownloadsPublication.Outcome.Refused ->
            "Could not save the exact archive file. Check the password and current source volumes."
        null -> null
    }
    receipt?.let {
        SelectableInformation(clipboard) {
            Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
    val needsAttention = publication as? LocalSevenZipDownloadsPublication.Outcome.NeedsAttention
    if (needsAttention != null) {
        OutlinedButton(enabled = attempt == null, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (attempt != null || !owner.current()) return@OutlinedButton
            attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val checked = runInterruptible(Dispatchers.IO) {
                        LocalSevenZipDownloadsPublication.check(context, needsAttention.operationId)
                    }
                    if (owner.current()) publication = checked
                } finally {
                    attempt = null
                }
            }
        }) { Text("Check save receipt") }
    }
}
