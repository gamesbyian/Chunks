package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.LocalNetworkIdentity
import io.github.gamesbyian.chunks.model.LocalReachability
import io.github.gamesbyian.chunks.model.localNetworkLines
import io.github.gamesbyian.chunks.model.MetainfoReview
import io.github.gamesbyian.chunks.model.MetainfoShareCopy
import io.github.gamesbyian.chunks.model.metainfoShareCopyLines
import io.github.gamesbyian.chunks.model.metainfoReviewLines
import io.github.gamesbyian.chunks.model.localReachabilityLines
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.07 for a Local Device job: one read-only reachability read, only when the person asks, off the main thread.
 * It sends nothing to any peer or external server and changes nothing.
 */
@Composable
internal fun LocalDetailsReachability(
    infoHash: String, engine: () -> LocalDetailsPort?,
    readNetwork: (android.content.Context) -> LocalNetworkIdentity? = LocalNetworkIdentity::read,
    copyOwner: DetailCopyOwner? = null,
    expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var request by remember(infoHash) { mutableIntStateOf(0) }
    var observedRequest by remember(infoHash) { mutableIntStateOf(0) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var facts by remember(infoHash) { mutableStateOf<LocalReachability?>(null) }
    var network by remember(infoHash) { mutableStateOf<LocalNetworkIdentity?>(null) }
    var problem by remember(infoHash) { mutableStateOf<String?>(null) }
    val requested = request
    LaunchedEffect(infoHash, requested) {
        if (requested == 0) return@LaunchedEffect
        reading = true
        val read = withContext(Dispatchers.IO) {
            try { engine()?.readForDetails(infoHash, expected) { reachability(infoHash) } }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        // F08.07: the OS's active network, read in the same on-request pass (no request is sent anywhere).
        network = if (read == null) null else withContext(Dispatchers.IO) {
            try { readNetwork(context) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        facts = read
        problem = if (read == null) tr("local_details_reachability.incoming_connections_could_not_be_read_the",
            "Incoming connections could not be read. The local engine may not be running.") else null
        observedRequest = requested
        reading = false
    }
    ReadWhenShown(infoHash) { if (request == 0) request++ }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PartRead(tr("common.incoming_connections", "Incoming connections"), if (facts == null) tr("common.check_incoming_connections", "Check incoming connections") else tr("common.check_incoming_connections_again",
            "Check incoming connections again"), !reading, ChunksSemantics.DETAILS_LOCAL_REACHABILITY) { request++ }
        val lines = when {
            reading -> listOf(tr("local_details_reachability.reading_this_devices_connections", "Reading this device's connections…"))
            problem != null -> listOf(problem!!)
            else -> facts?.let { f -> localReachabilityLines(f).let { lines ->
                lines.dropLast(1) + localNetworkLines(network, f.listenPort) + lines.last() } }.orEmpty()
        }
        val reviewed = facts != null && !reading && requested == observedRequest
        ReviewedDetailLines(lines, if (reviewed) copyOwner else null, requested, tr("common.copy_connection_check", "Copy connection check")) {
            request == requested && observedRequest == requested && !reading && facts != null
        }
        if (reviewed) facts?.let { LocalPortFromServers(it) { copyOwner?.current?.invoke() != false && request == requested } }
    }
}

/** Use only after an exact successful review. Progress and raw errors have no copy authority. */
@Composable
internal fun ReviewedDetailLines(
    lines: List<String>, owner: DetailCopyOwner?, request: Int, action: String, current: () -> Boolean
) {
    if (lines.isEmpty()) return
    val copy = owner?.let { DetailCopyOwner(it.generation to request) { it.current() && current() } }
    SelectableDetailText(copy, lines) {
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
    CopyDetailValue(copy, action, lines.joinToString("\n"))
}

/**
 * F08.13 for a Local Device job: one read-only review of its .torrent definition, only when the person asks, off
 * the main thread. Tracker addresses are reduced to host names; the review itself shares, saves and changes nothing.
 * Once reviewed, the person may share a NEW copy holding only the `info` dictionary (same info hash, no tracker
 * address or passkey), built from a fresh engine read and handed to Android's share sheet through the app-owned
 * read-only export provider; no external document is written.
 */
@Composable
internal fun LocalDetailsMetainfoReview(
    infoHash: String, engine: () -> LocalDetailsPort?,
    shareCopy: (suspend (android.content.Context, String, ByteArray) -> Unit)? = null,
    magnetAction: (android.content.Context, String, Boolean) -> Boolean = ::offerIdentityMagnet,
    copyOwner: DetailCopyOwner? = null,
    expected: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null
) = MetainfoReviewSection(infoHash, read = { engine()?.readForDetails(infoHash, expected) { metainfo(infoHash) } }, enabled = true,
    reviewTag = ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW, shareTag = ChunksSemantics.DETAILS_LOCAL_METAINFO_SHARE,
    explainFailure = null, shareCopy = shareCopy, magnetAction = magnetAction, copyOwner = copyOwner)

/**
 * The shared review-and-share-copy section. [read] runs on Dispatchers.IO and returns the exact definition, or null
 * when none is held. A failed read becomes "not held" when [explainFailure] is null (the Local engine), else that
 * explanation; it is never shown as a definition. [enabled] false (an out-of-date list) starts no read.
 */
@Composable
internal fun MetainfoReviewSection(
    infoHash: String, read: suspend () -> ByteArray?, enabled: Boolean, reviewTag: String, shareTag: String?,
    explainFailure: ((Exception) -> String)?,
    shareCopy: (suspend (android.content.Context, String, ByteArray) -> Unit)? = null,
    magnetAction: (android.content.Context, String, Boolean) -> Boolean = ::offerIdentityMagnet,
    unavailableMessage: String? = null,
    copyOwner: DetailCopyOwner? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var request by remember(infoHash) { mutableIntStateOf(0) }
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycleRevision = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    var owner by remember(infoHash) { mutableStateOf<Any?>(null) }
    var approved by remember(infoHash) { mutableStateOf<(() -> Boolean)?>(null) }
    var observedRequest by remember(infoHash) { mutableIntStateOf(0) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var review by remember(infoHash) { mutableStateOf<MetainfoReview?>(null) }
    var sharing by remember(infoHash) { mutableStateOf(false) }

    var shareLines by remember(infoHash) { mutableStateOf<List<String>>(emptyList()) }
    var problem by remember(infoHash) { mutableStateOf<String?>(null) }
    val requested = request
    LaunchedEffect(infoHash, requested) {
        if (requested == 0) return@LaunchedEffect
        reading = true
        shareLines = emptyList()
        problem = null
        var failure: String? = null
        review = withContext(Dispatchers.IO) {
            try { MetainfoReview.of(read(), infoHash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) {
                if (explainFailure == null) MetainfoReview.NotAvailable else { failure = explainFailure(error); null }
            }
        }
        problem = failure?.let { tr("local_details_reachability.the_torrent_definition_could_not_be_read",
            "The .torrent definition could not be read: {value}",
            it) }
        observedRequest = requested
        reading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            owner = copyOwner?.generation
            approved = {
                copyOwner != null && copyOwner.current() && visibility == TransferPrivacyRuntime.visibilityRevision &&
                    policy == TransferPrivacyPolicyStore.revision && lifecycleRevision == TransferPrivacyRuntime.lifecycleRevision &&
                    RemoteCredentialLock.current(credential)
            }
            request++
        }, enabled = enabled && !reading && !sharing,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(reviewTag)) {
            Text(if (review == null) tr("local_details_reachability.review_torrent_definition", "Review .torrent definition") else tr("local_details_reachability.review_torrent_definition_again",
                "Review .torrent definition again"))
        }
        val lines = when {
            reading -> listOf(tr("local_details_reachability.reading_this_transfers_definition", "Reading this transfer's definition…"))
            problem != null -> listOf(problem!!)
            review == MetainfoReview.NotAvailable && unavailableMessage != null -> listOf(unavailableMessage)
            else -> review?.let(::metainfoReviewLines).orEmpty()
        }
        val reviewed = enabled && review is MetainfoReview.Reviewed && !reading && requested == observedRequest
        ReviewedDetailLines(lines, if (reviewed) copyOwner else null, requested, tr("local_details_reachability.copy_definition_summary",
            "Copy definition summary")) {
            request == requested && observedRequest == requested && !reading && review is MetainfoReview.Reviewed
        }
        if (shareTag != null && !reading && review is MetainfoReview.Reviewed) {
            Text(tr("local_details_reachability.a_shared_copy_keeps_the_name_every",
                "A shared copy keeps the name, every file name and size, and the info hash. It leaves out every tracker address."), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = {
                sharing = true
                shareLines = listOf(tr("local_details_reachability.preparing_a_copy_without_trackers", "Preparing a copy without trackers…"))
                scope.launch {
                    shareLines = try {
                        val copy = withContext(Dispatchers.IO) { MetainfoShareCopy.of(read(), infoHash) }
                        when (copy) {
                            is MetainfoShareCopy.Ready -> {
                                if (shareCopy == null) offerMetainfoShareCopy(context, MetainfoShareCopy.filename(copy.preview), copy.bytes)
                                else shareCopy(context, MetainfoShareCopy.filename(copy.preview), copy.bytes)
                                metainfoShareCopyLines(copy)
                            }
                            MetainfoShareCopy.NotAvailable -> listOf(tr("local_details_reachability.no_complete_definition_is_held_for_this",
                                "No complete definition is held for this transfer now, so nothing was shared."))
                            MetainfoShareCopy.Unsupported -> listOf(tr("local_details_reachability.this_definition_could_not_be_copied_without",
                                "This definition could not be copied without trackers here, so nothing was shared."))
                            MetainfoShareCopy.IdentityMismatch -> listOf(tr("local_details_reachability.the_definition_read_back_did_not_match",
                                "The definition read back did not match this transfer's info hash, so nothing was shared."))
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        shareLines = listOf(tr("local_details_reachability.sharing_was_interrupted_no_external_document_was",
                            "Sharing was interrupted. No external document was changed."))
                        throw cancel
                    } catch (failure: Exception) {
                        listOf(tr("local_details_reachability.could_not_prepare_the_copy_no_external",
                            "Could not prepare the copy: {failureMessage}. No external document was changed.",
                            failure.message ?: tr("local_details_reachability.private_export_unavailable",
                            "private export unavailable")))
                    } finally { sharing = false }
                }
            }, enabled = enabled && !sharing,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(shareTag)) {
                Text(tr("common.share_copy_without_trackers", "Share copy without trackers"))
            }
            val reviewed = (review as MetainfoReview.Reviewed).preview
            val exact = review as MetainfoReview.Reviewed
            if (enabled && requested == observedRequest && exact.disclosure != null && copyOwner != null &&
                owner == copyOwner.generation && approved?.invoke() == true) {
                androidx.compose.runtime.key(exact, copyOwner.generation) {
                    SensitiveDefinitionShare(exact, shareTag, read, shareCopy, magnetAction,
                        current = { review === exact && request == requested && copyOwner.current() && approved?.invoke() == true },
                        busy = { sharing }, setBusy = { sharing = it }, report = { shareLines = listOf(it) })
                }
            } else if (enabled && reviewed.trackerCount > 0 && exact.disclosure == null) {
                Text(tr("local_details_reachability.the_addresses_could_not_all_be_reviewed",
                    "The addresses could not all be reviewed. Only tracker-free sharing is available."))
            }
            // TRANSFER-SHARING phase 1: a magnet from the reviewed exact identity, never with a tracker address.
            if (reviewed.infoHashV1.equals(infoHash, ignoreCase = true))
                TransferMagnetShareSection(reviewed.infoHashV1, reviewed.name, reviewed.isPrivate,
                    enabled = enabled && !sharing, tag = shareTag, magnetAction = magnetAction,
                    authorized = { copyOwner?.current?.invoke() != false },
                    onDone = { shareLines = listOf(it) })
        }
        if (shareLines.isNotEmpty()) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            shareLines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

/**
 * TRANSFER-SHARING phase 1 for any client: Share or Copy a magnet built from the exact v1 info hash and name only,
 * so no tracker address or passkey is ever included. [isPrivate] null means the client does not say. Sends nothing
 * by itself and reads nothing from the client.
 */
@Composable
internal fun TransferMagnetShareSection(
    infoHash: String, name: String, isPrivate: Boolean?, enabled: Boolean, tag: String,
    magnetAction: (android.content.Context, String, Boolean) -> Boolean = ::offerIdentityMagnet,
    authorized: () -> Boolean = { true },
    onDone: ((String) -> Unit)? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val magnet = io.github.gamesbyian.chunks.model.TorrentIdentityHandoff.prepare(infoHash, name) ?: return
    var done by remember(infoHash) { mutableStateOf<String?>(null) }
    fun report(text: String) { if (onDone != null) onDone(text) else done = text }
    val allowed by androidx.compose.runtime.rememberUpdatedState { enabled && authorized() }
    fun offer(copy: Boolean) = report(when {
        !allowed() -> tr("local_details_reachability.this_transfer_is_no_longer_current_nothing",
            "This transfer is no longer current. Nothing was shared.")
        !magnetAction(context, magnet, copy) ->
            if (copy) tr("local_details_reachability.could_not_copy_the_magnet_link", "Could not copy the magnet link.") else tr("common.android_sharing_could_not_be_opened_nothing",
                "Android sharing could not be opened. Nothing was shared.")
        copy -> tr("local_details_reachability.copied_a_magnet_link_without_trackers_nothing",
            "Copied a magnet link without trackers. Nothing was added, started or changed.")
        else -> tr("local_details_reachability.opened_android_sharing_for_a_magnet_link",
            "Opened Android sharing for a magnet link without trackers. Nothing was added, started or changed.")
    })
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("local_details_reachability.a_magnet_link_holds_only_the_info",
            "A magnet link holds only the info hash and the name. It has no tracker address or passkey, so the receiving app finds " +
            "the files and peers itself.{isPrivate}",
            when (isPrivate) {
                true -> tr("local_details_reachability.this_is_a_private_transfer_without_its",
                    " This is a private transfer: without its tracker, a magnet link usually finds no peers.")
                null -> tr("local_details_reachability.for_a_private_transfer_a_magnet_link",
                    " For a private transfer, a magnet link without its tracker usually finds no peers.")
                false -> ""
            }), style = MaterialTheme.typography.bodyMedium)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(onClick = { offer(copy = false) }, enabled = enabled, modifier = place.testTag("$tag.magnet")) {
                    Text(tr("common.share_magnet_link", "Share magnet link"))
                }
                OutlinedButton(onClick = { offer(copy = true) }, enabled = enabled, modifier = place.testTag("$tag.copy_magnet")) {
                    Text(tr("common.copy_magnet_link", "Copy magnet link"))
                }
            }
        }
        done?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

/**
 * Hands a reviewed magnet to Android's share sheet, or copies it through [InformationClipboard] with sensitive
 * metadata. Sends nothing by itself; false means Android refused and nothing was shared. Callers check authority.
 */
internal fun offerIdentityMagnet(context: android.content.Context, magnet: String, copy: Boolean): Boolean {
    if (copy) return InformationClipboard(context, sensitive = true) { true }.copy(magnet)
    return try {
        context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, magnet), tr("common.share_magnet_link", "Share magnet link"))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: RuntimeException) { false }
}

/** Publishes a NEW app-owned read-only file (never overwriting one) and opens Android's share sheet for it. */
internal suspend fun offerMetainfoShareCopy(context: android.content.Context, filename: String, bytes: ByteArray) =
    offerMetainfoShareCopy(context, filename, bytes) { true }

internal suspend fun offerMetainfoShareCopy(
    context: android.content.Context, filename: String, bytes: ByteArray, current: () -> Boolean
) = io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare.shareReviewed(
    context, filename, bytes, "application/x-bittorrent", tr("common.torrent_file", ".torrent file"), current)

private enum class AddressExport { FILE, SHARE, COPY }

@Composable
internal fun SensitiveDefinitionShare(
    exact: io.github.gamesbyian.chunks.model.AddressedShare, tag: String, read: suspend () -> ByteArray?,
    shareCopy: (suspend (android.content.Context, String, ByteArray) -> Unit)?,
    magnetAction: (android.content.Context, String, Boolean) -> Boolean,
    current: () -> Boolean, busy: () -> Boolean, setBusy: (Boolean) -> Unit, report: (String) -> Unit
) {
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var confirmFull by remember { mutableStateOf(false) }
    var epoch by remember { mutableIntStateOf(0) }
    val active by androidx.compose.runtime.rememberUpdatedState(current)
    val clipboard = rememberInformationClipboard(exact, sensitive = true) { active() }
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                confirmFull = false
                epoch++
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); epoch++ }
    }
    val seen = epoch
    fun valid() = epoch == seen && active() && lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
    fun send(action: AddressExport) {
        if (!valid() || !confirmFull || busy()) return
        confirmFull = false
        setBusy(true)
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { read()?.copyOf()?.takeIf(exact::matches) }
                if (bytes == null || !valid()) {
                    report(tr("local_details_reachability.the_definition_or_access_changed_review_it",
                        "The definition or access changed. Review it again. Nothing was shared."))
                } else if (action == AddressExport.FILE) {
                    val filename = requireNotNull(exact.filename)
                    if (shareCopy == null) io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare.shareReviewed(
                        context, filename, bytes, "application/x-bittorrent", tr("common.torrent_file", ".torrent file"), ::valid)
                    else shareCopy(context, filename, bytes)
                    report(tr("local_details_reachability.prepared_a_read_only_copy_of_the",
                        "Prepared a read-only copy of the full .torrent with the reviewed addresses."))
                } else {
                    val magnet = withContext(Dispatchers.IO) { exact.sensitiveMagnet(bytes) }
                    if (magnet == null || !valid()) report(tr("local_details_reachability.the_link_is_unavailable_or_too_long",
                        "The link is unavailable or too long. Nothing was shared."))
                    else if (action == AddressExport.COPY) {
                        report(if (clipboard.copy(magnet)) tr("local_details_reachability.copied_a_magnet_with_the_reviewed_addresses",
                            "Copied a magnet with the reviewed addresses.") else tr("common.could_not_copy_the_magnet",
                            "Could not copy the magnet."))
                    } else {
                        report(if (magnetAction(context, magnet, false))
                            tr("local_details_reachability.opened_android_sharing_for_a_magnet_with",
                                "Opened Android sharing for a magnet with the reviewed addresses.")
                            else tr("common.android_sharing_could_not_be_opened_nothing",
                                "Android sharing could not be opened. Nothing was shared."))
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                report(tr("local_details_reachability.could_not_complete_sharing_review_the_definition",
                    "Could not complete sharing. Review the definition again."))
            } finally { setBusy(false) }
        }
    }
    val button = Modifier.heightIn(min = 48.dp)
    if (!confirmFull) OutlinedButton(onClick = { if (valid()) confirmFull = true }, enabled = !busy(),
        modifier = button.testTag("$tag.full")) {
        Text(if (exact.hasTrackers) tr("local_details_reachability.share_with_trackers", "Share with trackers…") else tr("local_details_reachability.share_with_web_seeds",
            "Share with web seeds…"))
    } else {
        Text(tr("local_details_reachability.includes_private_tracker_addresses_usually_contain_your",
            "Includes {disclosure}. {isPrivate, select, yes {Private tracker addresses usually contain your personal passkey. } other " +
            "{}}Anyone with a passkey or signed URL can use your access. {filename, select, yes {The full file can include comments " +
            "and other private fields. } other {}}Magnet links flatten tracker tiers. Other apps and synced devices may read your " +
            "clipboard.",
            exact.disclosure, exact.isPrivate, exact.filename != null),
            color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (exact.filename != null) OutlinedButton({ send(AddressExport.FILE) }, place.testTag("$tag.full_confirm"), enabled = !busy()) {
                Text(tr("local_details_reachability.share_full_torrent_with_addresses", "Share full .torrent with addresses"))
            }
            OutlinedButton({ send(AddressExport.SHARE) }, place.testTag("$tag.address_magnet"), enabled = !busy()) {
                Text(tr("local_details_reachability.share_magnet_with_addresses", "Share magnet with addresses"))
            }
            OutlinedButton({ send(AddressExport.COPY) }, place.testTag("$tag.address_copy"), enabled = !busy()) {
                Text(tr("local_details_reachability.copy_magnet_with_addresses", "Copy magnet with addresses"))
            }
            OutlinedButton({ confirmFull = false }, place) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}
