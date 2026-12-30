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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.storage.FolderDelivery
import io.github.gamesbyian.chunks.storage.SafFolderDelivery
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.ServerPlace
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.userauth.UserAuthException
import org.json.JSONObject

/**
 * Copies the files found in a server transfer's mapped folder to one new folder chosen on this device, or on an SFTP or
 * WebDAV server. It keeps the same saved record as a delivery, and the delivery engines do the writing and reading back. Every byte read from the
 * server has passed the torrent's piece check. A copy that was interrupted continues only from a new Find, so an old
 * check never authorizes a later read. A server sign-in stays in memory only.
 */
internal object RemoteFolderCopies {
    /** One found file and its checked bytes. [open] is asked again for every read. */
    class Item(val path: String, val size: Long, val unproven: Long, val open: (() -> Boolean) -> MediaByteSource)

    var copies by mutableStateOf<Map<String, LocalFolderDeliveries.Rule>>(emptyMap())
        private set
    val copied = mutableStateMapOf<String, Long>()
    private var loaded = false
    /** The running or waiting copy of each owner, by its rule's own ID, so an ended run cannot clear a newer one. */
    private class Run(val id: String, val settled: CompletableJob?)
    private val running = HashMap<String, Run>()

    /** The copies accepted for one Android job, completed after their final saved state. */
    class Batch {
        private val copies = mutableListOf<Job>()
        fun track(copy: Job) { copies += copy }
        suspend fun awaitSettled() = copies.joinAll()
    }
    /** An open sign-in to the server a copy goes to, by owner. */
    private class SignIn(val route: String, val sftp: SftpSession?, val dav: ServerPlace?) {
        fun live() = sftp?.live() != false
    }
    private val signIns = HashMap<String, SignIn>()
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
    @Synchronized internal fun restart() { signIns.keys.toList().forEach(::signOut); loaded = false; copies = emptyMap(); copied.clear() }

    val active: Int @Synchronized get() = running.size

    /** Whether a copy still needs this Android folder. Until the saved ones were read, yes. */
    fun usesTree(tree: String): Boolean = !loaded || copies.values.any { SafRoute.of(it.route)?.tree == tree }

