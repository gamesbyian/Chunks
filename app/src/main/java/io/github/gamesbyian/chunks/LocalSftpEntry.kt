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

@Composable
internal fun LocalSftpEntry(transfer: LocalTransferStatus, engine: () -> LocalTorrentEngine?,
                            enabled: Boolean, revision: Int) {
    var open by remember(transfer.infoHash, transfer.nativeReviewToken, revision) { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Deliver to SFTP…")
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
    ReviewableAlertDialog(onDismissRequest = close, title = { Text("SFTP delivery") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (dav != null) {
                Text("Copy from WebDAV · ${dav.first().place.place.collection} · ${dav.first().place.place.principal}")
                Text("Missing files are read through private cache and checked against Local before upload. Existing SFTP copies are checked in place. Use a dedicated folder without aliases.")
            } else if (from is LocalSftpDelivery.FromSftp) {
                Text("Copy from this SFTP account to a different folder under the same parent")
                Text(from.review.destination.identity())
                Text("${from.receipt.name} · SHA-256 ${from.receipt.digest}")
                Text("Enter the same host, account and fingerprint. Chunks uses this password for separate sign-ins to read, write and verify the copy. Chunks reads the saved file through private cache and checks it against Local before writing. Choose a separate dedicated folder without aliases. A verified delivery there blocks a second copy.")
            } else if (from is LocalSftpDelivery.FromDav) {
                Text("Copy from WebDAV · ${from.place.place.collection} · ${from.place.place.principal}")
                Text("${from.receipt.name} · SHA-256 ${from.receipt.digest}")
                Text("Sending reads WebDAV again and checks the completed Local file. Interrupted reads may resume from private cache. Use the same host name, account, folder and fingerprint each time. Previous verified deliveries to that exact destination block another copy. Other aliases cannot be detected.")
            }
            val review = selected
            val members = choices
            val rows = batch
            val record = checking
            val earlier = history
            if (!finished && members == null) {
                Text("Use a private OpenSSH folder (0700) reserved for Chunks. No other writer may change it. Obtain the host fingerprint from the administrator.")
                OutlinedTextField(address, { if (!busy && choices == null) address = it }, modifier = Modifier.testTag("sftp.address"), enabled = !busy, singleLine = true,
                    label = { Text("sftp://host:22/absolute/folder") })
                OutlinedTextField(user, { if (!busy && choices == null) user = it }, modifier = Modifier.testTag("sftp.user"), enabled = !busy, singleLine = true, label = { Text("SFTP account") })
                OutlinedTextField(pin, { if (!busy && choices == null) pin = it }, modifier = Modifier.testTag("sftp.pin"), enabled = !busy, singleLine = true, label = { Text("SHA256 host fingerprint") })
                OutlinedButton(enabled = !busy, onClick = {
                    if (busy || choices != null || !current()) return@OutlinedButton
                    val place = runCatching { sftpDestination(address, user, pin, route) }.getOrNull()
                    if (place == null) status = "Check the address, account and SHA256 fingerprint."
                    else if (from is LocalSftpDelivery.FromSftp && !place.siblingOf(from.review.destination))
                        status = "Choose another sibling folder on this exact account and server."
                    else if ((dav != null || from != null) && !place.relayDestination()) status = "Use a lowercase host without a trailing dot, or a full decimal IPv4 address."
                    else {
                        busy = true
                        status = "Checking completed files and local receipts…"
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
                                    } else status = "Review unfinished or ambiguous SFTP receipts individually."
                                } else if (current() && reviews.isNotEmpty()) {
                                    choices = reviews
                                    if (from != null) selected = reviews.single()
                                    status = ""
                                } else status = "No eligible files. Reopen after completion."
                            } catch (_: Exception) {
                                status = "Could not inspect saved receipts."
                            } finally { busy = false }
                        }
                    }
                }) { Text(if (from == null && dav == null) "Choose completed file" else "Review SFTP destination") }
            } else if (!finished && rows != null) {
                SftpFolderApproval(rows, "$user · $address\n$pin", busy, dav, destination = { sftpDestination(it, user, pin, route) },
                    approve = { secret, download, sibling, requirements, selected ->
                    val guard = requirements.guard(context)
                    if (!busy && !finished && current() && rows === batch) {
                        busy = true
                        status = "Checking folder…"
                        scope.launch {
                            try {
                                val count = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    fun active() = job.isActive && current() && batch === rows &&
                                        engine() === rows.first().review.source.engine && guard.permits() && current()
                                    var verified = 0
                                    fun report(count: Int) {
                                        if (active()) status = "Verified $count of ${selected.size} files"
                                    }
                                    if (dav != null) LocalSftpDelivery.davSync(context, dav, rows, secret, true, ::report, ::active)
                                    else if (sibling != null) LocalSftpDelivery.siblingSync(context, rows, sibling, secret, true, ::report, ::active)
                                    else if (download) SftpRetrieval.copyFolder(context, rows, secret, { report(++verified) }, ::active)
                                    else LocalSftpDelivery.sync(context, rows, secret, true, ::report, selected, ::active)
                                }
                                status = "$count of ${selected.size} copies verified" + (if (download) " in Downloads." else " on SFTP.") +
                                    if (count < selected.size) " Reopen to check individual receipts before continuing." else ""
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                status = "Folder sync interrupted. Review individual receipts before continuing."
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
                                    status = if (plan == null) "Use a lowercase host, check all files are eligible and resolve individual receipts first." else ""
                                }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) { status = "Could not inspect folder receipts." }
                            finally { busy = false }
                        }
                    }
                }) { Text("Review folder sync…") }
                Text("Choose one completed file. The local copy stays in place.")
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
                if (found.size > listed.size) Text("${listed.size} of ${found.size} files shown. Type part of a name to find another.")
                listed.forEach { item ->
                    OutlinedButton(enabled = !busy, onClick = { if (!busy && batch == null) selected = item }) { Text(item.source.memberPath) }
                }
            } else if (!finished && earlier != null) {
                SftpHistory(earlier, choose = { checking = it; history = null }, back = { history = null })
            } else if (!finished && review?.blocked == true && record == null) {
                Text("${review.source.memberPath} · ${review.name}")
                Text("Chunks cannot confirm it created the partial file for this selection. No password is needed. Check the destination separately or choose another folder. Chunks will leave these files untouched.")
            } else if (!finished && review != null) {
                Text("${review.source.memberPath} · ${review.source.size} bytes\n$user · $address\n$pin\n${record?.name ?: review.name}")
                DeliverySelection(listOf(review.source), !busy) {
                    current() && !busy && selected === review && checking === record && engine() === review.source.engine
                }
                if (record != null) Text("Check the saved file or copy it to another destination. Interrupted reads may resume from private cache. Chunks verifies the result against the original receipt. Only a separately confirmed SFTP copy writes to another SFTP folder.")
                else Text("Send only to a folder reserved for Chunks. The local file stays in place. Existing files are never replaced.")
                if (record == null && review.prior != null) {
                    val count = review.attempts.orEmpty().size
                    Text("Earlier resume attempts · $count of ${SftpDelivery.MAX_ATTEMPTS}. Earlier partial files stay in the folder.")
                    if (count == SftpDelivery.MAX_ATTEMPTS)
                        Text("Only the final file can be checked. No more partial files will be created.")
                    else Text("Check the final copy or verify the longest saved prefix and reuse it in a new file. Requires OpenSSH copy-data and room for a full copy.")
                }
                SecurePasswordInput(password, { password = it }, modifier = Modifier.testTag("sftp.password"), enabled = !busy,
                    label = "SFTP password for this delivery")
                if (record == null && review.prior != null) {
                    OutlinedButton(enabled = !busy && password.length in 1..512, onClick = {
                        if (!busy && !finished) {
                            busy = true
                            val credential = password
                            password = ""
                            status = "Comparing saved bytes…"
                            scope.launch {
                                try {
                                    val progress = withContext(Dispatchers.IO) {
                                        val job = currentCoroutineContext()
                                        LocalSftpDelivery.progress(context, review, credential) {
                                            job.isActive && current() && engine() === review.source.engine
                                        }
                                    }
                                    if (current()) status = when {
                                        progress == null -> "Review changed. Reopen to check the pending delivery."
                                        progress.published -> {
                                            finalSeen = true
                                            "Final file matches. Enter the password again to confirm without uploading."
                                        }
                                        else -> "Partial file matches · ${progress.matched} of ${review.source.size} bytes. No upload."
                                    }
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    status = "Could not verify the pending copy. No upload."
                                } finally { busy = false }
                            }
                        }
                    }) { Text("Check progress without uploading") }
                }
                fun submit(finalOnly: Boolean, retrieve: Boolean = false) {
                    if (!busy && !finished && (finalOnly || record != null || soleWriter)) {
                        busy = true
                        val credential = password
                        password = ""
                        status = "Checking the source and destination…"
                        scope.launch {
                            try {
                                var copy: SftpRetrieval.Copy? = null
                                val ok = withContext(Dispatchers.IO) {
                                    val job = currentCoroutineContext()
                                    fun active() = job.isActive && current() && engine() === review.source.engine
                                    if (retrieve && record != null) {
                                        copy = SftpRetrieval.copy(context, review, record, credential, { count ->
                                            if (job.isActive) status = "Checked in private cache · $count of ${record.size} bytes"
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
                                        if (saved.recovered) "Already verified in Downloads · ${saved.name}"
                                        else "Verified in Downloads · ${saved.name} · resumed at ${saved.resumedAt} bytes"
                                    } else "Downloads copy unconfirmed. Check the receipt again."
                                } else if (ok && current()) "Verified destination bytes · ${record?.name ?: review.name}"
                                    else if (finalOnly) "Final copy unverified. No upload. Reopen to review the receipt."
                                    else if (record != null) "Could not verify the saved copy. No files changed."
                                    else "Delivery unverified. Reopen to check the saved copy."
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                status = if (retrieve) "Downloads copy unconfirmed. Reopen the receipt to check or resume."
                                    else if (finalOnly) "Final copy unverified. No upload. Reopen to review the receipt."
                                    else if (record != null) "Could not verify the saved copy. Check access and the destination file."
                                    else "Delivery unverified. Check access and storage, then reopen to review any pending copy."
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
                    }) { Text("Copy to another folder on this SFTP account…") }
                    sibling?.let { grant ->
                        SftpDialog(transfer, engine, revision, grant) { sibling = null }
                    }
                    ReviewReadCache(record, !busy && !finished, {
                        !busy && !finished && current() && selected === review && checking === record &&
                            engine() === review.source.engine
                    }) { RetrievalCheckpoint.sftp(context, review, record) }
                    if (record.size > MAX_DAV_UPLOAD_BYTES) Text("Media review here stops at 8 MiB. Copying to Downloads or another " +
                        "folder first keeps the whole file in private cache, so it needs twice its size free.")
                    else DeliveryMediaReview(review.source, record, "$user · $address\n$pin", WebTraffic.SFTP, ready,
                        current = { !busy && !finished && current() && selected === review && checking === record &&
                            engine() === review.source.engine },
                        consume = { password.also { password = "" } }) { secret, active ->
                        SftpRetrieval.inspect(context, review, record, secret, active)
                    }
                    CopyToDav(review.source, "$user · $address\n$pin", record,
                        "Copy or resume SFTP file to WebDAV…", !busy, {
                            current() && selected === review && checking === record && engine() === review.source.engine
                        }, canOpen = ready, takePassword = { password.also { password = "" } }) { app, target, credential, active ->
                        SftpRetrieval.relay(app, review, record, credential, target, current = active).copyMessage()
                    }
                }
                if (record != null) OutlinedButton(enabled = ready, onClick = { submit(false, retrieve = true) }) {
                    Text("Copy or resume SFTP file to Downloads")
                }
                val pending = record == null && review.prior != null
                if (pending) {
                    OutlinedButton(enabled = ready, onClick = { submit(true) }) { Text("Confirm final copy only") }
                }
                if (!pending || (!finalSeen && review.attempts.orEmpty().size < SftpDelivery.MAX_ATTEMPTS)) {
                    if (record == null) {
                        OutlinedCard(Modifier.testTag("sftp.soleWriter").toggleable(
                            value = soleWriter, enabled = !busy, role = Role.Checkbox,
                            onValueChange = { soleWriter = it }
                        ).heightIn(min = 48.dp)) {
                            Text((if (soleWriter) "Confirmed" else "Tap to confirm") +
                                " · This account is dedicated to this installation. No other person, app or process can change this folder or its parents.",
                                Modifier.padding(12.dp))
                        }
                    }
                    OutlinedButton(enabled = ready && (record != null || soleWriter), onClick = { submit(false) }) {
                        Text(if (record != null) "Check saved copy only" else if (pending) "Check and resume" else "Send new copy")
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
                            status = "Could not read the saved receipts."
                        } finally { busy = false }
                    }
                }) { Text("Review previous SFTP copies") }
            }
            Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }, confirmButton = { OutlinedButton(onClick = close) { Text(if (busy) "Stop and close" else "Close") } })
}

