package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedCard
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.testTag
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
import io.github.gamesbyian.chunks.storage.SftpDelivery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalSftpEntry(transfer: LocalTransferStatus, engine: () -> LocalTorrentEngine?,
                            enabled: Boolean, revision: Int) {
    var open by remember(transfer.infoHash, transfer.nativeReviewToken, revision) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("local_sftp_entry.deliver_to_sftp", "Deliver to SFTP…"))
    }
    if (open && enabled) SftpDialog(transfer, engine, revision) { open = false }
}

@Composable
internal fun SftpDialog(transfer: LocalTransferStatus, engine: () -> LocalTorrentEngine?,
                       revision: Int, from: LocalSftpDelivery.Origin? = null,
                       dav: List<LocalSftpDelivery.FromDav>? = null, dismiss: () -> Unit) {
    val revoked = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val close: () -> Unit = { revoked.set(true); dismiss() }
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val foreground = remember { TransferPrivacyRuntime.lifecycleRevision }
    val fence = remember { LocalMutationFence.revision.snapshot() }
    var address by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf<List<LocalSftpDelivery.Review>?>(null) }
    var batch by remember { mutableStateOf<List<LocalSftpDelivery.Member>?>(null) }
    var selected by remember { mutableStateOf<LocalSftpDelivery.Review?>(null) }
    var checking by remember { mutableStateOf<LocalWebDavReceiptJournal.Pending?>(null) }
    var history by remember { mutableStateOf<List<LocalWebDavReceiptJournal.Pending>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var soleWriter by remember(selected, checking) { mutableStateOf(false) }
    var finalSeen by remember(selected) { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }

    val route = remember { WebTraffic.SFTP.lease() }
    fun current() = !revoked.get() && (dav == null || dav.all { it.active() }) && (from == null || from.active()) && route.current() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        TransferPrivacyPolicyStore.revision == revision && foreground == TransferPrivacyRuntime.lifecycleRevision &&
        LocalMutationFence.revision.isCurrent(fence)

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                password = ""
                close()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { revoked.set(true); lifecycle.removeObserver(observer) }
    }
    // A large copy takes long enough for the screen to time out, which would end it.
    KeepScreenOnWhile(busy)
    ReviewableAlertDialog(onDismissRequest = close, title = { Text(tr("local_sftp_entry.sftp_delivery", "SFTP delivery")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (dav != null) {
                Text(tr("local_sftp_entry.copy_from_webdav",
                    "Copy from WebDAV · {collection} · {principal}",
                    dav.first().place.place.collection, dav.first().place.place.principal))
                Text(tr("local_sftp_entry.missing_files_are_read_through_private_cache",
                    "Missing files are read through private cache and checked against Local before upload. Existing SFTP copies are " +
                    "checked in place. Use a dedicated folder without aliases."))
            } else if (from is LocalSftpDelivery.FromSftp) {
                Text(tr("local_sftp_entry.copy_from_this_sftp_account_to_a",
                    "Copy from this SFTP account to a different folder under the same parent"))
                Text(from.review.destination.identity())
                Text(tr("local_sftp_entry.sha_256", "{receiptName} · SHA-256 {digest}", from.receipt.name, from.receipt.digest))
                Text(tr("local_sftp_entry.enter_the_same_host_account_and_fingerprint",
                    "Enter the same host, account and fingerprint. Chunks uses this password for separate sign-ins to read, write and " +
                    "verify the copy. Chunks reads the saved file through private cache and checks it against Local before writing. " +
                    "Choose a separate dedicated folder without aliases. A verified delivery there blocks a second copy."))
            } else if (from is LocalSftpDelivery.FromDav) {
                Text(tr("local_sftp_entry.copy_from_webdav",
                    "Copy from WebDAV · {collection} · {principal}",
                    from.place.place.collection, from.place.place.principal))
                Text(tr("local_sftp_entry.sha_256", "{receiptName} · SHA-256 {digest}", from.receipt.name, from.receipt.digest))
                Text(tr("local_sftp_entry.sending_reads_webdav_again_and_checks_the",
                    "Sending reads WebDAV again and checks the completed Local file. Interrupted reads may resume from private cache. " +
                    "Use the same host name, account, folder and fingerprint each time. Previous verified deliveries to that exact " +
                    "destination block another copy. Other aliases cannot be detected."))
            }
            val review = selected
            val members = choices
            val rows = batch
            val record = checking
            val earlier = history
            if (!finished && members == null) {
                Text(tr("local_sftp_entry.use_a_private_openssh_folder_0700_reserved",
                    "Use a private OpenSSH folder (0700) reserved for Chunks. No other writer may change it. Obtain the host " +
                    "fingerprint from the administrator."))
                OutlinedTextField(address, { if (!busy && choices == null) address = it }, modifier = Modifier.testTag("sftp.address"), enabled = !busy, singleLine = true,
                    label = { Text(tr("local_sftp_entry.sftp_host_22_absolute_folder", "sftp://host:22/absolute/folder")) })
                OutlinedTextField(user, { if (!busy && choices == null) user = it }, modifier = Modifier.testTag("sftp.user"), enabled = !busy, singleLine = true, label = { Text(tr("common.sftp_account",
                    "SFTP account")) })
                OutlinedTextField(pin, { if (!busy && choices == null) pin = it }, modifier = Modifier.testTag("sftp.pin"), enabled = !busy, singleLine = true, label = { Text(tr("local_sftp_entry.sha256_host_fingerprint",
                    "SHA256 host fingerprint")) })
                OutlinedButton(enabled = !busy, onClick = {
                    if (busy || choices != null || !current()) return@OutlinedButton
                    val place = runCatching { sftpDestination(address, user, pin, route) }.getOrNull()
                    if (place == null) status = tr("local_sftp_entry.check_the_address_account_and_sha256_fingerprint",
                        "Check the address, account and SHA256 fingerprint.")
                    else if (from is LocalSftpDelivery.FromSftp && !place.siblingOf(from.review.destination))
                        status = tr("local_sftp_entry.choose_another_sibling_folder_on_this_exact",
                            "Choose another sibling folder on this exact account and server.")
                    else if ((dav != null || from != null) && !place.relayDestination()) status = tr("local_sftp_entry.use_a_lowercase_host_without_a_trailing",
                        "Use a lowercase host without a trailing dot, or a full decimal IPv4 address.")
                    else {
                        busy = true
                        status = tr("local_sftp_entry.checking_completed_files_and_local_receipts",
                            "Checking completed files and local receipts…")
                        scope.launch {
                            try {
                                val reviews = withContext(Dispatchers.IO) {
                                    val owner = engine()
                                    if (owner == null || !current()) emptyList()
                                    else if (dav != null) dav.map { LocalSftpDelivery.review(context, it.source, place) }
                                    else if (from != null) listOf(LocalSftpDelivery.review(context, from.source, place))
                                    else LocalWebDavDelivery.reviewSources(owner, transfer, MAX_DAV_STREAM_BYTES).map {
                                        LocalSftpDelivery.review(context, it, place)
                                    }
                                }
                                if (dav != null) {
                                    val ready = withContext(Dispatchers.IO) { LocalSftpDelivery.folder(context, reviews) }
                                    if (current() && ready != null) {
                                        choices = reviews
                                        batch = ready
                                        status = ""
                                    } else status = tr("local_sftp_entry.review_unfinished_or_ambiguous_sftp_receipts_individuall",
                                        "Review unfinished or ambiguous SFTP receipts individually.")
                                } else if (current() && reviews.isNotEmpty()) {
                                    choices = reviews
                                    if (from != null) selected = reviews.single()
                                    status = ""
                                } else status = tr("local_sftp_entry.no_eligible_files_reopen_after_completion",
                                    "No eligible files. Reopen after completion.")
                            } catch (_: Exception) {
                                status = tr("local_sftp_entry.could_not_inspect_saved_receipts", "Could not inspect saved receipts.")
                            } finally { busy = false }
                        }
                    }
                }) { Text(if (from == null && dav == null) tr("local_sftp_entry.choose_completed_file", "Choose completed file") else tr("local_sftp_entry.review_sftp_destination",
                    "Review SFTP destination")) }
            } else if (!finished && rows != null) {
                SftpFolderApproval(rows, "$user · $address\n$pin", busy, dav, destination = { sftpDestination(it, user, pin, route) },
                    approve = { secret, download, sibling, requirements, selected ->
                    val guard = requirements.guard(context)
                    if (!busy && !finished && current() && rows === batch) {
                        busy = true
                        status = tr("common.checking_folder", "Checking folder…")
                        scope.launch {
                            try {
                                val count = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    fun active() = job.isActive && current() && batch === rows &&
                                        engine() === rows.first().review.source.engine && guard.permits() && current()
                                    var verified = 0
                                    fun report(count: Int) {
                                        if (active()) status = tr("local_sftp_entry.verified_of_files",
                                            "Verified {count} of {selectedCount} files",
                                            count, selected.size)
                                    }
                                    if (dav != null) LocalSftpDelivery.davSync(context, dav, rows, secret, true, ::report, ::active)
                                    else if (sibling != null) LocalSftpDelivery.siblingSync(context, rows, sibling, secret, true, ::report, ::active)
                                    else if (download) SftpRetrieval.copyFolder(context, rows, secret, { report(++verified) }, ::active)
                                    else LocalSftpDelivery.sync(context, rows, secret, true, ::report, selected, ::active)
                                }
                                status = tr("local_sftp_entry.of_copies_verified_in_downloads_reopen_to",
                                    "{count} of {selectedCount} copies verified{download, select, yes { in Downloads.} other { on " +
                                    "SFTP.}}{count2, select, yes { Reopen to check individual receipts before continuing.} other {}}",
                                    count, selected.size, download, count < selected.size)
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                status = tr("local_sftp_entry.folder_sync_interrupted_review_individual_receipts_befor",
                                    "Folder sync interrupted. Review individual receipts before continuing.")
                            } finally { status += guard.explanation(); finished = true; busy = false }
                        }
                    }
                }, back = { if (!busy) { batch = null; if (dav != null) choices = null } }, current = {
                    current() && !busy && !finished && batch === rows && engine() === rows.first().review.source.engine
                })
            } else if (!finished && review == null) {
                if (members != null && members.size in 2..DeliveryFileFinder.MAX_TOGETHER) OutlinedButton(enabled = !busy, onClick = {
                    if (!busy && current()) {
                        busy = true
                        scope.launch {
                            try {
                                val plan = withContext(Dispatchers.IO) { LocalSftpDelivery.folder(context, members) }
                                if (current() && choices === members && selected == null) {
                                    batch = plan
                                    status = if (plan == null) tr("local_sftp_entry.use_a_lowercase_host_check_all_files",
                                        "Use a lowercase host, check all files are eligible and resolve individual receipts first.") else ""
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) { status = tr("local_sftp_entry.could_not_inspect_folder_receipts",
                                "Could not inspect folder receipts.") }
                            finally { busy = false }
                        }
                    }
                }) { Text(tr("local_sftp_entry.review_folder_sync", "Review folder sync…")) }
                Text(tr("local_sftp_entry.choose_one_completed_file_the_local_copy",
                    "Choose one completed file. The local copy stays in place."))
                var find by remember(members) { mutableStateOf("") }
                val found = remember(members, find) {
                    val kept = DeliveryFileFinder.matching(members.orEmpty().map { it.source }, find).toSet()
                    members.orEmpty().filter { it.source in kept }
                }
                DeliveryFileFinder.Field(members.orEmpty().size, find, !busy) { find = it }
                val listed = found.take(FILES_LISTED)
                DeliverySelection(listed.map { it.source }, !busy) {
                    current() && !busy && selected == null && choices === members && engine() === members?.firstOrNull()?.source?.engine
                }
                if (found.size > listed.size) Text(tr("local_sftp_entry.of_files_shown_type_part_of_a",
                    "{listedCount} of {foundCount} files shown. Type part of a name to find another.",
                    listed.size, found.size))
                listed.forEach { item ->
                    OutlinedButton(enabled = !busy, onClick = { if (!busy && batch == null) selected = item }) { Text(item.source.memberPath) }
                }
            } else if (!finished && earlier != null) {
                SftpHistory(earlier, choose = { checking = it; history = null }, back = { history = null })
            } else if (!finished && review?.blocked == true && record == null) {
                Text("${review.source.memberPath} · ${review.name}")
                Text(tr("local_sftp_entry.chunks_cannot_confirm_it_created_the_partial",
                    "Chunks cannot confirm it created the partial file for this selection. No password is needed. Check the " +
                    "destination separately or choose another folder. Chunks will leave these files untouched."))
            } else if (!finished && review != null) {
                Text(tr("local_sftp_entry.bytes",
                    "{memberPath} · {sourceCount} bytes\n{user} · {address}\n{pin}\n{recordName}",
                    review.source.memberPath, review.source.size, user, address, pin, record?.name ?: review.name))
                DeliverySelection(listOf(review.source), !busy) {
                    current() && !busy && selected === review && checking === record && engine() === review.source.engine
                }
                if (record != null) Text(tr("local_sftp_entry.check_the_saved_file_or_copy_it",
                    "Check the saved file or copy it to another destination. Interrupted reads may resume from private cache. Chunks " +
                    "verifies the result against the original receipt. Only a separately confirmed SFTP copy writes to another SFTP " +
                    "folder."))
                else Text(tr("local_sftp_entry.send_only_to_a_folder_reserved_for",
                    "Send only to a folder reserved for Chunks. The local file stays in place. Existing files are never replaced."))
                if (record == null && review.prior != null) {
                    val count = review.attempts.orEmpty().size
                    Text(tr("local_sftp_entry.earlier_resume_attempts_of_earlier_partial_files",
                        "Earlier resume attempts · {count} of {maxATTEMPTS}. Earlier partial files stay in the folder.",
                        count, SftpDelivery.MAX_ATTEMPTS))
                    if (count == SftpDelivery.MAX_ATTEMPTS)
                        Text(tr("local_sftp_entry.only_the_final_file_can_be_checked",
                            "Only the final file can be checked. No more partial files will be created."))
                    else Text(tr("local_sftp_entry.check_the_final_copy_or_verify_the",
                        "Check the final copy or verify the longest saved prefix and reuse it in a new file. Requires OpenSSH " +
                        "copy-data and room for a full copy."))
                }
                SecurePasswordInput(password, { password = it }, modifier = Modifier.testTag("sftp.password"), enabled = !busy,
                    label = tr("local_sftp_entry.sftp_password_for_this_delivery", "SFTP password for this delivery"))
                if (record == null && review.prior != null) {
                    OutlinedButton(enabled = !busy && password.length in 1..512, onClick = {
                        if (!busy && !finished) {
                            busy = true
                            val credential = password
                            password = ""
                            status = tr("local_sftp_entry.comparing_saved_bytes", "Comparing saved bytes…")
                            scope.launch {
                                try {
                                    val progress = withContext(Dispatchers.IO) {
                                        val job = currentCoroutineContext()
                                        LocalSftpDelivery.progress(context, review, credential) {
                                            job.isActive && current() && engine() === review.source.engine
                                        }
                                    }
                                    if (current()) status = when {
                                        progress == null -> tr("local_sftp_entry.review_changed_reopen_to_check_the_pending",
                                            "Review changed. Reopen to check the pending delivery.")
                                        progress.published -> {
                                            finalSeen = true
                                            tr("local_sftp_entry.final_file_matches_enter_the_password_again",
                                                "Final file matches. Enter the password again to confirm without uploading.")
                                        }
                                        else -> tr("local_sftp_entry.partial_file_matches_of_bytes_no_upload",
                                            "Partial file matches · {matched} of {sourceCount} bytes. No upload.",
                                            progress.matched, review.source.size)
                                    }
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    status = tr("local_sftp_entry.could_not_verify_the_pending_copy_no",
                                        "Could not verify the pending copy. No upload.")
                                } finally { busy = false }
                            }
                        }
                    }) { Text(tr("local_sftp_entry.check_progress_without_uploading", "Check progress without uploading")) }
                }
                fun submit(finalOnly: Boolean, retrieve: Boolean = false) {
                    if (!busy && !finished && (finalOnly || record != null || soleWriter)) {
                        busy = true
                        val credential = password
                        password = ""
                        status = tr("local_sftp_entry.checking_the_source_and_destination", "Checking the source and destination…")
                        scope.launch {
                            try {
                                var copy: SftpRetrieval.Copy? = null
                                val ok = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    fun active() = job.isActive && current() && engine() === review.source.engine
                                    if (retrieve && record != null) {
                                        copy = SftpRetrieval.copy(context, review, record, credential, { count ->
                                            if (job.isActive) status = tr("local_sftp_entry.checked_in_private_cache_of_bytes",
                                                "Checked in private cache · {count} of {recordCount} bytes",
                                                count, record.size)
                                        }, ::active)
                                        copy != null
                                    } else if (finalOnly) LocalSftpDelivery.confirmFinal(context, review, credential, ::active)
                                    else if (record == null) {
                                        var prefix = 0L
                                        LocalSftpDelivery.deliver(context, review, credential, soleWriter, from, { phase, count ->
                                            if (phase == SftpDelivery.Phase.PREFIX) prefix = count
                                            if (job.isActive) status = sftpProgress(phase, count, prefix, review.source.size)
                                        }, ::active)
                                    }
                                    else LocalSftpDelivery.recheck(context, review, record, credential, ::active)
                                }
                                val saved = copy
                                status = if (retrieve) {
                                    if (saved != null && current()) {
                                        if (saved.recovered) tr("local_sftp_entry.already_verified_in_downloads",
                                            "Already verified in Downloads · {savedName}",
                                            saved.name)
                                        else tr("local_sftp_entry.verified_in_downloads_resumed_at_bytes",
                                            "Verified in Downloads · {savedName} · resumed at {resumedAt} bytes",
                                            saved.name, saved.resumedAt)
                                    } else tr("local_sftp_entry.downloads_copy_unconfirmed_check_the_receipt_again",
                                        "Downloads copy unconfirmed. Check the receipt again.")
                                } else if (ok && current()) tr("local_sftp_entry.verified_destination_bytes",
                                    "Verified destination bytes · {recordName}",
                                    record?.name ?: review.name)
                                    else if (finalOnly) tr("local_sftp_entry.final_copy_unverified_no_upload_reopen_to",
                                        "Final copy unverified. No upload. Reopen to review the receipt.")
                                    else if (record != null) tr("local_sftp_entry.could_not_verify_the_saved_copy_no",
                                        "Could not verify the saved copy. No files changed.")
                                    else tr("local_sftp_entry.delivery_unverified_reopen_to_check_the_saved",
                                        "Delivery unverified. Reopen to check the saved copy.")
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                status = if (retrieve) tr("local_sftp_entry.downloads_copy_unconfirmed_reopen_the_receipt_to",
                                    "Downloads copy unconfirmed. Reopen the receipt to check or resume.")
                                    else if (finalOnly) tr("local_sftp_entry.final_copy_unverified_no_upload_reopen_to",
                                        "Final copy unverified. No upload. Reopen to review the receipt.")
                                    else if (record != null) tr("local_sftp_entry.could_not_verify_the_saved_copy_check",
                                        "Could not verify the saved copy. Check access and the destination file.")
                                    else tr("local_sftp_entry.delivery_unverified_check_access_and_storage_then",
                                        "Delivery unverified. Check access and storage, then reopen to review any pending copy.")
                            } finally { finished = true; busy = false }
                        }
                    }
                }
                val ready = !busy && password.length in 1..512
                if (record != null) {
                    var sibling by remember(review, record) { mutableStateOf<LocalSftpDelivery.FromSftp?>(null) }
                    OutlinedButton(enabled = !busy && review.destination.relayDestination(), onClick = {
                        if (!busy && current() && selected === review && checking === record) {
                            password = ""
                            sibling = LocalSftpDelivery.FromSftp(review, record) {
                                sibling != null && !busy && !finished && current() && selected === review &&
                                    checking === record && engine() === review.source.engine
                            }
                        }
                    }) { Text(tr("local_sftp_entry.copy_to_another_folder_on_this_sftp", "Copy to another folder on this SFTP account…")) }
                    sibling?.let { grant ->
                        SftpDialog(transfer, engine, revision, grant) { sibling = null }
                    }
                    ReviewReadCache(record, !busy && !finished, {
                        !busy && !finished && current() && selected === review && checking === record &&
                            engine() === review.source.engine
                    }) { RetrievalCheckpoint.sftp(context, review, record) }
                    if (record.size > MAX_DAV_UPLOAD_BYTES) Text(tr("local_sftp_entry.media_review_here_stops_at_8_mib",
                        "Media review here stops at 8 MiB. Copying to Downloads or another folder first keeps the whole file in " +
                        "private cache, so it needs twice its size free."))
                    else DeliveryMediaReview(review.source, record, "$user · $address\n$pin", WebTraffic.SFTP, ready,
                        current = { !busy && !finished && current() && selected === review && checking === record &&
                            engine() === review.source.engine },
                        consume = { password.also { password = "" } }) { secret, active ->
                        SftpRetrieval.inspect(context, review, record, secret, active)
                    }
                    CopyToDav(review.source, "$user · $address\n$pin", record,
                        tr("local_sftp_entry.copy_or_resume_sftp_file_to_webdav", "Copy or resume SFTP file to WebDAV…"), !busy, {
                            current() && selected === review && checking === record && engine() === review.source.engine
                        }, canOpen = ready, takePassword = { password.also { password = "" } }) { app, target, credential, active ->
                        SftpRetrieval.relay(app, review, record, credential, target, current = active).copyMessage()
                    }
                }
                if (record != null) OutlinedButton(enabled = ready, onClick = { submit(false, retrieve = true) }) {
                    Text(tr("local_sftp_entry.copy_or_resume_sftp_file_to_downloads", "Copy or resume SFTP file to Downloads"))
                }
                val pending = record == null && review.prior != null
                if (pending) {
                    OutlinedButton(enabled = ready, onClick = { submit(true) }) { Text(tr("local_sftp_entry.confirm_final_copy_only",
                        "Confirm final copy only")) }
                }
                if (!pending || (!finalSeen && review.attempts.orEmpty().size < SftpDelivery.MAX_ATTEMPTS)) {
                    if (record == null) {
                        OutlinedCard(Modifier.testTag("sftp.soleWriter").toggleable(
                            value = soleWriter, enabled = !busy, role = Role.Checkbox,
                            onValueChange = { soleWriter = it }
                        ).heightIn(min = 48.dp)) {
                            Text(tr("local_sftp_entry.confirmed_this_account_is_dedicated_to_this",
                                "{soleWriter, select, yes {Confirmed} other {Tap to confirm}} · This account is dedicated to this " +
                                "installation. No other person, app or process can change this folder or its parents.",
                                soleWriter),
                                Modifier.padding(12.dp))
                        }
                    }
                    OutlinedButton(enabled = ready && (record != null || soleWriter), onClick = { submit(false) }) {
                        Text(if (record != null) tr("local_sftp_entry.check_saved_copy_only", "Check saved copy only") else if (pending) tr("local_sftp_entry.check_and_resume",
                            "Check and resume") else tr("local_sftp_entry.send_new_copy",
                            "Send new copy"))
                    }
                }
            }
            if (from == null && !finished && review != null && earlier == null && record == null) {
                OutlinedButton(enabled = !busy, onClick = {
                    password = ""
                    status = ""
                    busy = true
                    scope.launch {
                        try {
                            val rows = withContext(Dispatchers.IO) { LocalSftpDelivery.history(context, review) }
                            if (current()) history = rows
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            status = tr("local_sftp_entry.could_not_read_the_saved_receipts", "Could not read the saved receipts.")
                        } finally { busy = false }
                    }
                }) { Text(tr("local_sftp_entry.review_previous_sftp_copies", "Review previous SFTP copies")) }
            }
            Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }, confirmButton = { OutlinedButton(onClick = close) { Text(if (busy) tr("local_sftp_entry.stop_and_close", "Stop and close") else tr("common.close", "Close")) } })
}

