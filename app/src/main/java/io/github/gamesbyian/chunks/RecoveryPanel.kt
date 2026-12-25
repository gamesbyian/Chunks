package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Reads and writes the one document the person picked. */
internal object RecoveryDocument {
    fun read(resolver: ContentResolver, uri: Uri): ByteArray {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("Not a document")
        val out = ByteArrayOutputStream()
        (resolver.openInputStream(uri) ?: throw IOException("No document")).use { input ->
            val buffer = ByteArray(8192)
            while (out.size() <= RecoveryFile.MAX_BYTES) { val n = input.read(buffer); if (n < 0) break; out.write(buffer, 0, n) }
        }
        return out.toByteArray()
    }

    /** Android may hand over a file that exists already, so one with anything in it is never written to. */
    fun write(resolver: ContentResolver, uri: Uri, bytes: ByteArray): String? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return "That place cannot be used. Nothing was written."
        val empty = try { (resolver.openInputStream(uri) ?: throw IOException()).use { it.read() < 0 } } catch (_: Exception) { false }
        if (!empty) return "That file already has something in it, or could not be checked. Nothing was written. Choose a new name."
        return try {
            (resolver.openOutputStream(uri, "w") ?: throw IOException()).use { it.write(bytes) }
            if (read(resolver, uri).contentEquals(bytes)) null else throw IOException()
        } catch (_: Exception) { "The recovery file could not be written completely. Delete it and try again." }
    }
}

private class Row(val key: Any, val title: String, val detail: String)

private fun RecoveryFile.Client.row() = Row(this, label, "${PortableSetup.clientName(kind)} · ${PortableSetup.address(credentials.endpoint)}" +
    (if (certificate != null) " · with its certificate choice" else ""))
private fun RecoveryFile.Server.row() = Row(this, serverRouteLabel(route).orEmpty(), if (SftpReadRoutes.isSftp(route)) "SFTP" else "WebDAV")
private fun RecoveryFile.Source.row() = Row(this, label, (if (kind == FeedSubscription.Kind.FEED) "Feed" else "Indexer") + " · $host")

@Composable
private fun Choices(title: String, rows: List<Row>, chosen: Set<Any>, enabled: Boolean, blocked: (Any) -> Boolean = { false },
                    extra: @Composable (Any) -> Unit = {}, change: (Set<Any>) -> Unit) {
    if (rows.isEmpty()) return
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    rows.forEach { row ->
        val open = enabled && !blocked(row.key)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(row.key in chosen, enabled = open, role = Role.Checkbox) {
            change(if (it) chosen + row.key else chosen - row.key) },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Checkbox(row.key in chosen, null, enabled = open)
            Column(Modifier.weight(1f)) {
                Text(row.title)
                Text(row.detail, style = MaterialTheme.typography.bodySmall)
            }
        }
        extra(row.key)
    }
}

private fun RecoveryFile.Contents.only(chosen: Set<Any>) =
    RecoveryFile.Contents(clients.filter { it in chosen }, servers.filter { it in chosen }, sources.filter { it in chosen })