@Composable
private fun SftpHistory(rows: List<LocalWebDavReceiptJournal.Pending>,
                        choose: (LocalWebDavReceiptJournal.Pending) -> Unit, back: () -> Unit) {
    var start by remember(rows) { mutableStateOf(0) }
    if (rows.isEmpty()) Text("No verified copies for this file and destination.")
    else Text("Choose a saved copy to recheck. No connection until you confirm.")
    val end = minOf(rows.size, start + 5)
    if (start > 0) OutlinedButton(onClick = { start -= 5 }) { Text("Previous copies") }
    for (row in rows.subList(start, end)) {
        OutlinedButton(onClick = { choose(row) }) { Text(row.name) }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (end < rows.size) OutlinedButton(onClick = { start = end }, modifier = place) { Text("More copies") }
        OutlinedButton(onClick = back, modifier = place) { Text("Back to delivery") }
    }
}

internal fun sftpDestination(address: String, user: String, pin: String, lease: WebTraffic.Lease) =
    SftpDelivery(address, user, pin) { host, port, current ->
        val proxy = lease.route() ?: return@SftpDelivery null
        val ip = proxy.resolve(host).single()
        SftpDelivery.Tunnel(ip, PinnedTorrentSocketFactory(setOf(ip), port, proxy) {
            if (!lease.current() || !current.asBoolean) throw java.io.IOException("Route changed")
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
    Text("Copy missing files and recheck saved files · ${chosen.size} of ${rows.size} members · ${chosen.sumOf { it.review.source.size }} bytes")
    if (chosen.isNotEmpty()) FolderNetworkReview(FolderTransferCost.from(chosen.map { it.review.source.size to (it.verified != null) }, dav != null))
    Text("Each file uses this password for separate connections to the same account. New uploads require another sign-in for verification. Local files stay in place. An interrupted copy stops the batch. Reopen and resolve that file separately before continuing.")
    rows.forEachIndexed { index, it ->
        if (dav != null) Text("WebDAV · ${dav[index].receipt.name} · SHA-256 ${dav[index].receipt.digest}")
        val id = it.review.source.scope
        if (dav == null) OutlinedCard(Modifier.toggleable(id in shown, enabled = !busy, role = Role.Checkbox) { include ->
            if (!busy && selection == shown) {
                selection = if (include) shown + id else shown - id
                dedicated = false
                secret = ""
            }
        }) {
            Text((if (id in shown) "Included" else "Excluded") + " · " + it.review.source.memberPath, Modifier.padding(12.dp))
        }
        Text("${it.review.source.memberPath} · ${it.review.source.size} bytes\n" +
            (if (id !in shown) "Skip " else if (it.verified == null) "Create " else "Recheck ") + it.name)
    }
    SecurePasswordInput(secret, { secret = it }, enabled = !busy, label = "SFTP password for this batch")
    OutlinedCard(Modifier.toggleable(dedicated, enabled = !busy, role = Role.Checkbox) { dedicated = it }) {
        Text((if (dedicated) "Confirmed" else "Tap to confirm") +
            " · This account is dedicated to this installation. No other person, app or process can change this folder or its parents.",
            Modifier.padding(12.dp))
    }
    OutlinedButton(enabled = !busy && dedicated && shown.isNotEmpty() && secret.length in 1..512, onClick = {
        if (dedicated && selection == shown && shown.isNotEmpty() && secret.length in 1..512)
            approve(secret.also { secret = "" }, false, null, requirements, shown)
    }) { Text("Sync these files once") }
    if (dav == null && shown == all && rows.all { it.verified != null }) {
        Text("Or copy all listed files from SFTP to shared Downloads as separate SFTP.bin files with unique names. " +
            "Other apps may see them. Already published copies are verified in place. Interrupted reads can resume while the private cache remains.")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = !busy && dedicated && secret.length in 1..512, onClick = {
                if (dedicated && secret.length in 1..512) approve(secret.also { secret = "" }, true, null, requirements, all)
            }, modifier = place) { Text("Copy or resume ${rows.size} SFTP files to Downloads") }
            OutlinedButton(enabled = !busy, onClick = {
                secret = ""
                dedicated = false
                sibling = true
            }, modifier = place) { Text("Review another SFTP folder on this account…") }
        }
        val files = rows.map { it.review.source to requireNotNull(it.verified) }
        Text("For WebDAV, sign in separately. Chunks uses this SFTP password for each missing file. Existing destination files are checked against the saved SFTP receipts.")
        CopyToDav(files.first().first, target, files.first().second,
            "Copy or resume ${rows.size} SFTP files to WebDAV…", !busy, { dedicated && current() },
            canOpen = dedicated && secret.length in 1..512,
            takePassword = { secret.also { secret = "" } }, initialRequirements = requirements, batch = files) { context, to, password, active ->
            SftpRetrieval.relayFolder(context, rows, password, to, active)
        }
    }
    OutlinedButton(enabled = !busy, onClick = back) { Text(if (dav == null) "Back to individual files" else "Change SFTP destination") }
}

