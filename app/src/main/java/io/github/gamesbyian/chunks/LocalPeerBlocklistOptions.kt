package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.storage.openableDocumentName
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** The panel's I/O, so it can be tested without an engine or a document picker. */
internal interface LocalBlocklistPort {
    fun status(): LocalBlocklistStatus
    fun review(uri: Uri): LocalPeerBlocklists.Review
    fun use(review: LocalPeerBlocklists.Review.Ready): LocalPeerBlocklists.Result
    fun remove(): LocalPeerBlocklists.Result
}

internal class EngineLocalBlocklistPort(private val context: android.content.Context) : LocalBlocklistPort {
    private val store by lazy { LocalBlocklistStore(context) }
    override fun status() = store.status()
    override fun review(uri: Uri): LocalPeerBlocklists.Review {
        val resolver = context.contentResolver
        val name = try {
            resolver.openableDocumentName(uri)
        } catch (_: Exception) { null } ?: tr("local_peer_blocklist_options.chosen_file", "Chosen file")
        val input = resolver.openInputStream(uri) ?: return LocalPeerBlocklists.Review.Refused(tr("local_peer_blocklist_options.the_file_could_not_be_opened",
            "The file could not be opened."))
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
    var status by remember { mutableStateOf<LocalBlocklistStatus?>(null) }
    var review by remember { mutableStateOf<LocalPeerBlocklists.Review.Ready?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun reload() {
        status = withContext(Dispatchers.IO) {
            try { port.status() }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { LocalBlocklistStatus.Damaged }
        }
    }
    LaunchedEffect(Unit) { reload() }
    fun run(work: () -> String) {
        busy = true
        scope.launch {
            message = withContext(Dispatchers.IO) {
                try { work() }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { tr("common.the_change_could_not_be_made", "The change could not be made.") }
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
                catch (_: Exception) { LocalPeerBlocklists.Review.Refused(tr("common.the_file_could_not_be_read",
                    "The file could not be read.")) }
            }
            when (read) {
                is LocalPeerBlocklists.Review.Ready -> review = read
                is LocalPeerBlocklists.Review.Refused -> message = tr("local_peer_blocklist_options.nothing_was_changed",
                    "{reason} Nothing was changed.",
                    read.reason)
            }
            busy = false
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), ::picked)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.peer_blocklist", "Peer blocklist"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() })
        Text(tr("local_peer_blocklist_options.optional_transfers_on_this_device_refuse_peers",
            "Optional. Transfers on this device refuse peers whose address is in a list you choose (P2P, eMule DAT or one range or " +
            "address per line, also gzip). Chunks never downloads or updates a list by itself."),
            style = MaterialTheme.typography.bodySmall)
        val observed = status
        val active = (observed as? LocalBlocklistStatus.Saved)?.provenance
        if (active != null) {
            val summary = tr("local_peer_blocklist_options.using_ranges_chosen_sha_256",
                "Using {activeName}: {ranges} ranges{detail}. Chosen {mediumFormat}. SHA-256 {sourceSha256}…",
                active.name, active.ranges, (if (active.v4Addresses > 0) tr("local_peer_blocklist_options.about_ipv4_addresses",
                    ", about {v4Addresses} IPv4 addresses",
                    active.v4Addresses) else ""), DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(active.importedAtMillis)), active.sourceSha256.take(16))
            Column(Modifier.testTag("$TAG.current")) {
                CopyableClientSettingValues(active, displayed = listOf(summary), complete = listOf(active.sourceSha256),
                    copyLabel = tr("local_peer_blocklist_options.copy_saved_blocklist_sha_256", "Copy saved blocklist SHA-256"), current = { !busy && status === observed })
            }
            OutlinedButton(onClick = { run { describe(port.remove(), tr("local_peer_blocklist_options.the_blocklist_is_no_longer_used",
                "The blocklist is no longer used."),
                tr("local_peer_blocklist_options.the_blocklist_was_forgotten_but_the_engine",
                    "The blocklist was forgotten, but the engine did not confirm it. It stops applying when the engine restarts.")) } },
                enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$TAG.remove")) {
                Text(tr("local_peer_blocklist_options.stop_using_this_blocklist", "Stop using this blocklist"))
            }
        } else if (observed == LocalBlocklistStatus.Damaged) {
            Text(tr("local_peer_blocklist_options.the_saved_blocklist_could_not_be_read",
                "The saved blocklist could not be read back intact, so it is not applied. Choose the file again or stop using it."), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { run { describe(port.remove(), tr("local_peer_blocklist_options.the_damaged_blocklist_was_removed",
                "The damaged blocklist was removed."),
                tr("local_peer_blocklist_options.the_damaged_blocklist_was_removed", "The damaged blocklist was removed.")) } }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("local_peer_blocklist_options.remove_the_damaged_blocklist",
                    "Remove the damaged blocklist")) }
        }
        OutlinedButton(onClick = { message = null; chooseForTest?.let { picked(it()) } ?: picker.launch(arrayOf("*/*")) }, enabled = observed != null && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(TAG)) {
            Text(if (active == null) tr("local_peer_blocklist_options.choose_a_blocklist_file", "Choose a blocklist file…") else tr("local_peer_blocklist_options.replace_with_another_file",
                "Replace with another file…"))
        }
        review?.let { ready ->
            val p = ready.provenance
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("local_peer_blocklist_options.use", "Use {pName}?", p.name), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Text(tr("local_peer_blocklist_options.ranges_from_entries_peers_in_these_ranges",
                    "{ranges} ranges{detail} from {lines} entries.{detail2}{detail3} Peers in these ranges are refused for every " +
                    "transfer on this device, and connected ones are disconnected.{detail4}",
                    p.ranges, (if (p.v4Addresses > 0) tr("local_peer_blocklist_options.about_ipv4_addresses",
                    ", about {v4Addresses} IPv4 addresses",
                    p.v4Addresses) else ""), p.lines, (if (p.skippedLines > 0) tr("local_peer_blocklist_options.lines_were_not_entries_and_are_ignored",
                        " {skippedLines} lines were not entries and are ignored.",
                        p.skippedLines) else ""), (if (p.allowEntries > 0) tr("local_peer_blocklist_options.entries_mark_addresses_as_allowed_and_block",
                        " {allowEntries} entries mark addresses as allowed and block nothing.",
                        p.allowEntries) else ""), (if (active != null) tr("local_peer_blocklist_options.this_replaces",
                        " This replaces {activeName}.",
                        active.name) else "")),
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$TAG.summary"))
                if (p.coversPrivate) Text(tr("local_peer_blocklist_options.this_list_includes_private_or_local_network",
                    "This list includes private or local network addresses, so peers on your own network may be refused too."), style = MaterialTheme.typography.bodyMedium,
                    color = ChunksColors.Yellow, modifier = Modifier.testTag("$TAG.private"))
                CopyableClientSettingValues(ready, displayed = listOf("SHA-256 ${p.sourceSha256.take(16)}…"),
                    complete = listOf(p.sourceSha256), copyLabel = tr("local_peer_blocklist_options.copy_reviewed_blocklist_sha_256",
                        "Copy reviewed blocklist SHA-256"),
                    current = { !busy && review === ready })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        review = null
                        run { describe(port.use(ready), tr("local_peer_blocklist_options.is_now_applied_to_transfers_on_this",
                            "{pName} is now applied to transfers on this device.",
                            p.name),
                            tr("local_peer_blocklist_options.was_saved_but_the_engine_did_not",
                                "{pName} was saved, but the engine did not confirm it. It is applied the next time the engine starts.",
                                p.name)) }
                    }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$TAG.use")) { Text(tr("local_peer_blocklist_options.use_this_blocklist",
                        "Use this blocklist")) }
                    OutlinedButton(onClick = { review = null; message = tr("local_peer_blocklist_options.nothing_was_changed_2",
                        "Nothing was changed.") }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel", "Cancel")) }
                }
            }
        }
        if (busy) Text(tr("common.working", "Working…"), style = MaterialTheme.typography.bodySmall)
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.message")) }
    }
}

private const val TAG = "chunks.options.peer_blocklist"