@Composable
private fun SftpHistory(rows: List<LocalWebDavReceiptJournal.Pending>,
                        choose: (LocalWebDavReceiptJournal.Pending) -> Unit, back: () -> Unit) {
    var start by remember(rows) { mutableStateOf(0) }
    if (rows.isEmpty()) Text(tr("local_sftp_entry.no_verified_copies_for_this_file_and",
        "No verified copies for this file and destination."))
    else Text(tr("local_sftp_entry.choose_a_saved_copy_to_recheck_no", "Choose a saved copy to recheck. No connection until you confirm."))
    val end = minOf(rows.size, start + 5)
    if (start > 0) OutlinedButton(onClick = { start -= 5 }) { Text(tr("common.previous_copies", "Previous copies")) }
    for (row in rows.subList(start, end)) {
        OutlinedButton(onClick = { choose(row) }) { Text(row.name) }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (end < rows.size) OutlinedButton(onClick = { start = end }, modifier = place) { Text(tr("common.more_copies", "More copies")) }
        OutlinedButton(onClick = back, modifier = place) { Text(tr("local_sftp_entry.back_to_delivery", "Back to delivery")) }
    }
}

internal fun sftpDestination(address: String, user: String, pin: String, lease: WebTraffic.Lease) =
    SftpDelivery(address, user, pin) { host, port, current ->
        val proxy = lease.route() ?: return@SftpDelivery null
        val ip = proxy.resolve(host).single()
        SftpDelivery.Tunnel(ip, PinnedTorrentSocketFactory(setOf(ip), port, proxy) {
            if (!lease.current() || !current.asBoolean) throw java.io.IOException(tr("common.route_changed", "Route changed"))
        })
    }

