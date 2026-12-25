package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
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
        Text("Deliver to WebDAV…")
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
        status = if (copy) "Delivering a new copy…" else "Checking the saved delivery…"
        scope.launch {
            try {
                val checked = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    fun active() = job.isActive && startCurrent() && engine() === source.engine &&
                        ((earlier == null && pending == null) || foreground == TransferPrivacyRuntime.lifecycleRevision) &&
                        LocalMutationFence.revision.isCurrent(revision)
                    if (!active()) LocalWebDavDelivery.Outcome.Refused("The reviewed transfer is no longer available.")
                    else if (earlier != null) {
                        val digest = document?.let { LocalChecksumManifestDocument.deliveryDigest(context, it, source.size, ::active) }
                        if (document != null && digest == null) LocalWebDavDelivery.Outcome.Refused(
                            "Could not read a document of the expected size. No WebDAV copy was requested.")
                        else LocalWebDavDelivery.recheck(context, source, delivery, destination, earlier, compareLocal, ::active, digest)
                    }
                    else if (copy) LocalWebDavDelivery.send(context, source, delivery, destination, sendName, ::active) { progress = it }
                    else if (pending != null) LocalWebDavDelivery.checkPrior(context, source, delivery, destination, pending, ::active)
                    else LocalWebDavDelivery.Outcome.Refused("Review the saved receipt again.")
                }
                if ((earlier != null || pending != null) && (!startCurrent() || !LocalMutationFence.revision.isCurrent(revision) ||
                    foreground != TransferPrivacyRuntime.lifecycleRevision ||
                    engine() !== source.engine)) {
                    status = "Delivery review changed. Reopen to check again."
                    return@launch
                }
                if (earlier == null) {
                    outcome = checked
                    if (checked is LocalWebDavDelivery.Outcome.Verified || checked is LocalWebDavDelivery.Outcome.Held)
                        sessionResults = sessionResults + (source.scope to checked)
                }
                if (checked is LocalWebDavDelivery.Outcome.Verified && earlier == null) history = null
                status = when (val result = checked) {
                    is LocalWebDavDelivery.Outcome.Verified -> "Verified at the destination · ${result.name}"
                    is LocalWebDavDelivery.Outcome.Comparison -> "Last check · No files changed by Chunks\n" + result.report
                    is LocalWebDavDelivery.Outcome.Held -> "Delivery needs readback · ${result.name}"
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
        ReviewableAlertDialog(onDismissRequest = { requested = null }, title = { Text("Retrieve from WebDAV?") },
            text = { Text("Read up to ${shownRequest.size} bytes from ${shownRequest.name}. Verify SHA-256 " +
                "${shownRequest.digest} before creating a new WebDAV-….bin file in Downloads/Chunks Exports. " +
                "Other apps may see it. " + (if (shownRequest.size > MAX_DAV_UPLOAD_BYTES)
                    "A file this large is read into private cache first and needs twice its size free. An interrupted read continues next time. "
                else "Interrupted reads can resume from a private cache after checking the Local source. ") +
                "Previous publications are checked only. No seeding files change.") },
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
                    status = "Verifying the saved copy…"
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val job = currentCoroutineContext()
                                WebDavRetrieval.copy(context, selected.first, selected.second, shownRequest) {
                                    job.isActive && valid()
                                }
                            }
                            status = when {
                                !valid() -> "Review changed. Check Downloads for an unconfirmed copy."
                                result == null -> "Could not verify this copy. Check Downloads, free space and the delivery receipt."
                                result.recovered -> "Verified existing Downloads copy · ${result.name}"
                                else -> "Created verified Downloads copy · ${result.name}"
                            }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            status = "Retrieval unconfirmed. Check Downloads before continuing."
                        } finally { busy = false }
                    }
                }) { Text("Verify and retrieve once") }
            }, dismissButton = { OutlinedButton({ requested = null }) { Text("Cancel") } })
    }

    ReviewableAlertDialog(onDismissRequest = close, title = { Text("Deliver a completed file") }, text = {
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
                Text("Choose a WebDAV folder you control. Reviewing the destination sends your sign-in to that HTTPS folder. Deliver one completed file. Media review of a delivered file stops at 8 MiB. Every wanted file must be finished, up to ${LocalWebDavDelivery.MAX_ROSTER} files. In a v1 torrent, a file that shares a piece with a skipped file can't be checked here. To send a whole download, use Deliver when finished.")
                OutlinedTextField(address, { password = ""; address = it.take(2048); status = null }, enabled = !busy, singleLine = true,
                    label = { Text("HTTPS collection address ending in /") }, modifier = Modifier.fillMaxWidth())
                HomeServiceAccess(address, HomeServices.Use.WEBDAV, enabled = !busy)
                OutlinedTextField(username, { password = ""; username = it.take(128); status = null }, enabled = !busy, singleLine = true,
                    label = { Text("WebDAV username") }, modifier = Modifier.fillMaxWidth())
                SecurePasswordInput(password, { password = it.take(512); status = null }, enabled = !busy,
                    label = "WebDAV password",
                    modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = {
                    if (busy || !startCurrent()) return@OutlinedButton
                    val place = WebDavPlace.review(address, username, password)
                    if (place == null) {
                        status = "Check the collection address and sign-in."
                        return@OutlinedButton
                    }
                    password = ""
                    busy = true
                    status = "Checking the source and WebDAV collection…"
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
                            } else status = "A supported completed source is unavailable."
                        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                        catch (_: Exception) { status = "The exact WebDAV collection could not be confirmed." }
                        finally { busy = false }
                    }
                }, enabled = !busy && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Review destination") }
            } else review?.let { (source, destination) ->
                if (available != null) OutlinedButton(onClick = {
                    if (!busy && startCurrent() && review?.first === source) {
                        history = null
                        page = 0
                        status = null
                        outcome = null
                        review = null
                    }
                }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to folder") }
                Text("${source.memberPath} · ${source.size} bytes")
                DeliverySelection(listOf(source), enabled && !busy) {
                    startCurrent() && !busy && engine() === source.engine && review?.first === source
                }
                source.transfer.verifiedV2Identity?.let { id ->
                    Text("V2 · ${id.v2}")
                    id.v1?.let { Text("V1 · $it") }
                }
                Text(destination.place.collection.toASCIIString(), style = MaterialTheme.typography.bodySmall)
                Text("Account: " + destination.place.principal)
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
                        catch (_: Exception) { status = "Could not read the delivery history." }
                        finally { busy = false }
                    }
                }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (history == null) "Show previously verified copies" else "Hide previous copies")
                }
                history?.let { records ->
                    Text("Previously verified here: ${records.size}. Check a file again to confirm its current contents.")
                    val displayed = records.drop(page * 5).take(5)
                    DeliveryChecksums(displayed, !busy) {
                        startCurrent() && history === records && engine() === source.engine &&
                            records.drop(page * 5).take(5) == displayed
                    }
                    val holdable = source.size <= MAX_DAV_UPLOAD_BYTES
                    if (!holdable) Text("Media review here stops at 8 MiB. Larger files can be retrieved, rechecked, compared and copied.")
                    if (displayed.isNotEmpty()) {
                        if (holdable) DeliveryDocumentPicker(displayed, !busy, ::startCurrent) { uri ->
                            run(source, false, displayed, compareLocal = true, document = uri)
                        }
                        Text("Check the Local file against the torrent first, then compare that reading and each shown WebDAV copy with its receipt. Expected payload · ${displayed.sumOf { it.size }} bytes. No uploads or replacements.")
                        OutlinedButton(onClick = { run(source, false, displayed, compareLocal = true) }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Compare Local with WebDAV history on this page") }
                    }
                    if (displayed.size > 1) {
                        Text("Check each shown copy once against its receipt. Expected payload · ${displayed.sumOf { it.size }} bytes. No uploads or replacements.")
                        OutlinedButton(onClick = { run(source, false, displayed) }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Recheck all ${displayed.size} shown copies") }
                    }
                    displayed.forEach { record ->
                        Text(record.name)
                        OutlinedButton(onClick = {
                            if (!busy && startCurrent() && review?.first === source && history === records &&
                                records.drop(page * 5).take(5) == displayed) requested = record
                        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("Retrieve ${record.name} to Downloads…")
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
                                    record in receipts.verified(source.scope, destination.place.scope) && active()
                                if (!saved()) null else destination.owner.retrieve(destination, record.name, record.size,
                                    record.digest, record.etag, active)?.takeIf { saved() }
                            }
                        }
                        WebDavPlaceCopy(source, destination, record, enabled && !busy) {
                            !busy && startCurrent() && review?.first === source && review?.second === destination &&
                                history === records && records.drop(page * 5).take(5) == displayed &&
                                engine() === source.engine
                        }
                        Text("SHA-256 " + record.digest, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { run(source, false, listOf(record)) }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp)) { Text("Recheck " + record.name) }
                    }
                    if (page > 0) OutlinedButton(onClick = { page = (page - 1).coerceAtLeast(0) }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Previous copies") }
                    if ((page + 1) * 5 < records.size) OutlinedButton(onClick = { page = (page + 1).coerceAtMost(records.lastIndex / 5) }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("More copies") }
                }
            }
            val total = review?.first?.size
            if (busy && total != null) {
                when (val step = progress) {
                    is LocalWebDavDelivery.Progress.Submitted -> Text("Submitted for upload · ${step.bytes} of $total bytes. Awaiting confirmation.")
                    is LocalWebDavDelivery.Progress.ReadBack -> Text("Read back for verification · ${step.bytes} of $total bytes. Checking SHA-256.")
                    null -> Unit
                }
            }
            status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }, confirmButton = { OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") } })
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
        failed -> Text("Could not read saved receipts. Reopen the file to try again.")
        !loaded -> Text("Looking for a pending delivery…")
        saved != null -> {
            Text("Pending WebDAV copy · ${saved.name}")
            Text("Read ${saved.size} bytes and compare with saved SHA-256 ${saved.digest}. No upload.")
            OutlinedButton(onClick = { submit(saved) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Check a prior delivery")
            }
        }
        outcome is LocalWebDavDelivery.Outcome.Held -> Text("Receipt changed. Reopen the file to refresh its history.")
        else -> {
            Text("Create a distinct file with a unique suffix. The original remains available for seeding.")
            if (source.canIncludeName) {
                androidx.compose.material3.FilterChip(selected = includeName, enabled = !busy,
                    onClick = toggleName,
                    label = { Text("Include source name in WebDAV filename") },
                    modifier = Modifier.heightIn(min = 48.dp))
            }
            Text("Filename pattern · " + source.destinationPattern(includeName))
            if (!includeName) Text("Only the filename is hidden. The file contents and size are unchanged.")
            OutlinedButton(onClick = { submit(null) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Create WebDAV copy")
            }
        }
    }
}

/** Delivery stops when this screen leaves the foreground, so a long one must not let it sleep. */
@Composable
internal fun KeepScreenOnWhile(busy: Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(view, busy) {
        val before = view.keepScreenOn
        if (busy) view.keepScreenOn = true
        onDispose { view.keepScreenOn = before }
    }
}
