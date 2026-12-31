package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavPlace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalWebDavDeliveryEntry(
    transfer: LocalTransferStatus,
    engine: () -> LocalTorrentEngine?,
    enabled: Boolean,
    createDelivery: () -> WebDavDelivery = { WebDavDelivery() }
) {
    val revision = TransferPrivacyPolicyStore.revision
    LocalSftpEntry(transfer, engine, enabled, revision)
    var open by remember(transfer.infoHash, transfer.nativeReviewToken, revision) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("local_web_dav_delivery_panel.deliver_to_webdav", "Deliver to WebDAV…"))
    }
    if (open) {
        val delivery = remember { createDelivery() }
        LocalWebDavDeliveryDialog(transfer, engine, revision, delivery, enabled) { open = false }
    }
}

@Composable
private fun LocalWebDavDeliveryDialog(transfer: LocalTransferStatus, engine: () -> LocalTorrentEngine?,
                                     privacyRevision: Int, delivery: WebDavDelivery, enabled: Boolean, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember(address, username) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<Pair<LocalWebDavDelivery.Source, WebDavDelivery.ReviewedPlace>?>(null) }
    var choices by remember {
        mutableStateOf<Pair<List<LocalWebDavDelivery.Source>, WebDavDelivery.ReviewedPlace>?>(null)
    }
    var lastMember by remember { mutableStateOf<LocalWebDavDelivery.Source?>(null) }
    var sessionResults by remember { mutableStateOf(emptyMap<String, LocalWebDavDelivery.Outcome>()) }
    var status by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<LocalWebDavDelivery.Outcome?>(null) }

    fun startCurrent(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        TransferPrivacyPolicyStore.revision == privacyRevision

    var history by remember { mutableStateOf<List<LocalWebDavReceiptJournal.Pending>?>(null) }
    var page by remember { mutableStateOf(0) }

    var includeName by remember(review) { mutableStateOf(review?.first?.canIncludeName == true) }

    var progress by remember { mutableStateOf<LocalWebDavDelivery.Progress?>(null) }
    fun run(expected: LocalWebDavDelivery.Source, copy: Boolean, earlier: List<LocalWebDavReceiptJournal.Pending>? = null, compareLocal: Boolean = false,
            document: android.net.Uri? = null, pending: LocalWebDavReceiptJournal.Pending? = null) {
        val (source, destination) = review ?: return
        if (source !== expected || (copy && outcome != null && outcome !is LocalWebDavDelivery.Outcome.Refused)) return
        if (busy || !startCurrent()) return
        if (earlier != null && history?.drop(page * 5)?.take(5)?.containsAll(earlier) != true) return
        val sendName = includeName
        val foreground = TransferPrivacyRuntime.lifecycleRevision
        val revision = LocalMutationFence.revision.snapshot()
        busy = true
        status = if (copy) tr("local_web_dav_delivery_panel.delivering_a_new_copy", "Delivering a new copy…") else tr("local_web_dav_delivery_panel.checking_the_saved_delivery",
            "Checking the saved delivery…")
        scope.launch {
            try {
                val checked = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && startCurrent() && engine() === source.engine &&
                        ((earlier == null && pending == null) || foreground == TransferPrivacyRuntime.lifecycleRevision) &&
                        LocalMutationFence.revision.isCurrent(revision)
                    if (!active()) LocalWebDavDelivery.Outcome.Refused(tr("local_web_dav_delivery_panel.the_reviewed_transfer_is_no_longer_available",
                        "The reviewed transfer is no longer available."))
                    else if (earlier != null) {
                        val digest = document?.let { LocalChecksumManifestDocument.deliveryDigest(context, it, source.size, ::active) }
                        if (document != null && digest == null) LocalWebDavDelivery.Outcome.Refused(
                            tr("local_web_dav_delivery_panel.could_not_read_a_document_of_the",
                                "Could not read a document of the expected size. No WebDAV copy was requested."))
                        else LocalWebDavDelivery.recheck(context, source, delivery, destination, earlier, compareLocal, ::active, digest)
                    }
                    else if (copy) LocalWebDavDelivery.send(context, source, delivery, destination, sendName, ::active) { progress = it }
                    else if (pending != null) LocalWebDavDelivery.checkPrior(context, source, delivery, destination, pending, ::active)
                    else LocalWebDavDelivery.Outcome.Refused(tr("local_web_dav_delivery_panel.review_the_saved_receipt_again",
                        "Review the saved receipt again."))
                }
                if ((earlier != null || pending != null) && (!startCurrent() || !LocalMutationFence.revision.isCurrent(revision) ||
                    foreground != TransferPrivacyRuntime.lifecycleRevision ||
                    engine() !== source.engine)) {
                    status = tr("local_web_dav_delivery_panel.delivery_review_changed_reopen_to_check_again",
                        "Delivery review changed. Reopen to check again.")
                    return@launch
                }
                if (earlier == null) {
                    outcome = checked
                    if (checked is LocalWebDavDelivery.Outcome.Verified || checked is LocalWebDavDelivery.Outcome.Held)
                        sessionResults = sessionResults + (source.scope to checked)
                }
                if (checked is LocalWebDavDelivery.Outcome.Verified && earlier == null) history = null
                status = when (val result = checked) {
                    is LocalWebDavDelivery.Outcome.Verified -> tr("local_web_dav_delivery_panel.verified_at_the_destination",
                        "Verified at the destination · {resultName}",
                        result.name)
                    is LocalWebDavDelivery.Outcome.Comparison -> tr("local_web_dav_delivery_panel.last_check_no_files_changed_by_chunks",
                        "Last check · No files changed by Chunks\n{report}",
                        result.report)
                    is LocalWebDavDelivery.Outcome.Held -> tr("local_web_dav_delivery_panel.delivery_needs_readback",
                        "Delivery needs readback · {resultName}",
                        result.name)
                    is LocalWebDavDelivery.Outcome.Refused -> result.message
                }
            } finally { progress = null; busy = false }
        }
    }

    KeepScreenOnWhile(busy)

    val grantForeground = TransferPrivacyRuntime.lifecycleRevision
    val grantVisibility = TransferPrivacyRuntime.visibilityRevision
    var requested by remember(review, history, page, grantForeground, grantVisibility) { mutableStateOf<LocalWebDavReceiptJournal.Pending?>(null) }
    val shownRequest = requested
    if (shownRequest != null) {
        ReviewableAlertDialog(onDismissRequest = { requested = null }, title = { Text(tr("local_web_dav_delivery_panel.retrieve_from_webdav",
            "Retrieve from WebDAV?")) },
            text = { Text(tr("local_web_dav_delivery_panel.read_up_to_bytes_from_verify_sha",
                "Read up to {shownRequestCount} bytes from {shownRequestName}. Verify SHA-256 {digest} before creating a new " +
                "WebDAV-….bin file in Downloads/Chunks Exports. Other apps may see it. {shownRequestCount2, select, yes {A file this " +
                "large is read into private cache first and needs twice its size free. An interrupted read continues next time. } " +
                "other {Interrupted reads can resume from a private cache after checking the Local source. }}Previous publications " +
                "are checked only. No seeding files change.",
                shownRequest.size, shownRequest.name, shownRequest.digest, shownRequest.size > MAX_DAV_UPLOAD_BYTES)) },
            confirmButton = {
                OutlinedButton(onClick = retrieve@{
                    val selected = review ?: return@retrieve
                    val reviewedHistory = history ?: return@retrieve
                    val displayedPage = page
                    val foreground = grantForeground
                    val visibility = grantVisibility
                    val fence = LocalMutationFence.revision.snapshot()
                    fun valid() = startCurrent() && foreground == TransferPrivacyRuntime.lifecycleRevision &&
                        visibility == TransferPrivacyRuntime.visibilityRevision && LocalMutationFence.revision.isCurrent(fence) &&
                        engine() === selected.first.engine && review === selected && history === reviewedHistory &&
                        page == displayedPage && shownRequest in reviewedHistory.drop(displayedPage * 5).take(5)
                    if (busy || requested !== shownRequest || !valid()) return@retrieve
                    requested = null
                    busy = true
                    status = tr("local_web_dav_delivery_panel.verifying_the_saved_copy", "Verifying the saved copy…")
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val job = currentCoroutineContext()
                                WebDavRetrieval.copy(context, selected.first, selected.second, shownRequest) {
                                    job.isActive && valid()
                                }
                            }
                            status = when {
                                !valid() -> tr("local_web_dav_delivery_panel.review_changed_check_downloads_for_an_unconfirmed",
                                    "Review changed. Check Downloads for an unconfirmed copy.")
                                result == null -> tr("local_web_dav_delivery_panel.could_not_verify_this_copy_check_downloads",
                                    "Could not verify this copy. Check Downloads, free space and the delivery receipt.")
                                result.recovered -> tr("local_web_dav_delivery_panel.verified_existing_downloads_copy",
                                    "Verified existing Downloads copy · {resultName}",
                                    result.name)
                                else -> tr("local_web_dav_delivery_panel.created_verified_downloads_copy",
                                    "Created verified Downloads copy · {resultName}",
                                    result.name)
                            }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            status = tr("local_web_dav_delivery_panel.retrieval_unconfirmed_check_downloads_before_continuing",
                                "Retrieval unconfirmed. Check Downloads before continuing.")
                        } finally { busy = false }
                    }
                }) { Text(tr("local_web_dav_delivery_panel.verify_and_retrieve_once", "Verify and retrieve once")) }
            }, dismissButton = { OutlinedButton({ requested = null }) { Text(tr("common.cancel", "Cancel")) } })
    }

    ReviewableAlertDialog(onDismissRequest = close, title = { Text(tr("local_web_dav_delivery_panel.deliver_a_completed_file",
        "Deliver a completed file")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val available = choices
            if (review == null && available != null) {
                DeliveryFolderPanel(available.first, available.second, lastMember, sessionResults, { receipts ->
                    sessionResults = sessionResults + receipts.associate {
                        it.source to LocalWebDavDelivery.Outcome.Verified(it.name)
                    }
                }, {
                    startCurrent() && choices === available && engine() === available.first.first().engine && review == null
                }, selectionEnabled = enabled, delivered = { id, result ->
                    sessionResults = sessionResults + (id to result)
                }) { member ->
                    if (review == null && choices === available && startCurrent() && member in available.first) {
                        lastMember = member
                        outcome = sessionResults[member.scope]
                        review = member to available.second
                    }
                }
            } else if (review == null) {
                Text(tr("local_web_dav_delivery_panel.choose_a_webdav_folder_you_control_reviewing",
                    "Choose a WebDAV folder you control. Reviewing the destination sends your sign-in to that HTTPS folder. Deliver " +
                    "one completed file. Media review of a delivered file stops at 8 MiB. Every wanted file must be finished, up to " +
                    "{maxROSTER} files. In a v1 torrent, a file that shares a piece with a skipped file can't be checked here. To " +
                    "send a whole download, use Deliver when finished.",
                    LocalWebDavDelivery.MAX_ROSTER))
                OutlinedTextField(address, { password = ""; address = it.take(2048); status = null }, enabled = !busy, singleLine = true,
                    label = { Text(tr("local_web_dav_delivery_panel.https_collection_address_ending_in",
                        "HTTPS collection address ending in /")) }, modifier = Modifier.fillMaxWidth())
                HomeServiceAccess(address, HomeServices.Use.WEBDAV, enabled = !busy)
                OutlinedTextField(username, { password = ""; username = it.take(128); status = null }, enabled = !busy, singleLine = true,
                    label = { Text(tr("local_web_dav_delivery_panel.webdav_username", "WebDAV username")) }, modifier = Modifier.fillMaxWidth())
                SecurePasswordInput(password, { password = it.take(512); status = null }, enabled = !busy,
                    label = tr("common.webdav_password", "WebDAV password"),
                    modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = {
                    if (busy || !startCurrent()) return@OutlinedButton
                    val place = WebDavPlace.review(address, username, password)
                    if (place == null) {
                        status = tr("local_web_dav_delivery_panel.check_the_collection_address_and_sign_in",
                            "Check the collection address and sign-in.")
                        return@OutlinedButton
                    }
                    password = ""
                    busy = true
                    status = tr("local_web_dav_delivery_panel.checking_the_source_and_webdav_collection",
                        "Checking the source and WebDAV collection…")
                    scope.launch {
                        try {
                            val checked = withContext(Dispatchers.IO) {
                                val job = currentCoroutineContext()
                                val running = engine() ?: return@withContext null
                                val sources = LocalWebDavDelivery.reviewSources(running, transfer, MAX_DAV_STREAM_BYTES)
                                if (sources.isEmpty()) return@withContext null
                                sources to delivery.inspect(place) { job.isActive && startCurrent() && engine() === running }
                            }
                            if (checked != null && startCurrent() && engine() === checked.first.first().engine) {
                                val only = checked.first.singleOrNull()
                                if (only != null && only.memberPath == only.name) review = only to checked.second
                                else choices = checked
                                status = null
                            } else status = tr("local_web_dav_delivery_panel.a_supported_completed_source_is_unavailable",
                                "A supported completed source is unavailable.")
                        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                        catch (_: Exception) { status = tr("local_web_dav_delivery_panel.the_exact_webdav_collection_could_not_be",
                            "The exact WebDAV collection could not be confirmed.") }
                        finally { busy = false }
                    }
                }, enabled = !busy && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.review_destination", "Review destination")) }
            } else review?.let { (source, destination) ->
                if (available != null) OutlinedButton(onClick = {
                    if (!busy && startCurrent() && review?.first === source) {
                        history = null
                        page = 0
                        status = null
                        outcome = null
                        review = null
                    }
                }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_web_dav_delivery_panel.back_to_folder",
                    "Back to folder")) }
                Text(tr("common.bytes_2", "{memberPath} · {sourceCount} bytes", source.memberPath, source.size))
                DeliverySelection(listOf(source), enabled && !busy) {
                    startCurrent() && !busy && engine() === source.engine && review?.first === source
                }
                source.transfer.verifiedV2Identity?.let { id ->
                    Text(tr("local_web_dav_delivery_panel.v2", "V2 · {v2}", id.v2))
                    id.v1?.let { Text(tr("common.v1_3", "V1 · {value}", it)) }
                }
                Text(destination.place.collection.toASCIIString(), style = MaterialTheme.typography.bodySmall)
                Text(tr("local_web_dav_delivery_panel.account", "Account: {principal}", destination.place.principal))
                if (outcome !is LocalWebDavDelivery.Outcome.Verified) {
                    DeliveryActions(source, destination.place.scope, outcome, busy, includeName, { includeName = !includeName }) { receipt ->
                        run(source, copy = receipt == null, pending = receipt)
                    }
                }
                OutlinedButton(onClick = {
                    if (!startCurrent() || busy || review?.first !== source) return@OutlinedButton
                    if (history != null) {
                        history = null
                        return@OutlinedButton
                    }
                    busy = true
                    page = 0
                    scope.launch {
                        try {
                            val records = withContext(Dispatchers.IO) {
                                LocalWebDavReceiptJournal(context).verified(source.scope, destination.place.scope)
                            }
                            if (startCurrent() && engine() === source.engine) history = records
                        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                        catch (_: Exception) { status = tr("local_web_dav_delivery_panel.could_not_read_the_delivery_history",
                            "Could not read the delivery history.") }
                        finally { busy = false }
                    }
                }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (history == null) tr("local_web_dav_delivery_panel.show_previously_verified_copies",
                        "Show previously verified copies") else tr("local_web_dav_delivery_panel.hide_previous_copies",
                        "Hide previous copies"))
                }
                history?.let { records ->
                    Text(tr("local_web_dav_delivery_panel.previously_verified_here_check_a_file_again",
                        "Previously verified here: {recordsCount}. Check a file again to confirm its current contents.",
                        records.size))
                    val displayed = records.drop(page * 5).take(5)
                    DeliveryChecksums(displayed, !busy) {
                        startCurrent() && history === records && engine() === source.engine &&
                            records.drop(page * 5).take(5) == displayed
                    }
                    val holdable = source.size <= MAX_DAV_UPLOAD_BYTES
                    if (!holdable) Text(tr("local_web_dav_delivery_panel.media_review_here_stops_at_8_mib",
                        "Media review here stops at 8 MiB. Larger files can be retrieved, rechecked, compared and copied."))
                    if (displayed.isNotEmpty()) {
                        if (holdable) DeliveryDocumentPicker(displayed, !busy, ::startCurrent) { uri ->
                            run(source, false, displayed, compareLocal = true, document = uri)
                        }
                        Text(tr("local_web_dav_delivery_panel.check_the_local_file_against_the_torrent",
                            "Check the Local file against the torrent first, then compare that reading and each shown WebDAV copy " +
                            "with its receipt. Expected payload · {sumOf} bytes. No uploads or replacements.",
                            displayed.sumOf { it.size }))
                        OutlinedButton(onClick = { run(source, false, displayed, compareLocal = true) }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_web_dav_delivery_panel.compare_local_with_webdav_history_on_this",
                                "Compare Local with WebDAV history on this page")) }
                    }
                    if (displayed.size > 1) {
                        Text(tr("local_web_dav_delivery_panel.check_each_shown_copy_once_against_its",
                            "Check each shown copy once against its receipt. Expected payload · {sumOf} bytes. No uploads or " +
                            "replacements.",
                            displayed.sumOf { it.size }))
                        OutlinedButton(onClick = { run(source, false, displayed) }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_web_dav_delivery_panel.recheck_all_shown_copies",
                                "Recheck all {displayedCount} shown copies",
                                displayed.size)) }
                    }
                    displayed.forEach { record ->
                        Text(record.name)
                        OutlinedButton(onClick = {
                            if (!busy && startCurrent() && review?.first === source && history === records &&
                                records.drop(page * 5).take(5) == displayed) requested = record
                        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(tr("local_web_dav_delivery_panel.retrieve_to_downloads",
                                "Retrieve {recordName} to Downloads…",
                                record.name))
                        }
                        ReviewReadCache(record, enabled && !busy, {
                            !busy && startCurrent() && review?.first === source && review?.second === destination &&
                                history === records && records.drop(page * 5).take(5) == displayed && engine() === source.engine
                        }) { RetrievalCheckpoint.dav(context, source, destination, record) }
                        if (holdable) {
                            DeliveryMediaReview(source, record, "${destination.place.collection} · ${destination.place.principal}",
                                WebTraffic.DELIVERY, enabled && !busy, current = {
                                    !busy && startCurrent() && review?.first === source && review?.second === destination &&
                                        history === records && records.drop(page * 5).take(5) == displayed && engine() === source.engine
                                }) { _, active ->
                                val receipts = LocalWebDavReceiptJournal(context)
                                fun saved() = active() && LocalWebDavDelivery.matches(source) &&
                                    receipts.hasVerifiedReceipt(source.scope, destination.place.scope, record) && active()
                                if (!saved()) null else destination.owner.retrieve(destination, record.name, record.size,
                                    record.digest, record.etag, active)?.takeIf { saved() }
                            }
                        }
                        WebDavPlaceCopy(source, destination, record, enabled && !busy) {
                            !busy && startCurrent() && review?.first === source && review?.second === destination &&
                                history === records && records.drop(page * 5).take(5) == displayed &&
                                engine() === source.engine
                        }
                        Text(tr("local_web_dav_delivery_panel.sha_256", "SHA-256 {digest}", record.digest), style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { run(source, false, listOf(record)) }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_web_dav_delivery_panel.recheck",
                                "Recheck {recordName}",
                                record.name)) }
                    }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        if (page > 0) OutlinedButton(onClick = { page = (page - 1).coerceAtLeast(0) }, enabled = !busy,
                            modifier = place) { Text(tr("common.previous_copies", "Previous copies")) }
                        if ((page + 1) * 5 < records.size) OutlinedButton(onClick = { page = (page + 1).coerceAtMost(records.lastIndex / 5) }, enabled = !busy,
                            modifier = place) { Text(tr("common.more_copies", "More copies")) }
                    }
                }
            }
            val total = review?.first?.size
            if (busy && total != null) {
                when (val step = progress) {
                    is LocalWebDavDelivery.Progress.Submitted -> Text(tr("local_web_dav_delivery_panel.submitted_for_upload_of_bytes_awaiting_confirmation",
                        "Submitted for upload · {stepBytes} of {total} bytes. Awaiting confirmation.",
                        step.bytes, total))
                    is LocalWebDavDelivery.Progress.ReadBack -> Text(tr("local_web_dav_delivery_panel.read_back_for_verification_of_bytes_checking",
                        "Read back for verification · {stepBytes} of {total} bytes. Checking SHA-256.",
                        step.bytes, total))
                    null -> Unit
                }
            }
            status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }, confirmButton = { OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.close", "Close")) } })
}

