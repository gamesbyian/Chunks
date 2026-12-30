package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class DiagnosticReading(val request: Int, val lines: List<String>, val reviewed: Boolean)

/** One bounded read from the displayed connection. Only a successful current reading can be copied. */
@Composable
internal fun RemoteDetailDiagnostic(
    hash: String,
    client: TorrentClient,
    current: Boolean,
    copyOwner: DetailCopyOwner?,
    title: String,
    button: String,
    progress: String,
    unavailable: String,
    failed: String,
    copyLabel: String,
    tag: String?,
    repeatButton: String = button,
    read: suspend () -> List<String>?
) {
    var request by remember(hash, client, current) { mutableIntStateOf(0) }
    var observed by remember(hash, client, current) { mutableStateOf<DiagnosticReading?>(null) }
    val requested = request
    LaunchedEffect(hash, client, current, requested) {
        if (!current || requested == 0) return@LaunchedEffect
        observed = try {
            val lines = withContext(Dispatchers.IO) { read() }
            DiagnosticReading(requested, lines ?: listOf(unavailable), reviewed = lines != null)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            DiagnosticReading(requested, listOf("$failed ${RemoteProtocolConnect.explain(error)}"), reviewed = false)
        }
    }
    ReadWhenShown(hash, client, current, ready = current) { if (request == 0) request++ }
    val settled = observed
    val reading = requested != 0 && settled?.request != requested
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PartRead(title, if (settled?.reviewed == true) repeatButton else button, current && !reading, tag) { request++ }
        val lines = if (reading) listOf(progress) else settled?.lines.orEmpty()
        ReviewedDetailLines(lines, copyOwner.takeIf { current && !reading && settled?.reviewed == true }, requested, copyLabel) {
            request == requested && observed === settled
        }
    }
}