    @Synchronized private fun save(context: Context, rule: LocalFolderDeliveries.Rule): Boolean {
        if (rule.phase == LocalFolderDeliveries.Phase.SENDING && running[rule.owner]?.id != rule.id) return false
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

    private fun signOut(owner: String) { signIns.remove(owner)?.sftp?.close() }

    /** Whether the server at [route] was already signed in to for this copy. */
    @Synchronized fun signedIn(owner: String, route: String) = signIns[owner]?.let { it.route == route && it.live() } == true

    private fun signIn(owner: String, route: String, password: String): Boolean {
        if (password.length !in 1..512) return false
        val place = SftpReadRoutes.place(route)
        val dav = if (place == null) LocalFolderDeliveries.DavRoute.of(route)?.place(password) ?: return false else null
        signOut(owner)
        signIns[owner] = SignIn(route, place?.let { LocalFolderDeliveries.open(it, password) }, dav)
        return true
    }

    fun start(context: Context, owner: String, hash: String, route: SafRoute, folder: String, items: List<Item>, standing: String? = null,
              plex: Boolean = false, wholeFrom: String? = null, allowed: () -> Boolean): Boolean =
        startTo(context, owner, hash, route.encode(), null, folder, items, standing, plex, wholeFrom, allowed = allowed)

    /**
     * Begins a copy, or continues the saved one. [allowed] is the mapped folder's own authority. A server [route] needs
     * its [password], or null when it is still signed in.
     */
    @Synchronized fun startTo(context: Context, owner: String, hash: String, route: String, password: String?, folder: String, items: List<Item>,
                            /** The [RemoteStandingCopies] rule that began it, if any. */ standing: String? = null, plex: Boolean = false,
                            /** The saved client, when [items] are every file of the transfer. A saved task may rely on that result. */
                            wholeFrom: String? = null,
                            batch: Batch? = null,
                            allowed: () -> Boolean): Boolean {
        val app = context.applicationContext
        load(app)
        if (owner in running || items.isEmpty() || !RemotePaths.safeSegment(folder) ||
            items.any { item -> item.path.split('/').any { !RemotePaths.safeSegment(it) } }) return false
        if (SafRoute.of(route) == null && !(if (password != null) signIn(owner, route, password) else signedIn(owner, route))) return false
        val before = copies[owner]?.takeIf { it.route == route && it.folder == folder }
        val rule = LocalFolderDeliveries.Rule(owner, hash, null, route, folder, unmetered = false, charging = false,
            phase = LocalFolderDeliveries.Phase.SENDING, state = before?.state ?: FolderDelivery.State(),
            standing = standing ?: before?.standing, plex = plex)
        val pending = Run(rule.id, batch?.let { Job() })
        running[owner] = pending
        if (!save(app, rule)) { running.remove(owner); return false }
        pending.settled?.let { batch?.track(it) }
        executor.execute { run(app, rule, pending, items, wholeFrom, standing, allowed) }
        return true
    }

    /**
     * Stops a copy. Its finished files stay, and it can continue later. The one being written stays in charge until
     * it has recorded what it did; a waiting one ends at once.
     */
    @Synchronized fun stop(context: Context, owner: String) {
        val pending = running[owner] ?: return
        if (pending.id == writing) { stopping = pending.id; return }
        running.remove(owner)
        try {
            copies[owner]?.takeIf { it.id == pending.id }?.let {
                save(context.applicationContext, it.copy(phase = LocalFolderDeliveries.Phase.RETRY, note = INTERRUPTED))
            }
        } finally {
            pending.settled?.complete()
        }
    }

    /** Forgets a copy and removes its unfinished private file. Finished files stay. A server may need its [password] for that. */
    @Synchronized fun forget(context: Context, owner: String, password: String? = null) {
        val app = context.applicationContext
        val rule = copies[owner] ?: return
        if (SafRoute.of(rule.route) == null) (password ?: rule.standing?.takeIf { !signedIn(owner, rule.route) }
            ?.let { RemoteStandingCopies.targetPassword(app, it) })?.let { signIn(owner, rule.route, it) }
        stop(app, owner)
        executor.execute {
            val left = rule.takeIf { copies[owner]?.id == rule.id }?.let { copies[owner] } ?: return@execute
            try {
                if (left.state.part != null || left.state.aside != null) writer(app, left, { true }) {}.discard(left.state)
                drop(app, owner)
            } catch (failure: Exception) {
                save(app, left.copy(phase = LocalFolderDeliveries.Phase.REVIEW, state = left.state.copy(part = null, partOf = null),
                    note = "The unfinished file ${left.state.part.orEmpty()} may still be there."))
            }
        }
    }

    @Synchronized private fun drop(app: Context, owner: String) {
        val route = copies[owner]?.route
        signOut(owner)
        file(app, owner).delete()
        copies = copies - owner
        route?.let { LocalFolderDeliveries.releaseTree(app, it) }
    }

    /** The delivery engine of the copy's folder or server. */
    private class Writer(val run: (List<FolderDelivery.Member>, FolderDelivery.State, (Long) -> Unit) -> FolderDelivery.State,
                         val discard: (FolderDelivery.State) -> Unit)

    private fun writer(app: Context, rule: LocalFolderDeliveries.Rule, current: () -> Boolean,
                       record: (FolderDelivery.State) -> Unit): Writer {
        SafRoute.of(rule.route)?.let { route ->
            return SafFolderDelivery(app.contentResolver, Uri.parse(route.tree), rule.folder, current, record).let { Writer(it::run, it::discard) }
        }
        val signIn = synchronized(this) { signIns[rule.owner]?.takeIf { it.route == rule.route } } ?: throw IOException("Not signed in")
        val live = { signIn.live() && current() }
        val place = SftpReadRoutes.place(rule.route)
        return if (place != null && signIn.sftp != null)
            SftpFolderDelivery({ signIn.sftp.connect(live) }, place.root, rule.folder, live, record).let { Writer(it::run, it::discard) }
        else LocalFolderDeliveries.writer(requireNotNull(signIn.dav), rule.folder, live, record).let { Writer(it.run, it.discard) }
    }

    private fun run(app: Context, begun: LocalFolderDeliveries.Rule, pending: Run, items: List<Item>, wholeFrom: String?,
                    /** The standing rule whose saved sign-in this uses; a person's own is never held against it. */ byRule: String?, allowed: () -> Boolean) {
        synchronized(this) { if (running[begun.owner] === pending) writing = pending.id else return }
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
                FolderDelivery.Member((names[item.path] ?: item.path).split('/'), item.size) { use ->
                    // One checked block at a time, however small the pieces a server is sent.
                    use(BufferedInputStream(Bytes(item.open(current)), 1 shl 20), "") }
            }
            if (byRule != null && RemoteStandingCopies.targetWasRefused(byRule)) throw WebDavDelivery.SignInRefused()
            writer(app, rule, current) { next ->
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
        } catch (conflict: FolderDelivery.Conflict) {
            settle(LocalFolderDeliveries.Phase.REVIEW, conflict.message ?: "The folder has different files.")
        } catch (_: UserAuthException) {
            refused(app, rule.owner, byRule)
            settle(LocalFolderDeliveries.Phase.RETRY, SIGN_IN_REFUSED)
        } catch (_: WebDavDelivery.SignInRefused) {
            refused(app, rule.owner, byRule)
            settle(LocalFolderDeliveries.Phase.RETRY, SIGN_IN_REFUSED)
        } catch (_: Exception) {
            settle(LocalFolderDeliveries.Phase.RETRY, if (!current()) INTERRUPTED else "The server or the folder could not be read or written.")
        } finally {
            try {
                copied.remove(begun.owner)
                synchronized(this) {
                    writing = null
                    stopping = null
                    running.remove(begun.owner)
                    if (rule.phase == LocalFolderDeliveries.Phase.DONE) signOut(begun.owner)
                    if (copies[begun.owner]?.id == begun.id) save(app, rule)
                }
            } finally {
                pending.settled?.complete()
            }
        }
    }