internal fun sftpProgress(phase: SftpDelivery.Phase, count: Long, prefix: Long, total: Long): String =
    when (phase) {
        SftpDelivery.Phase.PREFIX -> "Reused and checked $count of $total bytes on the server"
        SftpDelivery.Phase.WRITE -> "Server acknowledged $count new bytes · $prefix reused · $total total. Verification pending."
        SftpDelivery.Phase.STAGE_CHECK -> "Checking partial file · $count of $total bytes"
        SftpDelivery.Phase.FINAL_CHECK -> "Checking published copy over a new connection · $count of $total bytes"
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
    OutlinedButton({ if (!loading && !busy) back() }, enabled = !loading && !busy) { Text("Back to source folder") }
    if (targets == null) {
        Text("Choose a different private folder under the same parent, host, account and fingerprint.")
        OutlinedTextField(address, { if (!loading && plan == null) { address = it; problem = false } }, singleLine = true, enabled = !loading,
            label = { Text("sftp://host:22/absolute/folder") })
        if (problem) Text("Check the destination address and resolve any pending or conflicting copies individually.")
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
        }) { Text("Review destination names") }
        return
    }
    Text("Destination · ${targets.first().review.destination.identity()}")
    FolderNetworkReview(FolderTransferCost.from(targets.map { it.review.source.size to (it.verified != null) }, true))
    Text("Missing copies pass through private cache and are checked against Local. Existing destination files are read back. Each read, upload and verification can use a separate sign-in. Interrupted copies require individual review.")
    for ((source, target) in rows.zip(targets)) {
        Text("${source.review.source.memberPath} · ${source.review.source.size} bytes\n${source.name} → " +
            (if (target.verified == null) "Create " else "Recheck ") + target.name)
    }
    var secret by remember(targets) { mutableStateOf("") }
    var sole by remember(targets) { mutableStateOf(false) }
    SecurePasswordInput(secret, { secret = it }, enabled = !busy, label = "SFTP password for both folders")
    OutlinedCard(Modifier.toggleable(sole, enabled = !busy, role = Role.Checkbox) { sole = it }) {
        Text((if (sole) "Confirmed" else "Tap to confirm") +
            " · This account and both private folders are dedicated to this installation. No other writer can change either folder or its parents. Neither folder aliases the other.", Modifier.padding(12.dp))
    }
    OutlinedButton(enabled = !busy && sole && secret.length in 1..512, onClick = {
        if (sole && secret.length in 1..512 && current() && plan === targets) approve(secret.also { secret = "" }, targets)
    }) { Text("Copy or recheck ${rows.size} files on this account") }
}

/** Files offered at once for one SFTP copy. The rest are found by name. */
private const val FILES_LISTED = 30
