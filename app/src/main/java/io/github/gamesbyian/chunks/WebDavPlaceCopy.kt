package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun WebDavPlaceCopy(source: LocalWebDavDelivery.Source, from: WebDavDelivery.ReviewedPlace,
                             receipt: LocalWebDavReceiptJournal.Pending, enabled: Boolean,
                             current: () -> Boolean) {
    val revision = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val visibility = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision
    var relay by remember(source, from, receipt, revision, visibility, enabled) { mutableStateOf<LocalSftpDelivery.FromDav?>(null) }
    OutlinedButton({
        if (enabled && current()) relay = LocalSftpDelivery.FromDav(source, from, receipt) {
            current() && visibility == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision
        }
    }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("web_dav_place_copy.copy_or_resume_to_sftp",
        "Copy or resume {receiptName} to SFTP…",
        receipt.name)) }
    relay?.let { grant ->
        if (enabled && current()) SftpDialog(source.transfer, { source.engine }, revision, grant) { relay = null }
    }
    CopyToDav(source, "${from.place.collection} · ${from.place.principal}", receipt,
        tr("web_dav_place_copy.copy_or_resume_to_another_webdav_folder",
            "Copy or resume {receiptName} to another WebDAV folder…",
            receipt.name), enabled, current, from.place) { context, checked, _, active ->
        LocalWebDavDelivery.relay(context, source, from, receipt, checked, current = active).copyMessage()
    }
}

@Composable
internal fun CopyToDav(source: LocalWebDavDelivery.Source, origin: String, receipt: LocalWebDavReceiptJournal.Pending,
                       label: String, enabled: Boolean, current: () -> Boolean, previous: WebDavPlace? = null,
                       canOpen: Boolean = true, takePassword: () -> String = { "" },
                       initialRequirements: FolderRequirements = FolderRequirements(),
                       batch: List<Pair<LocalWebDavDelivery.Source, LocalWebDavReceiptJournal.Pending>> = emptyList(),
                       relay: (android.content.Context, WebDavDelivery.ReviewedPlace, String, () -> Boolean) -> String) {
    val context = LocalContext.current.applicationContext
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val button = Modifier.heightIn(min = 48.dp)
    var open by remember(source, origin, receipt, foreground, visibility, batch) { mutableStateOf(false) }
    OutlinedButton({ if (current()) open = true }, button, enabled = enabled && canOpen) {
        Text(label)
    }
    if (!open) return
    val scope = rememberCoroutineScope()
    val route = remember { WebTraffic.DAV_RELAY.lease() }
    val fence = remember { LocalMutationFence.revision.snapshot() }
    val allowed by rememberUpdatedState(enabled)
    var busy by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    // A large copy takes long enough for the screen to time out, which would end it.
    KeepScreenOnWhile(busy)
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var secret by remember(address, username) { mutableStateOf("") }
    var destination by remember { mutableStateOf<WebDavDelivery.ReviewedPlace?>(null) }
    var message by remember { mutableStateOf("") }
    fun active() = open && allowed && route.current() && current() && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        visibility == TransferPrivacyRuntime.visibilityRevision && LocalMutationFence.revision.isCurrent(fence)
    var requirements by remember(initialRequirements) { mutableStateOf(initialRequirements) }
    val checked = destination
    fun submit() {
        if (busy || finished || !active() || checked !== destination) return
        val place = checked?.place ?: WebDavPlace.review(address, username, secret)
        if (place == null || !place.relayDestination() || (previous != null && place.sameFolder(previous))) {
            message = tr("web_dav_place_copy.use_a_different_https_folder_ending_in",
                "Use a different HTTPS folder ending in / without a trailing host dot or unnecessary escapes. Check prior deliveries " +
                "at their original address before copying.")
            return
        }
        val guard = requirements.guard(context)
        busy = true
        message = if (checked == null) tr("web_dav_place_copy.checking_destination", "Checking destination…") else tr("web_dav_place_copy.checking_copying_and_reading_back",
            "Checking, copying and reading back…")
        scope.launch {
            try {
                if (checked == null) {
                    val target = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        WebDavDelivery(WebTraffic.DAV_RELAY, route).inspect(place) { job.isActive && active() }
                    }
                    if (active()) {
                        destination = target
                        secret = ""
                        message = ""
                    }
                } else {
                    finished = true
                    val credential = takePassword()
                    val result = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        relay(context, checked, credential) {
                            job.isActive && active() && destination === checked && guard.permits() && active()
                        }
                    }
                    message = result + guard.explanation()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = if (checked == null) tr("web_dav_place_copy.could_not_confirm_this_folder", "Could not confirm this folder.")
                    else tr("web_dav_place_copy.copy_unconfirmed_check_delivery_history_at_the",
                        "Copy unconfirmed. Check delivery history at the destination before continuing.{explanation}",
                        guard.explanation())
            } finally { busy = false }
        }
    }
    ReviewableAlertDialog(onDismissRequest = { open = false }, title = { Text(tr("web_dav_place_copy.copy_to_webdav", "Copy to WebDAV")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (batch.isNotEmpty()) {
                    Text(tr("web_dav_place_copy.from", "From {origin}", origin))
                    for ((file, saved) in batch) Text(tr("web_dav_place_copy.bytes_sha_256",
                        "{memberPath} · {savedName} · {savedCount} bytes\nSHA-256 {digest}",
                        file.memberPath, saved.name, saved.size, saved.digest))
                } else Text(tr("web_dav_place_copy.from_bytes_sha_256",
                    "From {origin}\n{receiptName} · {receiptCount} bytes\nSHA-256 {digest}",
                    origin, receipt.name, receipt.size, receipt.digest))
                if (checked == null) {
                    Text(tr("web_dav_place_copy.checking_sends_this_separate_sign_in_to",
                        "Checking sends this separate sign-in to the destination using the WebDAV remote copy destination route. No " +
                        "file is copied until you confirm."))
                    OutlinedTextField(address, { if (it.length <= 1400) { secret = ""; address = it } }, label = { Text(tr("web_dav_place_copy.destination_https_folder",
                        "Destination HTTPS folder")) },
                        singleLine = true, enabled = !busy)
                    HomeServiceAccess(address, HomeServices.Use.WEBDAV, enabled = true)
                    OutlinedTextField(username, { if (it.length <= 128) { secret = ""; username = it } }, label = { Text(tr("web_dav_place_copy.destination_username",
                        "Destination username")) },
                        singleLine = true, enabled = !busy)
                    SecurePasswordInput(secret, { if (it.length <= 512) secret = it }, label = tr("web_dav_place_copy.destination_password",
                        "Destination password"), enabled = !busy)
                } else {
                    Text(tr("web_dav_place_copy.to", "To {collection} · {principal}", checked.place.collection, checked.place.principal))
                    if (batch.isNotEmpty()) {
                        FolderNetworkReview()
                        FolderConditions(requirements, busy || finished) { requirements = it }
                        Text(batch.joinToString("\n") { it.first.destinationPattern(false) })
                        Text(tr("web_dav_place_copy.check_existing_destination_copies_against_saved_digests",
                            "Check existing destination copies against saved digests and copy only missing files through this device. " +
                            "Up to {value} bytes of file traffic. Stop at the first uncertain result. No replacement or removal. " +
                            "Anyone with access to the destination may read these copies.",
                            3 * batch.sumOf { it.second.size }))
                    } else {
                        Text(source.destinationPattern(false))
                        Text(tr("web_dav_place_copy.download_through_this_device_verify_upload_a",
                            "Download through this device, verify, upload a new copy and verify by reading it back. Up to {value} " +
                            "bytes of file traffic. No replacement or removal. Anyone with access to the destination may read it.",
                            3 * receipt.size))
                    }
                }
                if (message.isNotEmpty()) Text(message)
                if (busy) Text(tr("web_dav_place_copy.an_upload_already_submitted_may_finish_after",
                    "An upload already submitted may finish after closing."))
            }
        },
        confirmButton = {
            if (!finished) OutlinedButton({ submit() }, button, enabled = !busy && allowed) {
                Text(if (checked == null) tr("common.check_destination", "Check destination") else tr("web_dav_place_copy.copy_once", "Copy once"))
            }
        },
        dismissButton = { TextButton({ open = false }, button) { Text(tr("common.close", "Close")) } })
}