    private fun refused(app: Context, owner: String, byRule: String?) {
        synchronized(this) { signOut(owner) }
        // Its rule first, so no other copy can try the refused password meanwhile.
        byRule?.let { RemoteStandingCopies.targetRefused(app, it) }
    }

    internal const val INTERRUPTED = "Stopped before it finished."

    private const val SIGN_IN_REFUSED = "The server refused the sign-in."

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

/** Under the found files: copy them all to a new folder on this device or a server, or continue an earlier copy. */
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
    var server by remember(owner) { mutableStateOf<CopyServer?>(null) }
    var password by remember(owner) { mutableStateOf("") }
    fun begin(route: String, into: String, named: Boolean, typed: String?) { scope.launch {
        val picked = SafRoute.of(route)
        val started = withContext(Dispatchers.IO) {
            (picked == null || keepDeliveryFolder(app, picked)) && RemoteFolderCopies.startTo(app, owner, hash, route, typed, into, items, null, named, wholeFrom, allowed = allowed).also {
                if (!it) LocalFolderDeliveries.releaseTree(app, route)
            }
        }
        message = if (started) null else if (picked == null) "Check the server and sign-in. Nothing was written." else "The copy could not start. Nothing was written."
        if (started) { open = false; LocalEngineService.start(app) }
    } }
    Column(Modifier.fillMaxWidth().testTag(REMOTE_COPY_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (saved != null) RemoteFolderCopyStatus(saved, items.isNotEmpty()) { typed -> begin(saved.route, saved.folder, saved.plex, typed) }
        else if (items.isNotEmpty() && !open) OutlinedButton({ open = true }, button.testTag("$REMOTE_COPY_TAG.open")) {
            Text("Copy ${if (items.size == 1) "this file" else "these ${items.size} files"} to another folder…")
        } else if (items.isNotEmpty()) {
            Text("Copy to another folder", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text("Reads ${Units.bytes(items.sumOf { it.size })} from the remote client, checks it against the torrent, writes it to a new folder " +
                "and reads it back. Nothing on the client or in the folder is replaced. You can leave this screen while it runs.",
                style = MaterialTheme.typography.bodySmall)
            CopyTarget(server, chosen, password, { server = it }, { chosen = it }, { password = it })
            DeliveryField("New folder name", "remote_copy_folder", folder) { folder = it }
            DeliveryNames(plex, REMOTE_COPY_TAG, folder.trim(), roster) { plex = it }
            val route = server.let { if (it == null) chosen?.encode() else it.route() }
            ResponsiveActionGroup(maxColumns = 2) { place ->
                Button({ route?.let { val typed = password.takeIf { server != null }; password = ""; begin(it, folder.trim(), plex, typed) } }, place.testTag("$REMOTE_COPY_TAG.confirm"),
                    enabled = route != null && (server == null || password.isNotEmpty()) && RemotePaths.safeSegment(folder.trim()) && '/' !in folder) { Text("Copy now") }
                OutlinedButton({ open = false }, place) { Text("Not now") }
            }
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

/** The server typed in for a copy, without its password. */
internal data class CopyServer(val webDav: Boolean, val address: String = "", val user: String = "", val pin: String = "", val root: String = "") {
    fun route(): String? = if (!webDav) SftpReadPlace.of(address, user.trim(), pin.trim(), root.trim())?.let(SftpReadRoutes::encode)
        else LocalFolderDeliveries.DavRoute(address.trim(), user).takeIf { address.isNotBlank() && user.isNotEmpty() }?.encode()

    companion object {
        /** The last server of that kind a copy or delivery went to. */
        fun last(webDav: Boolean): CopyServer {
            val routes = (RemoteFolderCopies.copies.values + LocalFolderDeliveries.rules.values).map { it.route }
            return if (webDav) routes.firstNotNullOfOrNull { LocalFolderDeliveries.DavRoute.of(it) }?.let { CopyServer(true, it.folder, it.user) } ?: CopyServer(true)
            else routes.firstNotNullOfOrNull { SftpReadRoutes.place(it) }?.let {
                CopyServer(false, it.host + if (it.port == 22) "" else ":${it.port}", it.user, it.pin, it.root) } ?: CopyServer(false)
        }
    }
}

internal fun copyTargetLabel(route: String): String = SafRoute.of(route)?.label ?: SftpReadRoutes.place(route)?.let { "${it.label}${it.root}" }
    ?: LocalFolderDeliveries.DavRoute.of(route)?.folder?.trimEnd('/').orEmpty()

/** Where a copy goes: a folder picked on this device, or an existing folder on an SFTP, WebDAV or FTPS server. */
@Composable
internal fun CopyTarget(server: CopyServer?, chosen: SafRoute?, password: String, onServer: (CopyServer?) -> Unit, onChosen: (SafRoute) -> Unit,
                        onPassword: (String) -> Unit, /** For a standing rule, which keeps it. */ tag: String = REMOTE_COPY_TAG, kept: Boolean = false) {
    FilterChip(server == null, { onServer(null) }, { Text("Folder on this device") }, modifier = Modifier.testTag("$tag.device"))
    FilterChip(server?.webDav == false, { if (server?.webDav != false) onServer(CopyServer.last(false)) }, { Text("SFTP server") },
        modifier = Modifier.testTag("$tag.sftp"))
    FilterChip(server?.webDav == true, { if (server?.webDav != true) onServer(CopyServer.last(true)) }, { Text("WebDAV or FTPS server") },
        modifier = Modifier.testTag("$tag.webdav"))
    if (server == null) return ChooseDeliveryFolder(chosen, "$tag.choose") { onChosen(it) }
    Text("The files pass through this device on their way there. " +
        if (kept) "The password is encrypted on this device and kept until you stop these copies or turn off remembered sign-ins."
        else "The password stays in memory and is asked for again after a restart.",
        style = MaterialTheme.typography.bodySmall)
    if (server.webDav) DeliveryField(DAV_OR_FTPS, "copy_address", server.address) { onServer(server.copy(address = it.take(2048))) }
    else DeliveryField("Server or server:port", "copy_address", server.address) { onServer(server.copy(address = it)) }
    if (server.webDav) FtpsNote(server.address)
    if (server.webDav) HomeServiceAccess(server.address, HomeServices.Use.WEBDAV, enabled = true)
    DeliveryField(if (server.webDav) "Account" else "SFTP account", "copy_user", server.user) { onServer(server.copy(user = it.take(128))) }
    if (!server.webDav) {
        DeliveryField("Host fingerprint (SHA256:…)", "copy_pin", server.pin) { onServer(server.copy(pin = it)) }
        DeliveryField("Existing folder on the server", "copy_root", server.root) { onServer(server.copy(root = it)) }
    }
    DeliveryPassword(password, server.webDav) { onPassword(it.take(512)) }
}

@Composable
private fun RemoteFolderCopyStatus(copy: LocalFolderDeliveries.Rule, found: Boolean, again: (String?) -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val copying = copy.phase == LocalFolderDeliveries.Phase.SENDING
    val target = remember(copy.route) { copyTargetLabel(copy.route) }
    val onServer = remember(copy.route) { SafRoute.of(copy.route) == null }
    var password by remember(copy.owner) { mutableStateOf("") }
    fun typed() = password.takeIf { it.isNotEmpty() }.also { password = "" }
    Text("Copy to $target/${SafFolderDelivery.shown(copy.folder)}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
    Text(if (copying) "Copying" + (RemoteFolderCopies.copied[copy.owner]?.let { " · ${Units.bytes(it)} so far" } ?: "") else copy.note.orEmpty(),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (copy.phase == LocalFolderDeliveries.Phase.REVIEW) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (copying) OutlinedButton({ scope.launch(Dispatchers.IO) { RemoteStandingCopies.leave(app, copy.owner); RemoteFolderCopies.stop(app, copy.owner) } }, button.testTag("$REMOTE_COPY_TAG.stop")) { Text("Stop copying") }
    else {
        // Continuing, or removing an unfinished file, needs the server's password again after a restart.
        val asks = onServer && copy.phase != LocalFolderDeliveries.Phase.DONE && !RemoteFolderCopies.signedIn(copy.owner, copy.route)
        if (asks && (found || copy.state.part != null))
            DeliveryPassword(password, LocalFolderDeliveries.DavRoute.of(copy.route) != null) { password = it.take(512) }
        if (copy.phase != LocalFolderDeliveries.Phase.DONE) {
            if (found) OutlinedButton({ again(typed()) }, button.testTag("$REMOTE_COPY_TAG.again"), enabled = !asks || password.isNotEmpty()) { Text("Continue copying") }
            else Text("Find the files again to continue.", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton({ val key = typed(); scope.launch(Dispatchers.IO) { RemoteStandingCopies.leave(app, copy.owner); RemoteFolderCopies.forget(app, copy.owner, key) } }, button.testTag("$REMOTE_COPY_TAG.forget")) {
            Text(if (copy.phase == LocalFolderDeliveries.Phase.DONE) "Clear this result" else "End this copy")
        }
    }
}