/** F10.13: one encrypted file with chosen sign-ins, made and opened only on request. */
@Composable
internal fun RecoveryPanel(enabled: Boolean, onRestored: suspend () -> Unit) {
    var making by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    val wide = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(Modifier.fillMaxWidth().testTag(RECOVERY_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Move your sign-ins to another device", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text("A recovery file holds sign-ins you choose, encrypted with a passphrase. Chunks makes one only when you ask.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton({ making = !making; restoring = false }, wide.testTag("$RECOVERY_TAG.make"), enabled = enabled || making) {
            Text(if (making) "Close" else "Make a recovery file…") }
        if (making) MakeRecovery(enabled)
        OutlinedButton({ restoring = !restoring; making = false }, wide.testTag("$RECOVERY_TAG.restore"), enabled = enabled || restoring) {
            Text(if (restoring) "Close" else "Restore from a recovery file…") }
        if (restoring) RestoreRecovery(enabled, onRestored)
    }
}

@Composable
private fun MakeRecovery(enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gate = rememberSensitiveActionGate(null)
    val signIns = remember { RecoverySignIns(context.applicationContext) }
    val available by produceState<RecoverySignIns.Available?>(null) { value = withContext(Dispatchers.IO) { signIns.available() } }
    var chosen by remember { mutableStateOf<Set<Any>>(emptySet()) }
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sealed by remember { mutableStateOf<ByteArray?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = sealed
        sealed = null
        if (uri == null || bytes == null) { busy = false; message = if (uri == null) "No recovery file was made." else "Chunks was closed meanwhile, so the new file is empty. Delete it and try again." }
        else scope.launch {
            message = withContext(Dispatchers.IO) { RecoveryDocument.write(context.contentResolver, uri, bytes) }
                ?: "Recovery file saved and read back. Keep the passphrase somewhere safe, apart from the file."
            busy = false
        }
    }
    val found = available
    if (found == null) { Text("Reading your saved sign-ins…"); return }
    if (found.contents.isEmpty) Text("There is no saved sign-in here that can go into a recovery file.")
    else {
        fun edit(next: Set<Any>) { chosen = next; message = null }
        Choices("Clients", found.contents.clients.map { it.row() }, chosen, !busy, change = ::edit)
        Choices("SFTP and WebDAV folders", found.contents.servers.map { it.row() }, chosen, !busy, change = ::edit)
        Choices("Discover sources, with their keys", found.contents.sources.map { it.row() }, chosen, !busy, change = ::edit)
    }
    if (found.omitted > 0) Text("${found.omitted} more cannot go in: the sign-in is a web cookie, the address is not plain HTTPS, " +
        "or it cannot be read here.", style = MaterialTheme.typography.bodySmall)
    if (!found.contents.isEmpty) {
        Text("Anyone with the file and the passphrase can use these sign-ins. Chunks does not keep the passphrase: if you lose it, the file is " +
            "lost too. If a copy gets out, change the passwords on the servers. That is the only way to end its access.",
            style = MaterialTheme.typography.bodySmall)
        SecurePasswordInput(first, { first = it.take(RecoveryFile.MAX_PASSPHRASE + 1); message = null },
            Modifier.fillMaxWidth().testTag("$RECOVERY_TAG.first"), !busy, "New passphrase, 12 characters or more")
        SecurePasswordInput(second, { second = it.take(RecoveryFile.MAX_PASSPHRASE + 1); message = null },
            Modifier.fillMaxWidth().testTag("$RECOVERY_TAG.second"), !busy, "The same passphrase again")
        val problem = RecoveryFile.passphraseProblem(first, second)
        if (first.isNotEmpty() && problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
        Button({
            gate("Make a recovery file") {
                if (!busy) {
                    val contents = found.contents.only(chosen)
                    val passphrase = first
                    first = ""; second = ""
                    busy = true
                    message = "Encrypting…"
                    scope.launch {
                        try {
                            sealed = withContext(Dispatchers.Default) { RecoveryFile.seal(contents, passphrase) }
                            message = null
                            picker.launch(RecoveryFile.FILE_NAME)
                        } catch (cancel: CancellationException) { throw cancel } catch (error: Exception) {
                            sealed = null
                            busy = false
                            message = (error as? RecoveryFile.Refused)?.message ?: "The recovery file could not be made. Nothing was saved."
                        }
                    }
                }
            }
        }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$RECOVERY_TAG.save"), enabled = enabled && !busy && chosen.isNotEmpty() && problem == null) {
            Text("Encrypt ${chosen.size} and choose where to save") }
    }
    Announced(message)
}

@Composable
private fun Announced(message: String?) {
    message?.let { Text(it, Modifier.testTag("$RECOVERY_TAG.message").semantics { liveRegion = LiveRegionMode.Polite }) }
}

/** An opened file, only while Chunks stays in front. */
private class Opened(val contents: RecoveryFile.Contents, val revision: Int)

@Composable
private fun RestoreRecovery(enabled: Boolean, onRestored: suspend () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gate = rememberSensitiveActionGate(null)
    var file by remember { mutableStateOf<ByteArray?>(null) }
    var passphrase by remember { mutableStateOf("") }
    var opened by remember { mutableStateOf<Opened?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val wide = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val picker = rememberLauncherForActivityResult(remember { object : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    } }) { uri ->
        if (uri != null) scope.launch {
            val bytes = try { withContext(Dispatchers.IO) { RecoveryDocument.read(context.contentResolver, uri) } }
                catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            message = if (bytes == null) "The file could not be read." else RecoveryFile.problem(bytes)
            file = bytes.takeIf { message == null }
        }
    }
    val revision = TransferPrivacyRuntime.lifecycleRevision
    LaunchedEffect(revision) {
        if (opened != null && opened?.revision != revision) {
            opened = null
            message = "The recovery file was closed because Chunks left the screen. Open it again to restore more."
        }
    }
    val current = opened?.takeIf { it.revision == revision }
    if (current != null) {
        RecoveryReview(current.contents, enabled, onRestored)
        return
    }
    OutlinedButton({ message = null; picker.launch(arrayOf("*/*")) }, wide.testTag("$RECOVERY_TAG.pick"), enabled = enabled && !busy) {
        Text(if (file == null) "Choose the file" else "Choose another file") }
    file?.let { bytes ->
        SecurePasswordInput(passphrase, { passphrase = it.take(RecoveryFile.MAX_PASSPHRASE); message = null },
            Modifier.fillMaxWidth().testTag("$RECOVERY_TAG.passphrase"), !busy, "Passphrase of this file")
        Button({
            gate("Open a recovery file") {
                if (!busy) {
                    val typed = passphrase
                    passphrase = ""
                    busy = true
                    message = "Opening…"
                    scope.launch {
                        try {
                            val contents = withContext(Dispatchers.Default) { RecoveryFile.open(bytes, typed) }
                            opened = Opened(contents, TransferPrivacyRuntime.lifecycleRevision)
                            message = null
                        } catch (refused: RecoveryFile.Refused) { message = refused.message } finally { busy = false }
                    }
                }
            }
        }, wide.testTag("$RECOVERY_TAG.open"), enabled = enabled && !busy && passphrase.isNotEmpty()) { Text("Open") }
    }
    Announced(message)
}

@Composable
internal fun RecoveryReview(contents: RecoveryFile.Contents, enabled: Boolean, onRestored: suspend () -> Unit,
                            signIns: RecoverySignIns = LocalContext.current.applicationContext.let { remember { RecoverySignIns(it) } }) {
    val scope = rememberCoroutineScope()
    var chosen by remember { mutableStateOf<Set<Any>>(emptySet()) }
    var notes by remember { mutableStateOf<Map<Any, String>>(emptyMap()) }
    var here by remember { mutableStateOf<Set<Any>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(contents) {
        val saved = HashSet<Any>()
        val found = HashMap<Any, String>()
        withContext(Dispatchers.IO) {
            contents.clients.forEach { when (signIns.conflict(it)) {
                RecoverySignIns.Conflict.SAVED -> saved += it
                RecoverySignIns.Conflict.SAME_ADDRESS -> found[it] = "Another sign-in for this address is saved here. Restoring adds this one beside it."
                RecoverySignIns.Conflict.NONE -> Unit
            } }
            saved.addAll(contents.servers.filter(signIns::saved))
            saved.addAll(contents.sources.filter(signIns::saved))
        }
        saved.forEach { found[it] = RecoverySignIns.ALREADY }
        notes = found
        here = saved
    }
    val done = here ?: return Text("Comparing with this device…")
    val extra: @Composable (Any) -> Unit = { key ->
        if (key is RecoveryFile.Server) LocalFolderDeliveries.DavRoute.of(key.route)?.let { HomeServiceAccess(it.folder, HomeServices.Use.WEBDAV, !busy) }
        if (key is RecoveryFile.Source) HomeServiceAccess(key.url, HomeServices.Use.SOURCES, !busy)
        notes[key]?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    Text("Nothing is chosen yet. Each client and folder you choose is signed in to before it is saved on this device.", style = MaterialTheme.typography.bodySmall)
    Choices("Clients", contents.clients.map { it.row() }, chosen, enabled && !busy, { it in done }, extra) { chosen = it }
    Choices("SFTP and WebDAV folders", contents.servers.map { it.row() }, chosen, enabled && !busy, { it in done }, extra) { chosen = it }
    Choices("Discover sources, with their keys", contents.sources.map { it.row() }, chosen, enabled && !busy, { it in done }, extra) { chosen = it }
    Button({
        val picked = contents.only(chosen)
        val all: List<Any> = picked.clients + picked.servers + picked.sources
        busy = true
        scope.launch {
            var saved = 0
            try {
                all.forEachIndexed { i, item ->
                    progress = "Restoring ${i + 1} of ${all.size}…"
                    val outcome = when (item) {
                        is RecoveryFile.Client -> signIns.restore(item)
                        is RecoveryFile.Server -> signIns.restore(item)
                        else -> withContext(Dispatchers.IO) { signIns.restore(item as RecoveryFile.Source) }
                    }
                    notes = notes + (item to outcome.text)
                    chosen = chosen - item
                    if (outcome.saved) { saved++; here = here.orEmpty() + item }
                }
                progress = "$saved of ${all.size} restored."
            } finally {
                busy = false
                // What was saved before the screen closed must show too.
                if (saved > 0) withContext(NonCancellable) { onRestored() }
            }
        }
    }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$RECOVERY_TAG.apply"), enabled = enabled && !busy && chosen.isNotEmpty()) {
        Text("Sign in and restore ${chosen.size}") }
    Announced(progress)
}

/** In a form for an SFTP or WebDAV folder: fills in a sign-in that came from a recovery file. Nothing connects or is saved by it. */
@Composable
internal fun RestoredServerChoice(webDav: Boolean, enabled: Boolean, onFill: (RecoveryFile.Server) -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val gate = rememberSensitiveActionGate(null)
    var changes by remember { mutableStateOf(0) }
    val saved by produceState(emptyList<RecoveryFile.Server>(), changes) { value = withContext(Dispatchers.IO) { RestoredServerSignIns(app).list().orEmpty() } }
    saved.filter { SftpReadRoutes.isSftp(it.route) != webDav }.forEach { server ->
        val label = serverRouteLabel(server.route) ?: return@forEach
        OutlinedButton({ gate("Use a restored sign-in") { onFill(server) } }, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled) {
            Text("Fill in restored $label") }
        OutlinedButton({ scope.launch { withContext(Dispatchers.IO) { RestoredServerSignIns(app).forget(server.route) }; changes++ } },
            Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled) { Text("Forget restored $label") }
    }
}

internal const val RECOVERY_TAG = "chunks.connections.recovery"
