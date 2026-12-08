package io.github.gamesbyian.chunks

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The panel's I/O, so it can be tested without an engine or a document picker. */
internal interface LocalBlocklistPort {
    fun current(): LocalBlocklistProvenance?
    fun damaged(): Boolean
    fun review(uri: Uri): LocalPeerBlocklists.Review
    fun use(review: LocalPeerBlocklists.Review.Ready): LocalPeerBlocklists.Result
    fun remove(): LocalPeerBlocklists.Result
}

internal class EngineLocalBlocklistPort(private val context: android.content.Context) : LocalBlocklistPort {
    private val store get() = LocalBlocklistStore(context)
    override fun current() = store.read()?.second
    override fun damaged() = store.damaged()
    override fun review(uri: Uri): LocalPeerBlocklists.Review {
        val resolver = context.contentResolver
        val name = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) { null } ?: "Chosen file"
        val input = resolver.openInputStream(uri) ?: return LocalPeerBlocklists.Review.Refused("The file could not be opened.")
        return LocalPeerBlocklists.review(name, input, System.currentTimeMillis())
    }
    override fun use(review: LocalPeerBlocklists.Review.Ready) =
        LocalPeerBlocklists.use(LocalEngineHolder.current(), store, review)
    override fun remove() = LocalPeerBlocklists.remove(LocalEngineHolder.current(), store)
}

/**
 * Options → Privacy & network: an opt-in peer blocklist from a file the person chooses (F04.12). Chunks never
 * downloads or updates a list by itself; choosing a new file replaces the old one.
 */
@Composable
internal fun LocalPeerBlocklistOptions(
    portFactory: (android.content.Context) -> LocalBlocklistPort = ::EngineLocalBlocklistPort,
    /** Tests only: returns the chosen document instead of opening the system picker. */
    chooseForTest: (() -> Uri?)? = null
) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<LocalBlocklistProvenance?>(null) }
    var damaged by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<LocalPeerBlocklists.Review.Ready?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun reload() {
        val read = withContext(Dispatchers.IO) {
            try { port.current() to port.damaged() }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null to true }
        }
        current = read.first; damaged = read.second; loaded = true
    }
    LaunchedEffect(Unit) { reload() }
    fun run(work: () -> String) {
        busy = true
        scope.launch {
            message = withContext(Dispatchers.IO) {
                try { work() }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { "The change could not be made." }
            }
            reload()
            busy = false
        }
    }
    fun describe(result: LocalPeerBlocklists.Result, done: String, unconfirmed: String) = when (result) {
        LocalPeerBlocklists.Result.Applied -> done
        LocalPeerBlocklists.Result.SavedNotConfirmed -> unconfirmed
        is LocalPeerBlocklists.Result.Refused -> result.reason
    }
    fun picked(uri: Uri?) {
        if (uri == null) return
        busy = true; message = null; review = null
        scope.launch {
            val read = withContext(Dispatchers.IO) {
                try { port.review(uri) }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { LocalPeerBlocklists.Review.Refused("The file could not be read.") }
            }
            when (read) {
                is LocalPeerBlocklists.Review.Ready -> review = read
                is LocalPeerBlocklists.Review.Refused -> message = read.reason + " Nothing was changed."
            }
            busy = false
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), ::picked)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Peer blocklist", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        Text("Optional. Transfers on this device refuse peers whose address is in a list you choose (P2P, eMule DAT " +
            "or one range or address per line, also gzip). Chunks never downloads or updates a list by itself.",
            style = MaterialTheme.typography.bodySmall)
        val active = current
        if (loaded && active != null) {
            val summary = "Using ${active.name}: ${active.ranges} ranges" +
                (if (active.v4Addresses > 0) ", about ${active.v4Addresses} IPv4 addresses" else "") +
                ". Chosen ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(active.importedAtMillis))}. " +
                "SHA-256 ${active.sourceSha256.take(16)}…"
            Column(Modifier.testTag("$TAG.current")) {
                CopyableClientSettingValues(active, displayed = listOf(summary), complete = listOf(active.sourceSha256),
                    copyLabel = "Copy saved blocklist SHA-256", current = { !busy && !damaged && current === active })
            }
            OutlinedButton(onClick = { run { describe(port.remove(), "The blocklist is no longer used.",
                "The blocklist was forgotten, but the engine did not confirm it. It stops applying when the engine restarts.") } },
                enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.remove")) {
                Text("Stop using this blocklist")
            }
        } else if (loaded && damaged) {
            Text("The saved blocklist could not be read back intact, so it is not applied. Choose the file again or " +
                "stop using it.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { run { describe(port.remove(), "The damaged blocklist was removed.",
                "The damaged blocklist was removed.") } }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Remove the damaged blocklist") }
        }
        OutlinedButton(onClick = { message = null; chooseForTest?.let { picked(it()) } ?: picker.launch(arrayOf("*/*")) }, enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TAG)) {
            Text(if (active == null) "Choose a blocklist file…" else "Replace with another file…")
        }
        review?.let { ready ->
            val p = ready.provenance
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Use ${p.name}?", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Text("${p.ranges} ranges" + (if (p.v4Addresses > 0) ", about ${p.v4Addresses} IPv4 addresses" else "") +
                    " from ${p.lines} entries." +
                    (if (p.skippedLines > 0) " ${p.skippedLines} lines were not entries and are ignored." else "") +
                    (if (p.allowEntries > 0) " ${p.allowEntries} entries mark addresses as allowed and block nothing." else "") +
                    " Peers in these ranges are refused for every transfer on this device, and connected ones are " +
                    "disconnected." + (if (active != null) " This replaces ${active.name}." else ""),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$TAG.summary"))
                if (p.coversPrivate) Text("This list includes private or local network addresses, so peers on your " +
                    "own network may be refused too.", style = MaterialTheme.typography.bodyMedium,
                    color = ChunksColors.Yellow, modifier = Modifier.testTag("$TAG.private"))
                CopyableClientSettingValues(ready, displayed = listOf("SHA-256 ${p.sourceSha256.take(16)}…"),
                    complete = listOf(p.sourceSha256), copyLabel = "Copy reviewed blocklist SHA-256",
                    current = { !busy && review === ready })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        review = null
                        run { describe(port.use(ready), "${p.name} is now applied to transfers on this device.",
                            "${p.name} was saved, but the engine did not confirm it. It is applied the next time the engine starts.") }
                    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.use")) { Text("Use this blocklist") }
                    OutlinedButton(onClick = { review = null; message = "Nothing was changed." }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                }
            }
        }
        if (busy) Text("Working…", style = MaterialTheme.typography.bodySmall)
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.message")) }
    }
}

private const val TAG = "chunks.options.peer_blocklist"