@Composable
private fun SftpFolderApproval(rows: List<LocalSftpDelivery.Member>, target: String, busy: Boolean,
                               dav: List<LocalSftpDelivery.FromDav>?, destination: (String) -> SftpDelivery,
                               approve: (String, Boolean, List<LocalSftpDelivery.Member>?, FolderRequirements, Set<String>) -> Unit, back: () -> Unit, current: () -> Boolean) {
    var secret by remember(rows) { mutableStateOf("") }
    var dedicated by remember(rows) { mutableStateOf(false) }
    var sibling by remember(rows) { mutableStateOf(false) }
    val all = rows.map { it.review.source.scope }.toSet()
    var selection by remember(rows) { mutableStateOf(all) }
    val shown = selection
    val chosen = rows.filter { it.review.source.scope in shown }
    Text(target)
    var requirements by remember(rows) { mutableStateOf(FolderRequirements()) }
    FolderConditions(requirements, busy) { requirements = it }
    if (sibling) {
        SiblingApproval(rows, busy, destination, current, { sibling = false }) { password, targets ->
            approve(password, false, targets, requirements, all)
        }
        return
    }
    Text(tr("local_sftp_entry.copy_missing_files_and_recheck_saved_files",
        "Copy missing files and recheck saved files · {chosenCount} of {rowsCount} members · {sumOf} bytes",
        chosen.size, rows.size, chosen.sumOf { it.review.source.size }))
    if (chosen.isNotEmpty()) FolderNetworkReview(FolderTransferCost.from(chosen.map { it.review.source.size to (it.verified != null) }, dav != null))
    Text(tr("local_sftp_entry.each_file_uses_this_password_for_separate",
        "Each file uses this password for separate connections to the same account. New uploads require another sign-in for " +
        "verification. Local files stay in place. An interrupted copy stops the batch. Reopen and resolve that file separately before " +
        "continuing."))
    rows.forEachIndexed { index, it ->
        if (dav != null) Text(tr("local_sftp_entry.webdav_sha_256",
            "WebDAV · {receiptName} · SHA-256 {digest}",
            dav[index].receipt.name, dav[index].receipt.digest))
        val id = it.review.source.scope
        if (dav == null) OutlinedCard(Modifier.toggleable(id in shown, enabled = !busy, role = Role.Checkbox) { include ->
            if (!busy && selection == shown) {
                selection = if (include) shown + id else shown - id
                dedicated = false
                secret = ""
            }
        }) {
            Text(tr("local_sftp_entry.included",
                "{id, select, yes {Included} other {Excluded}} · {memberPath}",
                id in shown, it.review.source.memberPath), Modifier.padding(12.dp))
        }
        Text(tr("local_sftp_entry.bytes_2",
            "{memberPath} · {sourceCount} bytes\n{detail}{name}",
            it.review.source.memberPath, it.review.source.size, (if (id !in shown) tr("local_sftp_entry.skip", "Skip ") else if (it.verified == null) tr("local_sftp_entry.create", "Create ") else tr("local_sftp_entry.recheck", "Recheck ")), it.name))
    }
    SecurePasswordInput(secret, { secret = it }, enabled = !busy, label = tr("local_sftp_entry.sftp_password_for_this_batch",
        "SFTP password for this batch"))
    OutlinedCard(Modifier.toggleable(dedicated, enabled = !busy, role = Role.Checkbox) { dedicated = it }) {
        Text(tr("local_sftp_entry.confirmed_this_account_is_dedicated_to_this_2",
            "{dedicated, select, yes {Confirmed} other {Tap to confirm}} · This account is dedicated to this installation. No other " +
            "person, app or process can change this folder or its parents.",
            dedicated),
            Modifier.padding(12.dp))
    }
    OutlinedButton(enabled = !busy && dedicated && shown.isNotEmpty() && secret.length in 1..512, onClick = {
        if (dedicated && selection == shown && shown.isNotEmpty() && secret.length in 1..512)
            approve(secret.also { secret = "" }, false, null, requirements, shown)
    }) { Text(tr("local_sftp_entry.sync_these_files_once", "Sync these files once")) }
    if (dav == null && shown == all && rows.all { it.verified != null }) {
        Text(tr("local_sftp_entry.or_copy_all_listed_files_from_sftp",
            "Or copy all listed files from SFTP to shared Downloads as separate SFTP.bin files with unique names. Other apps may see " +
            "them. Already published copies are verified in place. Interrupted reads can resume while the private cache remains."))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = !busy && dedicated && secret.length in 1..512, onClick = {
                if (dedicated && secret.length in 1..512) approve(secret.also { secret = "" }, true, null, requirements, all)
            }, modifier = place) { Text(tr("local_sftp_entry.copy_or_resume_sftp_files_to_downloads",
                "Copy or resume {rowsCount} SFTP files to Downloads",
                rows.size)) }
            OutlinedButton(enabled = !busy, onClick = {
                secret = ""
                dedicated = false
                sibling = true
            }, modifier = place) { Text(tr("local_sftp_entry.review_another_sftp_folder_on_this_account",
                "Review another SFTP folder on this account…")) }
        }
        val files = rows.map { it.review.source to requireNotNull(it.verified) }
        Text(tr("local_sftp_entry.for_webdav_sign_in_separately_chunks_uses",
            "For WebDAV, sign in separately. Chunks uses this SFTP password for each missing file. Existing destination files are " +
            "checked against the saved SFTP receipts."))
        CopyToDav(files.first().first, target, files.first().second,
            tr("local_sftp_entry.copy_or_resume_sftp_files_to_webdav", "Copy or resume {rowsCount} SFTP files to WebDAV…", rows.size), !busy, { dedicated && current() },
            canOpen = dedicated && secret.length in 1..512,
            takePassword = { secret.also { secret = "" } }, initialRequirements = requirements, batch = files) { context, to, password, active ->
            SftpRetrieval.relayFolder(context, rows, password, to, active)
        }
    }
    OutlinedButton(enabled = !busy, onClick = back) { Text(if (dav == null) tr("local_sftp_entry.back_to_individual_files",
        "Back to individual files") else tr("local_sftp_entry.change_sftp_destination",
        "Change SFTP destination")) }
}