internal fun LocalWebDavDelivery.Outcome.copyMessage(): String = when (val result = this) {
    is LocalWebDavDelivery.Outcome.Verified -> tr("web_dav_place_copy.verified_new_copy", "Verified new copy · {resultName}", result.name)
    is LocalWebDavDelivery.Outcome.Refused -> result.message
    is LocalWebDavDelivery.Outcome.Held -> tr("web_dav_place_copy.check_by_reopening_delivery_for_the_destination",
        "Check {resultName} by reopening delivery for the destination. Do not resend.",
        result.name)
    else -> tr("web_dav_place_copy.check_destination_history_before_continuing", "Check destination history before continuing.")
}

@Composable
internal fun DavToSftpFolder(sources: List<LocalWebDavDelivery.Source>, from: WebDavDelivery.ReviewedPlace,
                             receipts: List<LocalWebDavReceiptJournal.Pending>, enabled: Boolean, current: () -> Boolean) {
    val revision = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    var grant by remember(sources, from, receipts, revision, visibility, enabled) {
        mutableStateOf<List<LocalSftpDelivery.FromDav>?>(null)
    }
    OutlinedButton({
        if (enabled && current() && grant == null) grant = sources.zip(receipts).map { (source, receipt) ->
            LocalSftpDelivery.FromDav(source, from, receipt) {
                current() && visibility == TransferPrivacyRuntime.visibilityRevision
            }
        }
    }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("web_dav_place_copy.copy_saved_webdav_files_to_sftp", "Copy {sourcesCount} saved WebDAV files to SFTP…", sources.size))
    }
    grant?.let { rows ->
        if (enabled && current()) SftpDialog(sources.first().transfer, { sources.first().engine }, revision,
            dav = rows) { grant = null }
    }
}
