package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.storage.SafFolderDelivery
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Copies the files found in a server transfer's mapped folder to one new folder chosen on this device. It keeps the
 * same saved record as a delivery, and [SafFolderDelivery] does the writing and reading back. Every byte read from the
 * server has passed the torrent's piece check. A copy that was interrupted continues only from a new Find, so an old
 * check never authorizes a later read.
 */
internal object RemoteFolderCopies {
    /** One found file and its checked bytes. [open] is asked again for every read. */
    class Item(val path: String, val size: Long, val unproven: Long, val open: (() -> Boolean) -> MediaByteSource)

    var copies by mutableStateOf<Map<String, LocalFolderDeliveries.Rule>>(emptyMap())
        private set
    val copied = mutableStateMapOf<String, Long>()
    private var loaded = false
    /** The running or waiting copy of each owner, by its rule's own ID, so an ended run cannot clear a newer one. */
    private val running = HashMap<String, String>()
    private var writing: String? = null
    private var stopping: String? = null
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "remote-folder-copy").apply { isDaemon = true } }

    fun owner(clientId: String, hash: String) = sha256("remote-folder-copy-v1:$clientId:${hash.lowercase()}".toByteArray())

    private fun directory(context: Context) = File(context.noBackupFilesDir, "remote-folder-copies")
    private fun file(context: Context, owner: String) = AtomicFile(File(directory(context), "$owner.json"))

    @Synchronized fun load(context: Context) {
        if (loaded) return
        loaded = true
        copies = directory(context).listFiles().orEmpty().filter { it.name.endsWith(".json") }.mapNotNull { stored ->
            runCatching { LocalFolderDeliveries.decode(JSONObject(String(AtomicFile(stored).readFully(), Charsets.UTF_8))) }.getOrNull()
                ?.takeIf { it.owner == stored.name.removeSuffix(".json") }
                ?.let { if (it.phase == LocalFolderDeliveries.Phase.SENDING) it.copy(phase = LocalFolderDeliveries.Phase.RETRY, note = INTERRUPTED) else it }
        }.associateBy { it.owner }
    }

    @androidx.annotation.VisibleForTesting
    @Synchronized internal fun restart() { loaded = false; copies = emptyMap(); copied.clear() }

    val active: Int @Synchronized get() = running.size

    /** Whether a copy still needs this Android folder. Until the saved ones were read, yes. */
    fun usesTree(tree: String): Boolean = !loaded || copies.values.any { SafRoute.of(it.route)?.tree == tree }

    @Synchronized private fun save(context: Context, rule: LocalFolderDeliveries.Rule): Boolean {
        if (rule.phase == LocalFolderDeliveries.Phase.SENDING && running[rule.owner] != rule.id) return false
        directory(context).mkdirs()
        val target = file(context, rule.owner)
        val output = try { target.startWrite() } catch (_: IOException) { return false }
        try {
            output.write(LocalFolderDeliveries.encode(rule).toString().toByteArray(Charsets.UTF_8))
            target.finishWrite(output)
        } catch (_: IOException) {
            target.failWrite(output)
            return false
        }
        copies = copies + (rule.owner to rule)
        return true
    }

    /** Begins a copy, or continues the saved one. [allowed] is the mapped folder's own authority. */
    @Synchronized fun start(context: Context, owner: String, hash: String, route: SafRoute, folder: String, items: List<Item>,
                            /** The [RemoteStandingCopies] rule that began it, if any. */ standing: String? = null, plex: Boolean = false,
                            /** The saved client, when [items] are every file of the transfer. A saved task may rely on that result. */
                            wholeFrom: String? = null,
                            allowed: () -> Boolean): Boolean {
        val app = context.applicationContext
        load(app)
        if (owner in running || items.isEmpty() || !RemotePaths.safeSegment(folder) ||
            items.any { item -> item.path.split('/').any { !RemotePaths.safeSegment(it) } }) return false
        val before = copies[owner]?.takeIf { it.route == route.encode() && it.folder == folder }
        val rule = LocalFolderDeliveries.Rule(owner, hash, null, route.encode(), folder, unmetered = false, charging = false,
            phase = LocalFolderDeliveries.Phase.SENDING, state = before?.state ?: SftpFolderDelivery.State(),
            standing = standing ?: before?.standing, plex = plex)
        running[owner] = rule.id
        if (!save(app, rule)) { running.remove(owner); return false }
        executor.execute { run(app, rule, items, wholeFrom, allowed) }
        return true
    }

    /**
     * Stops a copy. Its finished files stay, and it can continue later. The one being written stays in charge until
     * it has recorded what it did; a waiting one ends at once.
     */
    @Synchronized fun stop(context: Context, owner: String) {
        val id = running[owner] ?: return
        if (id == writing) { stopping = id; return }
        running.remove(owner)
        copies[owner]?.takeIf { it.id == id }?.let {
            save(context.applicationContext, it.copy(phase = LocalFolderDeliveries.Phase.RETRY, note = INTERRUPTED)) }
    }

    /** Forgets a copy and removes its unfinished private file. Finished files stay. */
    @Synchronized fun forget(context: Context, owner: String) {
        val app = context.applicationContext
        val rule = copies[owner] ?: return
        stop(app, owner)
        executor.execute {
            val left = rule.takeIf { copies[owner]?.id == rule.id }?.let { copies[owner] } ?: return@execute
            try {
                val route = SafRoute.of(left.route)
                if (route != null && (left.state.part != null || left.state.aside != null))
                    SafFolderDelivery(app.contentResolver, Uri.parse(route.tree), left.folder, { true }) {}.discard(left.state)
                drop(app, owner)
            } catch (failure: Exception) {
                save(app, left.copy(phase = LocalFolderDeliveries.Phase.REVIEW, state = left.state.copy(part = null, partOf = null),
                    note = "The unfinished file ${left.state.part.orEmpty()} may still be there."))
            }
        }
    }

    @Synchronized private fun drop(app: Context, owner: String) {
        val route = copies[owner]?.route
        file(app, owner).delete()
        copies = copies - owner
        route?.let { LocalFolderDeliveries.releaseTree(app, it) }
    }

    private fun run(app: Context, begun: LocalFolderDeliveries.Rule, items: List<Item>, wholeFrom: String?, allowed: () -> Boolean) {
        synchronized(this) { if (running[begun.owner] == begun.id) writing = begun.id else return }
        var rule = begun
        // Asked for every block; the mapped folder's rule is read from storage, so at most once a second.
        var checked: Long? = null
        val permitted = {
            val now = System.nanoTime()
            if (checked?.let { now - it < 1_000_000_000L } == true) true else allowed().also { checked = if (it) now else null }
        }
        val current = { synchronized(this) { stopping != begun.id } && permitted() }
        fun settle(phase: LocalFolderDeliveries.Phase, note: String) { rule = rule.copy(phase = phase, note = note) }
        try {
            val names = if (rule.plex) PlexDeliveryNames.changes(items.map { it.path }, rule.folder) else emptyMap()
            val members = items.map { item ->
                SftpFolderDelivery.Member((names[item.path] ?: item.path).split('/'), item.size) { use -> use(Bytes(item.open(current)), "") }
            }
            val route = requireNotNull(SafRoute.of(rule.route))
            SafFolderDelivery(app.contentResolver, Uri.parse(route.tree), rule.folder, current) { next ->
                rule = rule.copy(state = next)
                if (!save(app, rule)) throw IOException("Copy ended")
            }.run(members, rule.state) { bytes ->
                if (bytes - (copied[rule.owner] ?: -1L) !in 0L until (1L shl 20)) copied[rule.owner] = bytes
            }
            val unproven = items.sumOf { it.unproven }
            settle(LocalFolderDeliveries.Phase.DONE, "${items.size} files, ${Units.bytes(items.sumOf { it.size })}, copied and read back." +
                if (unproven > 0) " ${Units.bytes(unproven)} of them could not be checked against the torrent." else "")
            if (unproven == 0L && wholeFrom != null) TransferActionLog.finished(wholeFrom, rule.hash, TransferActionKind.DELIVER,
                TransferActionResult.VERIFIED, if (rule.standing != null) TransferActionOrigin.DELIVERY else null)
        } catch (conflict: SftpFolderDelivery.Conflict) {
            settle(LocalFolderDeliveries.Phase.REVIEW, conflict.message ?: "The folder has different files.")
        } catch (_: Exception) {
            settle(LocalFolderDeliveries.Phase.RETRY, if (!current()) INTERRUPTED else "The server or the folder could not be read or written.")
        } finally {
            copied.remove(begun.owner)
            synchronized(this) {
                writing = null
                stopping = null
                running.remove(begun.owner)
                if (copies[begun.owner]?.id == begun.id) save(app, rule)
            }
        }
    }

    internal const val INTERRUPTED = "Stopped before it finished."

    private class Bytes(private val source: MediaByteSource) : InputStream() {
        private var position = 0L
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        /** What a continued copy already has is not read from the server again. */
        override fun skip(count: Long): Long = count.coerceIn(0, source.size - position).also { position += it }
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= source.size) return -1
            val block = source.read(position, length)
            if (block.isEmpty()) throw IOException("Short server file")
            block.copyInto(target, offset)
            position += block.size
            return block.size
        }
    }
}