internal fun sftpProgress(phase: SftpDelivery.Phase, count: Long, prefix: Long, total: Long): String =
    when (phase) {
        SftpDelivery.Phase.PREFIX -> tr("local_sftp_entry.reused_and_checked_of_bytes_on_the",
            "Reused and checked {count} of {total} bytes on the server",
            count, total)
        SftpDelivery.Phase.WRITE -> tr("local_sftp_entry.server_acknowledged_new_bytes_reused_total_verification",
            "Server acknowledged {count} new bytes · {prefix} reused · {total} total. Verification pending.",
            count, prefix, total)
        SftpDelivery.Phase.STAGE_CHECK -> tr("local_sftp_entry.checking_partial_file_of_bytes",
            "Checking partial file · {count} of {total} bytes",
            count, total)
        SftpDelivery.Phase.FINAL_CHECK -> tr("local_sftp_entry.checking_published_copy_over_a_new_connection",
            "Checking published copy over a new connection · {count} of {total} bytes",
            count, total)
    }

@Composable
private fun SiblingApproval(rows: List<LocalSftpDelivery.Member>, busy: Boolean, destination: (String) -> SftpDelivery,
                            current: () -> Boolean, back: () -> Unit,
                            approve: (String, List<LocalSftpDelivery.Member>) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    var plan by remember { mutableStateOf<List<LocalSftpDelivery.Member>?>(null) }
    val targets = plan
    OutlinedButton({ if (!loading && !busy) back() }, enabled = !loading && !busy) { Text(tr("local_sftp_entry.back_to_source_folder",
        "Back to source folder")) }
    if (targets == null) {
        Text(tr("local_sftp_entry.choose_a_different_private_folder_under_the",
            "Choose a different private folder under the same parent, host, account and fingerprint."))
        OutlinedTextField(address, { if (!loading && plan == null) { address = it; problem = false } }, singleLine = true, enabled = !loading,
            label = { Text(tr("local_sftp_entry.sftp_host_22_absolute_folder", "sftp://host:22/absolute/folder")) })
        if (problem) Text(tr("local_sftp_entry.check_the_destination_address_and_resolve_any",
            "Check the destination address and resolve any pending or conflicting copies individually."))
        OutlinedButton(enabled = !loading && address.isNotBlank(), onClick = {
            if (!current() || loading || plan != null) return@OutlinedButton
            val input = address
            loading = true
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        val place = destination(input)
                        require(place.siblingOf(rows.first().review.destination))
                        LocalSftpDelivery.folder(context, rows.map { LocalSftpDelivery.review(context, it.review.source, place) })
                    }
                    if (current() && address == input) plan = result
                    problem = plan == null
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { problem = true }
                finally { loading = false }
            }
        }) { Text(tr("local_sftp_entry.review_destination_names", "Review destination names")) }
        return
    }
    Text(tr("local_sftp_entry.destination", "Destination · {identity}", targets.first().review.destination.identity()))
    FolderNetworkReview(FolderTransferCost.from(targets.map { it.review.source.size to (it.verified != null) }, true))
    Text(tr("local_sftp_entry.missing_copies_pass_through_private_cache_and",
        "Missing copies pass through private cache and are checked against Local. Existing destination files are read back. Each " +
        "read, upload and verification can use a separate sign-in. Interrupted copies require individual review."))
    for ((source, target) in rows.zip(targets)) {
        Text(tr("local_sftp_entry.bytes_create",
            "{memberPath} · {sourceCount} bytes\n{sourceName} → {verified, select, yes {Create } other {Recheck }}{targetName}",
            source.review.source.memberPath, source.review.source.size, source.name, target.verified == null, target.name))
    }
    var secret by remember(targets) { mutableStateOf("") }
    var sole by remember(targets) { mutableStateOf(false) }
    SecurePasswordInput(secret, { secret = it }, enabled = !busy, label = tr("local_sftp_entry.sftp_password_for_both_folders",
        "SFTP password for both folders"))
    OutlinedCard(Modifier.toggleable(sole, enabled = !busy, role = Role.Checkbox) { sole = it }) {
        Text(tr("local_sftp_entry.confirmed_this_account_and_both_private_folders",
            "{sole, select, yes {Confirmed} other {Tap to confirm}} · This account and both private folders are dedicated to this " +
            "installation. No other writer can change either folder or its parents. Neither folder aliases the other.",
            sole), Modifier.padding(12.dp))
    }
    OutlinedButton(enabled = !busy && sole && secret.length in 1..512, onClick = {
        if (sole && secret.length in 1..512 && current() && plan === targets) approve(secret.also { secret = "" }, targets)
    }) { Text(tr("local_sftp_entry.copy_or_recheck_files_on_this_account", "Copy or recheck {rowsCount} files on this account", rows.size)) }
}

/** Files offered at once for one SFTP copy. The rest are found by name. */
private const val FILES_LISTED = 30