@Composable
private fun DeliveryActions(source: LocalWebDavDelivery.Source, place: String, outcome: LocalWebDavDelivery.Outcome?,
                            busy: Boolean, includeName: Boolean, toggleName: () -> Unit,
                            submit: (LocalWebDavReceiptJournal.Pending?) -> Unit) {
    val context = LocalContext.current.applicationContext
    var loaded by remember(source, place, outcome) { mutableStateOf(false) }
    var failed by remember(source, place, outcome) { mutableStateOf(false) }
    var prior by remember(source, place, outcome) { mutableStateOf<LocalWebDavReceiptJournal.Pending?>(null) }
    androidx.compose.runtime.LaunchedEffect(source, place, outcome) {
        try {
            prior = withContext(Dispatchers.IO) { LocalWebDavReceiptJournal(context).findPending(source.scope, place) }
            loaded = true
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    val saved = prior
    when {
        failed -> Text(tr("local_web_dav_delivery_panel.could_not_read_saved_receipts_reopen_the",
            "Could not read saved receipts. Reopen the file to try again."))
        !loaded -> Text(tr("local_web_dav_delivery_panel.looking_for_a_pending_delivery", "Looking for a pending delivery…"))
        saved != null -> {
            Text(tr("local_web_dav_delivery_panel.pending_webdav_copy", "Pending WebDAV copy · {savedName}", saved.name))
            Text(tr("local_web_dav_delivery_panel.read_bytes_and_compare_with_saved_sha",
                "Read {savedCount} bytes and compare with saved SHA-256 {digest}. No upload.",
                saved.size, saved.digest))
            OutlinedButton(onClick = { submit(saved) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("local_web_dav_delivery_panel.check_a_prior_delivery", "Check a prior delivery"))
            }
        }
        outcome is LocalWebDavDelivery.Outcome.Held -> Text(tr("local_web_dav_delivery_panel.receipt_changed_reopen_the_file_to_refresh",
            "Receipt changed. Reopen the file to refresh its history."))
        else -> {
            Text(tr("local_web_dav_delivery_panel.create_a_distinct_file_with_a_unique",
                "Create a distinct file with a unique suffix. The original remains available for seeding."))
            if (source.canIncludeName) {
                androidx.compose.material3.FilterChip(selected = includeName, enabled = !busy,
                    onClick = toggleName,
                    label = { Text(tr("local_web_dav_delivery_panel.include_source_name_in_webdav_filename",
                        "Include source name in WebDAV filename")) },
                    modifier = Modifier.heightIn(min = 48.dp))
            }
            Text(tr("local_web_dav_delivery_panel.filename_pattern",
                "Filename pattern · {destinationPattern}",
                source.destinationPattern(includeName)))
            if (!includeName) Text(tr("local_web_dav_delivery_panel.only_the_filename_is_hidden_the_file",
                "Only the filename is hidden. The file contents and size are unchanged."))
            OutlinedButton(onClick = { submit(null) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("local_web_dav_delivery_panel.create_webdav_copy", "Create WebDAV copy"))
            }
        }
    }
}
