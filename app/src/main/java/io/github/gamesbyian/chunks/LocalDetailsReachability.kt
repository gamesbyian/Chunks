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
import io.github.gamesbyian.chunks.model.metainfoReviewLines
import io.github.gamesbyian.chunks.model.localReachabilityLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * F08.07 for a Local Device job: one read-only reachability read, only when the person asks, off the main thread.
 * It sends nothing to any peer or external server and changes nothing.
 */
@Composable
internal fun LocalDetailsReachability(
    infoHash: String, engine: () -> LocalDetailsPort?,
    readNetwork: (android.content.Context) -> LocalNetworkIdentity? = LocalNetworkIdentity::read
) {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var request by remember(infoHash) { mutableIntStateOf(0) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var facts by remember(infoHash) { mutableStateOf<LocalReachability?>(null) }
    var network by remember(infoHash) { mutableStateOf<LocalNetworkIdentity?>(null) }
    var problem by remember(infoHash) { mutableStateOf<String?>(null) }
    LaunchedEffect(infoHash, request) {
        if (request == 0) return@LaunchedEffect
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
        if (lines.isNotEmpty()) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

/**
 * F08.13 for a Local Device job: one read-only review of its .torrent definition, only when the person asks, off
 * the main thread. Tracker addresses are reduced to host names; nothing is shared, saved or changed.
 */
@Composable
internal fun LocalDetailsMetainfoReview(infoHash: String, engine: () -> LocalDetailsPort?) {
    var request by remember(infoHash) { mutableIntStateOf(0) }
    var reading by remember(infoHash) { mutableStateOf(false) }
    var review by remember(infoHash) { mutableStateOf<MetainfoReview?>(null) }
    LaunchedEffect(infoHash, request) {
        if (request == 0) return@LaunchedEffect
        reading = true
        review = withContext(Dispatchers.IO) {
            try { MetainfoReview.of(engine()?.metainfo(infoHash), infoHash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { MetainfoReview.NotAvailable }
        }
        reading = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { request++ }, enabled = !reading,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.DETAILS_LOCAL_METAINFO_REVIEW)) {
            Text(if (review == null) "Review .torrent definition" else "Review .torrent definition again")
        }
        val lines = if (reading) listOf("Reading this transfer's definition…") else review?.let(::metainfoReviewLines).orEmpty()
        if (lines.isNotEmpty()) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
