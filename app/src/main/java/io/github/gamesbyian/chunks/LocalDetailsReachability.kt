package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import io.github.gamesbyian.chunks.model.webSeedReviewLine
import io.github.gamesbyian.chunks.model.localReachabilityLines
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * F08.07 for a Local Device job: one read-only reachability read, only when the person asks, off the main thread.
 * It sends nothing to any peer or external server and changes nothing.
 */
@Composable
internal fun LocalDetailsReachability(
    infoHash: String, engine: () -> LocalDetailsPort?,
    readNetwork: (android.content.Context) -> LocalNetworkIdentity? = LocalNetworkIdentity::read,
    copyOwner: DetailCopyOwner? = null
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
            try { engine()?.reachability(infoHash) }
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
        problem = if (read == null) "Incoming connections could not be read. The local engine may not be running." else null
        observedRequest = requested
        reading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { request++ }, enabled = !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_REACHABILITY)) {
            Text(if (facts == null) "Check incoming connections" else "Check incoming connections again")
        }
        val lines = when {
            reading -> listOf("Reading this device's connections…")
            problem != null -> listOf(problem!!)
            else -> facts?.let { f -> localReachabilityLines(f).let { lines ->
                lines.dropLast(1) + localNetworkLines(network, f.listenPort) + lines.last() } }.orEmpty()
        }
        val reviewed = facts != null && !reading && requested == observedRequest
        ReviewedDetailLines(lines, if (reviewed) copyOwner else null, requested, "Copy connection check") {
            request == requested && observedRequest == requested && !reading && facts != null
        }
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
    magnetAction: (android.content.Context, String, Boolean) -> Unit = ::offerIdentityMagnet,
    copyOwner: DetailCopyOwner? = null
) = MetainfoReviewSection(infoHash, read = { engine()?.metainfo(infoHash) }, enabled = true,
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
    magnetAction: (android.content.Context, String, Boolean) -> Unit = ::offerIdentityMagnet,
    unavailableMessage: String? = null,
    copyOwner: DetailCopyOwner? = null,
    offerIdentityShare: Boolean = true
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val latestOwner by rememberUpdatedState(copyOwner)
    val latestEnabled by rememberUpdatedState(enabled)
    var request by remember(infoHash) { mutableIntStateOf(0) }
    var observedRequest by remember(infoHash) { mutableIntStateOf(0) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var review by remember(infoHash) { mutableStateOf<MetainfoReview?>(null) }
    var sharing by remember(infoHash) { mutableStateOf(false) }
    var confirmFull by remember(infoHash) { mutableStateOf(false) }
    var shareLines by remember(infoHash) { mutableStateOf<List<String>>(emptyList()) }
    var problem by remember(infoHash) { mutableStateOf<String?>(null) }
    val requested = request
    fun currentReview(expected: MetainfoReview.Reviewed): Boolean = latestEnabled && request == requested &&
        observedRequest == requested && review === expected &&
        (copyOwner == null || (latestOwner?.generation == copyOwner.generation && latestOwner?.current?.invoke() == true))
    suspend fun share(filename: String, bytes: ByteArray, current: () -> Boolean): Boolean {
        if (!current()) return false
        if (shareCopy != null) {
            shareCopy(context, filename, bytes)
            return true
        }
        return shareReviewedPrivateDocument(context, filename, { bytes.takeIf { current() } }) { uri ->
            check(current())
            io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare.openChooser(context, uri, "application/x-bittorrent", ".torrent file")
        }
    }
    LaunchedEffect(infoHash, requested) {
        if (requested == 0) return@LaunchedEffect
        reading = true
        confirmFull = false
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
        problem = failure?.let { "The .torrent definition could not be read: $it" }
        observedRequest = requested
        reading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { request++ }, enabled = enabled && !reading && !sharing,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(reviewTag)) {
            Text(if (review == null) "Review .torrent definition" else "Review .torrent definition again")
        }
        val lines = when {
            reading -> listOf("Reading this transfer's definition…")
            problem != null -> listOf(problem!!)
            review == MetainfoReview.NotAvailable && unavailableMessage != null -> listOf(unavailableMessage)
            else -> review?.let(::metainfoReviewLines).orEmpty()
        }
        val reviewed = enabled && review is MetainfoReview.Reviewed && !reading && requested == observedRequest
        ReviewedDetailLines(lines, if (reviewed) copyOwner else null, requested, "Copy definition summary") {
            request == requested && observedRequest == requested && !reading && review is MetainfoReview.Reviewed
        }
        if (shareTag != null && !reading && review is MetainfoReview.Reviewed) {
            val exactReview = review as MetainfoReview.Reviewed
            Text("A shared copy keeps the name, every file name and size, and the info hash. It leaves out every " +
                "tracker and Web Seed address.", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = {
                if (!currentReview(exactReview)) return@OutlinedButton
                sharing = true
                shareLines = listOf("Preparing a copy without trackers…")
                scope.launch {
                    shareLines = try {
                        val copy = withContext(Dispatchers.IO) { MetainfoShareCopy.of(read(), infoHash) }
                        when (copy) {
                            is MetainfoShareCopy.Ready -> {
                                if (share(MetainfoShareCopy.filename(copy.preview), copy.bytes) { currentReview(exactReview) })
                                    metainfoShareCopyLines(copy) else listOf("The transfer review expired. Read its definition again.")
                            }
                            MetainfoShareCopy.NotAvailable -> listOf("No complete definition is held for this transfer " +
                                "now, so nothing was shared.")
                            MetainfoShareCopy.Unsupported -> listOf("This definition could not be copied without " +
                                "trackers here, so nothing was shared.")
                            MetainfoShareCopy.IdentityMismatch -> listOf("The definition read back did not match this " +
                                "transfer's info hash, so nothing was shared.")
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        shareLines = listOf("Sharing was interrupted. No external document was changed.")
                        throw cancel
                    } catch (failure: Exception) {
                        listOf("Could not prepare the copy: ${failure.message ?: "private export unavailable"}. " +
                            "No external document was changed.")
                    } finally { sharing = false }
                }
            }, enabled = enabled && !sharing,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(shareTag)) {
                Text("Share copy without trackers")
            }
            val reviewed = exactReview.preview
            // The original tracker and Web Seed entries require a separate confirmation and a fresh exact read.
            if (reviewed.trackerCount > 0 || reviewed.webSeedFieldsPresent) {
                if (!confirmFull) OutlinedButton(onClick = { confirmFull = true }, enabled = enabled && !sharing,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$shareTag.full")) {
                    Text(if (reviewed.trackerCount > 0) "Share with trackers…" else "Share with Web Seeds…")
                } else {
                    if (reviewed.trackerCount > 0) Text("The full .torrent includes ${reviewed.trackerCount} tracker " +
                        (if (reviewed.trackerCount == 1) "address" else "addresses") + " on " +
                        reviewed.trackerHosts.take(MetainfoReview.MAX_HOSTS_SHOWN).joinToString(", ") + ". " +
                        (if (reviewed.isPrivate) "This is a private transfer: its tracker addresses usually contain your " +
                            "personal passkey, and anyone who gets the file can use your account. " else
                            "A tracker address can contain a personal passkey; anyone who gets the file can use it. ") +
                        "Share it only with someone you trust.", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (reviewed.webSeedFieldsPresent) Text("The full file includes the Web Seed addresses and any access tokens they contain. " +
                        webSeedReviewLine(reviewed), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error)
                    Text("The export removes client resume settings. Other original metadata stays in the definition.")
                    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(onClick = {
                            if (!currentReview(exactReview)) return@OutlinedButton
                            confirmFull = false
                            sharing = true
                            shareLines = listOf("Reading this transfer's definition again…")
                            scope.launch {
                                shareLines = try {
                                    val (fresh, bytes) = withContext(Dispatchers.IO) {
                                        val raw = read()
                                        val checked = MetainfoReview.of(raw, infoHash)
                                        val copy = if (checked is MetainfoReview.Reviewed &&
                                            checked.completeDefinitionSha256 == exactReview.completeDefinitionSha256)
                                            TorrentMetainfoReader.withoutClientResume(requireNotNull(raw)) else null
                                        checked to copy
                                    }
                                    when (fresh) {
                                        is MetainfoReview.Reviewed -> {
                                            if (fresh.completeDefinitionSha256 != exactReview.completeDefinitionSha256) {
                                                if (currentReview(exactReview)) review = null
                                                listOf("The complete definition changed. Review it again before sharing.")
                                            }
                                            else if (share("chunks-${fresh.preview.infoHashV1.lowercase()}.torrent", requireNotNull(bytes)) {
                                                currentReview(exactReview)
                                            }) listOf("Prepared the exact reviewed full .torrent with its existing info hash (${fresh.preview.infoHashV1}).")
                                            else listOf("The transfer review expired. Read its definition again.")
                                        }
                                        MetainfoReview.IdentityMismatch -> listOf("The definition read back did not match this " +
                                            "transfer's info hash, so nothing was shared.")
                                        else -> listOf("No complete definition is held for this transfer now, so nothing was shared.")
                                    }
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    shareLines = listOf("Sharing was interrupted. No external document was changed.")
                                    throw cancel
                                } catch (failure: Exception) {
                                    listOf("Could not prepare the file. No external document was changed.")
                                } finally { sharing = false }
                            }
                        }, enabled = enabled && !sharing,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("$shareTag.full_confirm")) {
                            Text(if (reviewed.trackerCount > 0) "Share including trackers" else "Share including Web Seeds")
                        }
                        OutlinedButton(onClick = { confirmFull = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                    }
                }
            }
            // TRANSFER-SHARING phase 1: a magnet from the reviewed exact identity, never with a tracker address.
            if (offerIdentityShare && reviewed.infoHashV1.equals(infoHash, ignoreCase = true))
                TransferMagnetShareSection(reviewed.infoHashV1, reviewed.name, reviewed.isPrivate,
                    enabled = enabled && !sharing, tag = shareTag, magnetAction = magnetAction,
                    onDone = { shareLines = listOf(it) })
            if (offerIdentityShare && copyOwner != null && currentReview(exactReview)) {
                androidx.compose.runtime.key(requested, copyOwner.generation) {
                    SelectiveMagnetReview(exactReview, copyOwner, read) { currentReview(exactReview) && !sharing }
                }
            }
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
    magnetAction: (android.content.Context, String, Boolean) -> Unit = ::offerIdentityMagnet,
    onDone: ((String) -> Unit)? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val magnet = io.github.gamesbyian.chunks.model.TorrentIdentityHandoff.prepare(infoHash, name) ?: return
    var done by remember(infoHash) { mutableStateOf<String?>(null) }
    fun report(text: String) { if (onDone != null) onDone(text) else done = text }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("A magnet link holds only the info hash and the name. It has no tracker address or passkey, so " +
            "the receiving app finds the files and peers itself." + when (isPrivate) {
                true -> " This is a private transfer: without its tracker, a magnet link usually finds no peers."
                null -> " For a private transfer, a magnet link without its tracker usually finds no peers."
                false -> ""
            }, style = MaterialTheme.typography.bodyMedium)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(onClick = {
                magnetAction(context, magnet, false)
                report("Opened Android sharing for a magnet link without trackers. Nothing was added, started or changed.")
            }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag.magnet")) {
                Text("Share magnet link")
            }
            OutlinedButton(onClick = {
                magnetAction(context, magnet, true)
                report("Copied a magnet link without trackers. Nothing was added, started or changed.")
            }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag.copy_magnet")) {
                Text("Copy magnet link")
            }
        }
        done?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

/** Hands a trackerless identity magnet to Android's share sheet, or copies it. Sends nothing by itself. */
internal fun offerIdentityMagnet(context: android.content.Context, magnet: String, copy: Boolean) {
    if (copy) {
        (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .setPrimaryClip(android.content.ClipData.newPlainText("Magnet link", magnet))
    } else {
        context.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
            .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, magnet), "Share magnet link")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