internal const val REMOTE_COPY_TAG = "chunks.details.remote_folder_copy"

/** Under the found files: copy them all to a new folder on this device, or continue an earlier copy. */
@Composable
internal fun RemoteFolderCopyPanel(owner: String, hash: String, name: String, items: List<RemoteFolderCopies.Item>,
                                   wholeFrom: String? = null, allowed: () -> Boolean) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) {
        LocalFolderDeliveries.load(app); StandingFolderDeliveries.load(app); RemoteFolderCopies.load(app); RemoteStandingCopies.load(app) } }
    val saved = RemoteFolderCopies.copies[owner]
    var open by remember(owner) { mutableStateOf(false) }
    var chosen by remember(owner) { mutableStateOf<SafRoute?>(null) }
    var folder by remember(owner) { mutableStateOf(name.filter { it != '/' && it != '\\' && it.code >= 32 && it.code != 127 }.take(200)) }
    var plex by remember(owner) { mutableStateOf(false) }
    val roster = remember(items) { { items.map { it.path } } }
    var message by remember(owner) { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun begin(route: SafRoute, into: String, named: Boolean) { scope.launch {
        val started = withContext(Dispatchers.IO) {
            keepDeliveryFolder(app, route) && RemoteFolderCopies.start(app, owner, hash, route, into, items, plex = named, wholeFrom = wholeFrom, allowed = allowed).also {
                if (!it) LocalFolderDeliveries.releaseTree(app, route.encode())
            }
        }
        message = if (started) null else "The copy could not start. Nothing was written."
        if (started) { open = false; LocalEngineService.start(app) }
    } }
    Column(Modifier.fillMaxWidth().testTag(REMOTE_COPY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (saved != null) RemoteFolderCopyStatus(saved, items.isNotEmpty()) { SafRoute.of(saved.route)?.let { begin(it, saved.folder, saved.plex) } }
        else if (items.isNotEmpty() && !open) OutlinedButton({ open = true }, button.testTag("$REMOTE_COPY_TAG.open")) {
            Text("Copy ${if (items.size == 1) "this file" else "these ${items.size} files"} to a folder here…")
        } else if (items.isNotEmpty()) {
            Text("Copy to a folder here", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("Reads ${Units.bytes(items.sumOf { it.size })} from the remote client, checks it against the torrent, writes it to a new folder " +
                "and reads it back. Nothing on the client or in the folder is replaced. You can leave this screen while it runs.",
                style = MaterialTheme.typography.bodySmall)
            ChooseDeliveryFolder(chosen, "$REMOTE_COPY_TAG.choose") { chosen = it }
            DeliveryField("New folder name", "remote_copy_folder", folder) { folder = it }
            DeliveryNames(plex, REMOTE_COPY_TAG, folder.trim(), roster) { plex = it }
            Button({ chosen?.let { begin(it, folder.trim(), plex) } }, button.testTag("$REMOTE_COPY_TAG.confirm"),
                enabled = chosen != null && RemotePaths.safeSegment(folder.trim()) && '/' !in folder) { Text("Copy now") }
            OutlinedButton({ open = false }, button) { Text("Not now") }
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun RemoteFolderCopyStatus(copy: LocalFolderDeliveries.Rule, found: Boolean, again: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val copying = copy.phase == LocalFolderDeliveries.Phase.SENDING
    val target = remember(copy.route) { SafRoute.of(copy.route)?.label.orEmpty() }
    Text("Copy to $target/${SafFolderDelivery.shown(copy.folder)}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(if (copying) "Copying" + (RemoteFolderCopies.copied[copy.owner]?.let { " · ${Units.bytes(it)} so far" } ?: "") else copy.note.orEmpty(),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (copy.phase == LocalFolderDeliveries.Phase.REVIEW) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (copying) OutlinedButton({ scope.launch(Dispatchers.IO) { RemoteStandingCopies.leave(app, copy.owner); RemoteFolderCopies.stop(app, copy.owner) } }, button.testTag("$REMOTE_COPY_TAG.stop")) { Text("Stop copying") }
    else {
        if (copy.phase != LocalFolderDeliveries.Phase.DONE) {
            if (found) OutlinedButton(again, button.testTag("$REMOTE_COPY_TAG.again")) { Text("Continue copying") }
            else Text("Find the files again to continue.", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton({ scope.launch(Dispatchers.IO) { RemoteStandingCopies.leave(app, copy.owner); RemoteFolderCopies.forget(app, copy.owner) } }, button.testTag("$REMOTE_COPY_TAG.forget")) {
            Text(if (copy.phase == LocalFolderDeliveries.Phase.DONE) "Clear this result" else "End this copy")
        }
    }
}
