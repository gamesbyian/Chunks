package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Base64
import androidx.compose.runtime.mutableStateMapOf
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.storage.FolderDelivery
import io.github.gamesbyian.chunks.storage.SafFolderDelivery
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavFolderDelivery
import io.github.gamesbyian.chunks.storage.FtpsClient
import io.github.gamesbyian.chunks.storage.FtpsFolderDelivery
import io.github.gamesbyian.chunks.storage.FtpsPlace
import io.github.gamesbyian.chunks.storage.ServerPlace
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import net.schmizz.sshj.userauth.UserAuthException
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Deliver when finished" (O094/O116): one confirmed rule per Local transfer. Once every wanted file is complete,
 * its verified bytes go to one new folder on an SFTP, WebDAV or FTPS server or in a folder chosen on this device, continue after interruptions and restarts, and are read
 * back in full. The transfer and its files on this device never change.
 */
internal object LocalFolderDeliveries {
    enum class Phase(val label: String) {
        WAITING("Waiting for the download to finish"), SENDING("Delivering"), RETRY("Will try again"),
        SIGN_IN("Enter the password to continue"), DONE("Delivered and read back"), REVIEW("Needs review"),
        ENDING("Removing the unfinished file")
    }

    /** Which of a transfer's wanted files are sent, by file name ending only. */
    enum class Files(val label: String, private val endings: Set<String>?) {
        ALL("All wanted files", null),
        VIDEO("Only videos and subtitles", PlexNameAnalyzer.videoExtensions + PlexNameAnalyzer.subtitleExtensions),
        MUSIC("Only music", setOf("mp3", "flac", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "aif", "aiff", "alac", "ape", "wv", "wma", "dsf", "dff"));

        fun takes(path: String) = endings == null || path.substringAfterLast('/').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in endings
    }

    data class Rule(
        val owner: String, val hash: String, val added: Long?, val route: String, val folder: String, val unmetered: Boolean, val charging: Boolean,
        val phase: Phase = Phase.WAITING, val state: FolderDelivery.State = FolderDelivery.State(),
        val note: String? = null, val attempts: Int = 0,
        /** One confirmation. A late step of a forgotten delivery can never write over a new one. */
        val id: String = java.util.UUID.randomUUID().toString(),
        /** The [StandingFolderDeliveries] rule that set this up, if any. */
        val standing: String? = null,
        val files: Files = Files.ALL,
        /** The transfer's wanted bytes when it was last delivered. */
        val wanted: Long? = null,
        /** Copies get [PlexDeliveryNames]. */
        val plex: Boolean = false
    ) {
        val unfinished get() = phase != Phase.DONE && phase != Phase.REVIEW && phase != Phase.ENDING
        /** The same native Add, wherever its files have been moved since. */
        fun owns(row: LocalTransferStatus) = row.seedingIdentity() == owner && row.addedAtEpochMillis == added
    }

    /** A WebDAV or FTPS rule's server, saved in [Rule.route] beside SFTP's own `sftp:` addresses. The address tells which. */
    data class DavRoute(val folder: String, val user: String) {
        fun encode() = "webdav:" + JSONObject().put("folder", folder).put("user", user)
        val ftps get() = folder.trimStart().startsWith("ftps:")
        fun place(password: String): ServerPlace? = if (ftps) FtpsPlace.review(folder, user, password) else WebDavPlace.review(folder, user, password)

        companion object {
            fun of(route: String): DavRoute? = runCatching {
                require(route.startsWith("webdav:"))
                val json = JSONObject(route.removePrefix("webdav:"))
                DavRoute(json.getString("folder"), json.getString("user"))
            }.getOrNull()
        }
    }

    private val davSessions = HashMap<String, ServerPlace>()
    @androidx.annotation.VisibleForTesting
    internal var dav: () -> WebDavDelivery = { WebDavDelivery() }
    @androidx.annotation.VisibleForTesting
    internal var ftps: (FtpsPlace) -> FtpsClient = { FtpsClient(it) }

    /** What writes to one folder on a WebDAV or FTPS server. */
    internal class ServerWriter(val run: (List<FolderDelivery.Member>, FolderDelivery.State, (Long) -> Unit) -> FolderDelivery.State,
                                val discard: (FolderDelivery.State) -> Unit)

    internal fun writer(place: ServerPlace, folder: String, current: () -> Boolean, record: (FolderDelivery.State) -> Unit) = when (place) {
        is WebDavPlace -> WebDavFolderDelivery(dav(), place, folder, current, record).let { ServerWriter(it::run, it::discard) }
        is FtpsPlace -> FtpsFolderDelivery({ ftps(place) }, place.root, folder, current, record).let { ServerWriter(it::run, it::discard) }
    }

    val rules = mutableStateMapOf<String, Rule>()
    /** Bytes settled in the current run, by owner. */
    val sent = mutableStateMapOf<String, Long>()
    private val sessions = HashMap<String, SftpSession>()
    private val retryAt = HashMap<String, Long>()
    /** Ready, but waiting for a phone condition. */
    private val held = HashSet<String>()
    @Volatile private var loaded = false

    /** Whether a delivery or standing rule still needs access to this Android folder. Until both were read, yes. */
    internal fun usesTree(tree: String): Boolean = !loaded || StandingFolderDeliveries.usesTree(tree) || RemoteFolderCopies.usesTree(tree) ||
        RemoteStandingCopies.usesTree(tree) ||
        rules.values.any { SafRoute.of(it.route)?.tree == tree }
    @androidx.annotation.VisibleForTesting
    internal var keys: SealingKeys = AndroidKeystoreSealingKeys("chunks_folder_delivery_v1")
    @androidx.annotation.VisibleForTesting
    internal var open: (io.github.gamesbyian.chunks.storage.SftpReadPlace, String) -> SftpSession = { place, password -> SftpSession(place, password) }

    private fun folder(context: Context) = File(context.noBackupFilesDir, "folder-deliveries")
    private fun file(context: Context, owner: String) =
        AtomicFile(File(folder(context).apply { mkdirs() }, sha256(owner.toByteArray()) + ".json"))

    /** Off main. An unreadable record is kept on disk and never acted on. */
    @Synchronized fun load(context: Context) {
        if (loaded) return
        loaded = true
        folder(context).listFiles().orEmpty().filter { it.name.endsWith(".json") }.forEach { stored ->
            runCatching { decode(JSONObject(String(AtomicFile(stored).readFully(), Charsets.UTF_8))) }.getOrNull()?.let {
                rules[it.owner] = when (it.phase) {
                    Phase.SENDING -> it.copy(phase = Phase.RETRY)
                    Phase.ENDING -> it.copy(phase = Phase.REVIEW, note = NOT_REMOVED)
                    else -> it
                }
            }
        }
    }

    /** As after a process restart: only what was saved remains. */
    @androidx.annotation.VisibleForTesting
    @Synchronized internal fun restart() {
        sessions.values.forEach { it.close() }
        sessions.clear()
        davSessions.clear()
        retryAt.clear()
        held.clear()
        rules.clear()
        sent.clear()
        loaded = false
    }

    @Synchronized fun confirm(context: Context, rule: Rule, password: String, keepPassword: Boolean): Boolean {
        load(context)
        val place = SftpReadRoutes.place(rule.route)
        val davPlace = DavRoute.of(rule.route)?.place(password)
        val chosen = SafRoute.of(rule.route) != null
        if (place == null && davPlace == null && !chosen) return false
        if (rules[rule.owner]?.let { it.unfinished || it.phase == Phase.ENDING } == true || !chosen && password.length !in 1..512 || !RemotePaths.safeSegment(rule.folder) ||
            '/' in rule.folder) return false
        if (!chosen && keepPassword && !SavedPassword(context).keep(rule.owner, rule.id, password)) return false
        if (chosen || !keepPassword) SavedPassword(context).forget(rule.owner)
        save(context, rule)
        sessions.remove(rule.owner)?.close()
        davSessions.remove(rule.owner)
        if (place != null) sessions[rule.owner] = open(place, password)
        if (davPlace != null) davSessions[rule.owner] = davPlace
        retryAt.remove(rule.owner)
        return true
    }

    /** One new download covered by a standing rule. Nothing connects until its files are complete. */
    @Synchronized internal fun arm(context: Context, rule: Rule, password: String): Boolean {
        load(context)
        if (rules[rule.owner]?.let { it.unfinished || it.phase == Phase.ENDING } == true || !RemotePaths.safeSegment(rule.folder) ||
            '/' in rule.folder || SafRoute.of(rule.route) == null && !SavedPassword(context).keep(rule.owner, rule.id, password)) return false
        save(context, rule)
        return true
    }

    private fun standingOwner(id: String) = "standing:$id"
    @Synchronized internal fun keepStanding(context: Context, id: String, password: String): Boolean {
        if (password.length !in 1..512 || !SavedPassword(context).keep(standingOwner(id), id, password)) return false
        rules.values.filter { it.standing == id && it.unfinished }.forEach { rule ->
            sessions.remove(rule.owner)?.close()
            davSessions.remove(rule.owner)
            if (SavedPassword(context).keep(rule.owner, rule.id, password) && rule.phase == Phase.SIGN_IN) again(context, rule.owner)
        }
        return true
    }
    @Synchronized internal fun standingPassword(context: Context, id: String) = SavedPassword(context).read(standingOwner(id), id)

    /** The server refused this password once. No other delivery tries it again. */
    @Synchronized internal fun forgetStanding(context: Context, id: String) {
        SavedPassword(context).forget(standingOwner(id))
        rules.values.filter { it.standing == id && it.unfinished }.forEach { rule ->
            sessions.remove(rule.owner)?.close()
            davSessions.remove(rule.owner)
            SavedPassword(context).forget(rule.owner)
        }
    }

    /** A changed standing rule's phone conditions also hold for the downloads it already set up. */
    @Synchronized internal fun standingConditions(context: Context, standing: StandingFolderDeliveries.Standing) {
        rules.values.filter { it.standing == standing.id && it.unfinished &&
            (it.unmetered != standing.unmetered || it.charging != standing.charging) }.forEach {
            save(context, it.copy(unmetered = standing.unmetered, charging = standing.charging,
                note = if (it.phase == Phase.WAITING) null else it.note))
        }
    }

    /** Ends what a removed standing rule set up but did not begin. One already on the server finishes. */
    @Synchronized internal fun endStanding(context: Context, id: String) {
        SavedPassword(context).forget(standingOwner(id))
        rules.values.filter { it.standing == id && it.unfinished && it.phase != Phase.SENDING && it.state == FolderDelivery.State() }
            .forEach { forget(context, it.owner) }
    }

    @Synchronized fun signIn(context: Context, owner: String, password: String): Boolean {
        val rule = rules[owner]?.takeIf { it.unfinished } ?: return false
        if (password.length !in 1..512) return false
        val place = SftpReadRoutes.place(rule.route)
        if (place != null) sessions.put(owner, open(place, password))?.close()
        else davSessions[owner] = DavRoute.of(rule.route)?.place(password) ?: return false
        again(context, owner)
        return true
    }

    @Synchronized fun again(context: Context, owner: String) {
        val rule = rules[owner]?.takeIf { it.phase != Phase.DONE && it.phase != Phase.SENDING && it.phase != Phase.ENDING } ?: return
        retryAt.remove(owner)
        save(context, rule.copy(phase = Phase.WAITING, note = null, attempts = 0))
    }

    /**
     * Allows [chosen] files on the server to be replaced, each only while it is still the exact file in [presented].
     * False when the delivery is no longer the one reviewed.
     */
    @Synchronized fun replace(context: Context, owner: String, id: String, presented: Map<String, FolderDelivery.Held>,
                              chosen: Set<String>): Boolean {
        val rule = rules[owner]?.takeIf { it.id == id && it.phase == Phase.REVIEW && it.state.held == presented } ?: return false
        if (chosen.isEmpty() || !presented.keys.containsAll(chosen)) return false
        retryAt.remove(owner)
        save(context, rule.copy(phase = Phase.WAITING, note = null, attempts = 0, state = rule.state.copy(replace = chosen)))
        return true
    }

    /**
     * Brings an already delivered folder up to date: every wanted file is read back again, newly wanted or missing
     * ones are sent, and nothing there is replaced. A new confirmation, because the password was erased.
     */
    @Synchronized fun update(context: Context, owner: String, password: String, keepPassword: Boolean): Boolean {
        val rule = rules[owner]?.takeIf { it.phase == Phase.DONE } ?: return false
        return confirm(context, rule.copy(phase = Phase.WAITING, state = rule.state.copy(verified = emptySet()),
            note = null, attempts = 0, id = java.util.UUID.randomUUID().toString()), password, keepPassword)
    }

    /** The same for a standing rule, whose saved password it uses. Nothing connects until the files are complete. */
    @Synchronized internal fun rearm(context: Context, owner: String, password: String): Boolean {
        val rule = rules[owner]?.takeIf { it.phase == Phase.DONE && it.standing != null } ?: return false
        return arm(context, rule.copy(phase = Phase.WAITING, state = rule.state.copy(verified = emptySet()),
            note = null, attempts = 0, id = java.util.UUID.randomUUID().toString()), password)
    }

    /** Ends the rule and its password. Files already on the server stay there. */
    @Synchronized fun forget(context: Context, owner: String) {
        // The record goes first, so an interruption here can never bring an ended delivery back.
        file(context, owner).delete()
        SavedPassword(context).forget(owner)
        sessions.remove(owner)?.close()
        davSessions.remove(owner)
        retryAt.remove(owner)
        held.remove(owner)
        sent.remove(owner)
        rules.remove(owner)?.let { releaseTree(context, it.route) }
    }

    /** Gives an Android folder back once nothing uses it. */
    internal fun releaseTree(context: Context, route: String) {
        val tree = SafRoute.of(route)?.tree ?: return
        if (usesTree(tree)) return
        try {
            context.contentResolver.releasePersistableUriPermission(android.net.Uri.parse(tree),
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Android already took the access back.
        }
        AndroidTreeReadGrants.releaseUnused(context, android.net.Uri.parse(tree))
    }

    /**
     * Stops a delivery for good and hands its unfinished private file over for removal. The sign-in is the current
     * or saved one, or [password]. Null when there is no such file or no sign-in, with nothing changed.
     */
    @Synchronized internal fun beginEnding(context: Context, owner: String, password: String?): Rule? {
        val rule = rules[owner]?.takeIf { it.phase != Phase.DONE && it.phase != Phase.ENDING && it.state.part != null } ?: return null
        if (password != null) {
            if (password.length !in 1..512) return null
            val place = SftpReadRoutes.place(rule.route)
            if (place != null) sessions.put(owner, open(place, password))?.close()
            else davSessions[owner] = DavRoute.of(rule.route)?.place(password) ?: return null
        } else if (SafRoute.of(rule.route) == null && session(context, rule) == null && davSession(context, rule) == null) return null
        // A new id stops a step that is still running. Its last saved state names every file it can have started.
        val ending = rule.copy(phase = Phase.ENDING, note = null, id = java.util.UUID.randomUUID().toString())
        save(context, ending)
        return ending
    }

    const val NOT_REMOVED = "The unfinished file may still be there."

    /** Remembered sign-ins were turned off. Unfinished deliveries ask for the password again. */
    @Synchronized fun forgetPasswords(context: Context): Boolean = SavedPassword(context).clear()

    @Synchronized internal fun update(context: Context, rule: Rule): Boolean {
        val saved = rules[rule.owner]?.takeIf { it.id == rule.id } ?: return false
        // Phone conditions change only in [standingConditions], never back through a step that began earlier.
        save(context, rule.copy(unmetered = saved.unmetered, charging = saved.charging))
        return true
    }

    @Synchronized internal fun session(context: Context, rule: Rule): SftpSession? {
        sessions[rule.owner]?.takeIf { it.live() }?.let { return it }
        // A changed SFTP routing choice ends the old session; the saved password opens one on the new route.
        sessions.remove(rule.owner)?.close()
        val password = SavedPassword(context).read(rule.owner, rule.id) ?: return null
        return SftpReadRoutes.place(rule.route)?.let { open(it, password) }?.also { sessions[rule.owner] = it }
    }

    @Synchronized internal fun davSession(context: Context, rule: Rule): ServerPlace? =
        davSessions[rule.owner] ?: SavedPassword(context).read(rule.owner, rule.id)?.let { DavRoute.of(rule.route)?.place(it) }
            ?.also { davSessions[rule.owner] = it }

    /** Only for the rule that just ended: a newer confirmation keeps its own sign-in. */
    @Synchronized internal fun finished(context: Context, rule: Rule) {
        val owner = rule.owner
        if (rules[owner]?.id != rule.id) return
        sessions.remove(owner)?.close()
        davSessions.remove(owner)
        SavedPassword(context).forget(owner)
        sent.remove(owner)
    }

    @Synchronized internal fun due(owner: String, now: Long) = (retryAt[owner] ?: 0L) <= now
    /** When the next automatic try is due on the clock people read, or null when none is planned. */
    @Synchronized internal fun nextTry(owner: String): Long? = retryAt[owner]?.let {
        System.currentTimeMillis() + it - SystemClock.elapsedRealtime() }
    @Synchronized internal fun later(owner: String, at: Long) { retryAt[owner] = at }
    @Synchronized internal fun hold(owner: String, waiting: Boolean) { if (waiting) held += owner else held -= owner }
    @Synchronized internal fun isHeld(owner: String) = owner in held

    private fun save(context: Context, rule: Rule) {
        val target = file(context, rule.owner)
        val output = target.startWrite()
        try {
            output.write(encode(rule).toString().toByteArray(Charsets.UTF_8))
            target.finishWrite(output)
        } catch (failure: IOException) {
            target.failWrite(output)
            throw failure
        }
        rules[rule.owner] = rule
    }

    internal fun encode(rule: Rule): JSONObject = JSONObject().put("v", 1).put("owner", rule.owner).put("hash", rule.hash)
        .put("id", rule.id).put("standing", rule.standing ?: JSONObject.NULL).put("files", rule.files.name).put("added", rule.added ?: JSONObject.NULL).put("route", rule.route)
        .put("folder", rule.folder).put("unmetered", rule.unmetered).put("charging", rule.charging)
        .put("phase", rule.phase.name).put("note", rule.note ?: JSONObject.NULL).put("attempts", rule.attempts)
        .put("remote", rule.state.folder.name).put("part", rule.state.part ?: JSONObject.NULL)
        .put("partOf", rule.state.partOf ?: JSONObject.NULL)
        .put("appends", rule.state.appends).put("pieces", rule.state.pieces)
        .put("joining", rule.state.joining)
        .put("held", JSONObject().apply { rule.state.held.forEach { (key, file) ->
            put(key, JSONObject().put("size", file.size).put("sha256", file.sha256)) } })
        .put("replace", JSONArray(rule.state.replace)).put("aside", rule.state.aside ?: JSONObject.NULL)
        .put("asideOf", rule.state.asideOf ?: JSONObject.NULL)
        .put("sent", JSONObject(rule.state.sent as Map<*, *>)).put("verified", JSONArray(rule.state.verified))
        .put("partHeld", rule.state.partHeld?.let { JSONObject().put("size", it.size).put("sha256", it.sha256) } ?: JSONObject.NULL)
        .put("restarts", rule.state.restarts)
        .put("wanted", rule.wanted ?: JSONObject.NULL).put("plex", rule.plex)

    internal fun decode(json: JSONObject): Rule {
        require(json.getInt("v") == 1)
        fun text(name: String) = if (json.isNull(name)) null else json.getString(name)
        val sent = json.getJSONObject("sent")
        val verified = json.getJSONArray("verified")
        val held = json.optJSONObject("held") ?: JSONObject()
        val replace = json.optJSONArray("replace") ?: JSONArray()
        return Rule(json.getString("owner"), json.getString("hash"),
            if (json.isNull("added")) null else json.getLong("added"), json.getString("route"), json.getString("folder"),
            json.getBoolean("unmetered"), json.getBoolean("charging"), Phase.valueOf(json.getString("phase")),
            FolderDelivery.State(FolderDelivery.Folder.valueOf(json.getString("remote")), text("part"),
                if (json.has("partOf")) text("partOf") else null, sent.keys().asSequence().associateWith(sent::getString),
                (0 until verified.length()).map(verified::getString).toSet(), json.optBoolean("appends"), json.optBoolean("pieces"), json.optBoolean("joining"),
                held.keys().asSequence().associateWith { key ->
                    held.getJSONObject(key).let { FolderDelivery.Held(it.getLong("size"), it.getString("sha256")) } },
                (0 until replace.length()).map(replace::getString).toSet(),
                if (json.has("aside")) text("aside") else null, if (json.has("asideOf")) text("asideOf") else null,
                json.optJSONObject("partHeld")?.let { FolderDelivery.Held(it.getLong("size"), it.getString("sha256")) }, json.optBoolean("restarts")),
            text("note"), json.getInt("attempts"), json.getString("id"), if (json.has("standing")) text("standing") else null,
            Files.valueOf(json.optString("files", Files.ALL.name)), if (json.isNull("wanted")) null else json.getLong("wanted"),
            json.optBoolean("plex"))
    }

    /** Kept only when asked, only until its delivery ends, and only readable for the exact confirmed rule. */
    private class SavedPassword(context: Context) {
        private val prefs = context.getSharedPreferences("folder_delivery_sign_in", Context.MODE_PRIVATE)

        fun keep(owner: String, id: String, password: String): Boolean = runCatching {
            val sealed = SealedBlob.seal(keys.encryptionKey(), (id + password).toByteArray(Charsets.UTF_8))
            prefs.edit().putString(sha256(owner.toByteArray()), Base64.encodeToString(sealed, Base64.NO_WRAP)).commit()
        }.getOrDefault(false)

        fun read(owner: String, id: String): String? = runCatching {
            val stored = prefs.getString(sha256(owner.toByteArray()), null) ?: return null
            String(SealedBlob.open(keys.decryptionKey() ?: return null, Base64.decode(stored, Base64.NO_WRAP)), Charsets.UTF_8)
                .takeIf { it.startsWith(id) }?.substring(id.length)
        }.getOrNull()

        fun forget(owner: String) { prefs.edit().remove(sha256(owner.toByteArray())).commit() }
        fun clear(): Boolean = prefs.edit().clear().commit().also { if (it) runCatching { keys.erase() } }
    }
}

/** One delivery at a time, on its own lane, driven by the same accepted Local observations as automatic extraction. */
internal object LocalFolderDeliveryRunner {
    private const val MAX_ATTEMPTS = 8
    private val active = AtomicBoolean()
    private val executor = Executors.newSingleThreadExecutor { action ->
        Thread(action, "Chunks folder delivery").apply { isDaemon = true }
    }

    private fun permitted(app: Context) =
        TransferPrivacyPolicyStore(app).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER

    private fun ready(row: LocalTransferStatus) = row.progressPpm == 1_000_000 && row.error == null &&
        (row.state == LocalTransferState.FINISHED || row.state == LocalTransferState.SEEDING)

    /** Only an unambiguous match for this exact delivery owner can use the observed inventory. */
    private fun reviewedRows(inventory: List<LocalTransferStatus>, rules: List<LocalFolderDeliveries.Rule>): Map<String, LocalTransferStatus> {
        if (rules.isEmpty()) return emptyMap()
        val byOwner = rules.associateBy { it.owner }
        val observed = mutableSetOf<String>()
        return buildMap {
            for (row in inventory) {
                val owner = row.seedingIdentity() ?: continue
                val rule = byOwner[owner] ?: continue
                if (!rule.owns(row)) continue
                if (observed.add(owner)) put(owner, row) else remove(owner)
            }
        }
    }

    /**
     * Deliveries that can proceed now or after a bounded retry, so the service stays for them even before the lane
     * has begun. Waiting for a phone condition or a password does not keep it running.
     */
    fun pending(context: Context, inventory: List<LocalTransferStatus>): Int {
        val copies = RemoteFolderCopies.active + LocalDownloadsCopyRuns.active +
            io.github.gamesbyian.chunks.create.RemoteCreateSeedRuns.active
        val rules = LocalFolderDeliveries.rules.values.filter {
            it.unfinished && it.phase != LocalFolderDeliveries.Phase.SIGN_IN && !LocalFolderDeliveries.isHeld(it.owner)
        }
        if (rules.isEmpty() || !permitted(context.applicationContext)) return copies
        return copies + reviewedRows(inventory, rules).values.count(::ready)
    }

    fun observe(context: Context, engine: LocalTorrentEngine, inventory: List<LocalTransferStatus>, observationCurrent: () -> Boolean) {
        val app = context.applicationContext
        LocalFolderDeliveries.load(app)
        StandingFolderDeliveries.load(app)
        RemoteFolderCopies.load(app)
        RemoteStandingCopies.load(app)
        val arming = StandingFolderDeliveries.due(inventory)
        if ((!arming && LocalFolderDeliveries.rules.values.none { it.unfinished }) || !active.compareAndSet(false, true)) return
        executor.execute {
            try {
                val running = { observationCurrent() && LocalEngineHolder.current() === engine &&
                    permitted(app) }
                val now = SystemClock.elapsedRealtime()
                val listed by lazy(LazyThreadSafetyMode.NONE) { engine.completeIdentityInventory()?.toHashSet() }
                if (arming && running()) StandingFolderDeliveries.arm(app, inventory, running)
                if (StandingFolderDeliveries.hasPrunableHistory() && observationCurrent() &&
                    LocalEngineHolder.current() === engine && engine.restoreProblems.isEmpty()) {
                    listed?.let { StandingFolderDeliveries.prune(app, inventory, it) }
                }
                val rules = LocalFolderDeliveries.rules.values.filter { it.unfinished }
                val reviewed = reviewedRows(inventory, rules)
                for (rule in rules) {
                    if (!running()) return@execute
                    val row = reviewed[rule.owner]
                    if (row == null) {
                        // The observation may be older than this rule, so only a fresh read can end it.
                        val exact = try { engine.exactStatus(rule.hash) } catch (_: IOException) { continue }
                        if (exact != null && exact.seedingIdentity() == rule.owner && !rule.owns(exact))
                            stop(app, rule, "This torrent was removed and added again.")
                        else if (exact == null && engine.restoreProblems.isEmpty() && listed?.contains(rule.hash) == false)
                            stop(app, rule, "The transfer was removed from this device.")
                        continue
                    }
                    if (!ready(row) || !LocalFolderDeliveries.due(rule.owner, now)) continue
                    val permits = FolderRequirements(rule.unmetered, rule.charging).guard(app).permits()
                    LocalFolderDeliveries.hold(rule.owner, !permits)
                    if (!permits) {
                        val wants = listOfNotNull("an unmetered network".takeIf { rule.unmetered }, "charging".takeIf { rule.charging })
                        val note = "Ready. Waiting for ${wants.joinToString(" and ")}."
                        if (rule.note != note) LocalFolderDeliveries.update(app, rule.copy(phase = LocalFolderDeliveries.Phase.WAITING, note = note))
                        continue
                    }
                    deliver(app, engine, row, rule, running)
                    return@execute
                }
            } catch (_: Exception) {
                // The next accepted Local observation may try again.
            } finally { active.set(false) }
        }
    }

    /**
     * Ends a delivery and removes the one unfinished private file it recorded. Runs after any step still in progress,
     * so nothing recreates the file. Files that already have their own names stay. False when it needs a sign-in.
     */
    fun end(context: Context, owner: String, password: String? = null): Boolean {
        val app = context.applicationContext
        val rule = LocalFolderDeliveries.beginEnding(app, owner, password) ?: return false
        executor.execute {
            val current = { LocalFolderDeliveries.rules[owner]?.id == rule.id }
            try {
                val place = SftpReadRoutes.place(rule.route)
                val chosen = SafRoute.of(rule.route)
                if (chosen != null) SafFolderDelivery(app.contentResolver, android.net.Uri.parse(chosen.tree), rule.folder, current) {}
                    .discard(rule.state)
                else if (place != null) {
                    val session = requireNotNull(LocalFolderDeliveries.session(app, rule))
                    SftpFolderDelivery({ session.connect(current) }, place.root, rule.folder, current) {}.discard(rule.state)
                } else LocalFolderDeliveries.writer(requireNotNull(LocalFolderDeliveries.davSession(app, rule)), rule.folder, current) {}
                    .discard(rule.state)
                if (current()) LocalFolderDeliveries.forget(app, owner)
            } catch (failure: Exception) {
                val reason = (failure as? FolderDelivery.Conflict)?.message ?: LocalFolderDeliveries.NOT_REMOVED
                if (LocalFolderDeliveries.update(app, rule.copy(phase = LocalFolderDeliveries.Phase.REVIEW, note = reason)))
                    LocalFolderDeliveries.finished(app, rule)
            }
        }
        return true
    }

    private fun stop(app: Context, rule: LocalFolderDeliveries.Rule, reason: String) {
        if (LocalFolderDeliveries.update(app, rule.copy(phase = LocalFolderDeliveries.Phase.REVIEW, note = reason)))
            LocalFolderDeliveries.finished(app, rule)
    }

    private fun deliver(app: Context, engine: LocalTorrentEngine, row: LocalTransferStatus, reviewed: LocalFolderDeliveries.Rule,
                        running: () -> Boolean) {
        val place = SftpReadRoutes.place(reviewed.route)
        val chosen = SafRoute.of(reviewed.route)
        if (place == null && chosen == null && LocalFolderDeliveries.DavRoute.of(reviewed.route) == null)
            return stop(app, reviewed, "The saved server is not valid.")
        val session = if (place != null) LocalFolderDeliveries.session(app, reviewed) else null
        val davPlace = if (place == null && chosen == null) LocalFolderDeliveries.davSession(app, reviewed) else null
        if (session == null && davPlace == null && chosen == null) {
            if (reviewed.phase != LocalFolderDeliveries.Phase.SIGN_IN)
                LocalFolderDeliveries.update(app, reviewed.copy(phase = LocalFolderDeliveries.Phase.SIGN_IN, note = null))
            return
        }
        fun live() = session?.live() != false
        val guard = FolderRequirements(reviewed.unmetered, reviewed.charging).guard(app)
        fun mine() = LocalFolderDeliveries.rules[reviewed.owner]?.let {
            it.id == reviewed.id && it.unmetered == reviewed.unmetered && it.charging == reviewed.charging } == true
        fun current() = running() && live() && mine() &&
            engine.registrationCurrent(row) && guard.permits()
        var rule = reviewed.copy(phase = LocalFolderDeliveries.Phase.SENDING, note = null)
        if (!LocalFolderDeliveries.update(app, rule)) return
        fun settle(phase: LocalFolderDeliveries.Phase, note: String?, attempts: Int = rule.attempts) {
            rule = rule.copy(phase = phase, note = note, attempts = attempts)
            LocalFolderDeliveries.update(app, rule)
        }
        try {
            val members = members(engine, row, rule) { !current() }
                ?: return stop(app, rule, "The finished files could not be confirmed on this device.")
            if (members.isEmpty()) {
                // A standing rule simply does not apply to this download, and it is not set up for it again.
                if (rule.standing != null) LocalFolderDeliveries.forget(app, rule.owner)
                else stop(app, rule, "This download has none of the chosen files. Nothing was sent.")
                return
            }
            val record: (FolderDelivery.State) -> Unit = { next ->
                val advanced = next.verified.size > rule.state.verified.size
                rule = rule.copy(state = next, attempts = if (advanced) 0 else rule.attempts)
                if (!LocalFolderDeliveries.update(app, rule)) throw IOException("Delivery ended")
            }
            val progress: (Long) -> Unit = { bytes ->
                val shown = LocalFolderDeliveries.sent[rule.owner] ?: -1L
                if (bytes - shown !in 0L until PROGRESS_STEP) LocalFolderDeliveries.sent[rule.owner] = bytes
            }
            fun throttled() = throttled({ running() && mine() }, ::current)
            if (chosen != null) SafFolderDelivery(app.contentResolver, android.net.Uri.parse(chosen.tree), rule.folder, throttled(), record)
                .run(members, rule.state, progress)
            else if (place != null && session != null)
                SftpFolderDelivery({ session.connect(::current) }, place.root, rule.folder, ::current, record)
                    .run(members, rule.state, progress)
            else LocalFolderDeliveries.writer(requireNotNull(davPlace), rule.folder, throttled(), record).run(members, rule.state, progress)
            rule = rule.copy(wanted = row.wantedBytes)
            settle(LocalFolderDeliveries.Phase.DONE, "${members.size} files, ${members.sumOf { it.size }} bytes.")
            // This result means every wanted file was delivered, and a saved task may rely on it.
            if (rule.files == LocalFolderDeliveries.Files.ALL) TransferActionLog.finished(EnvironmentSnapshots.LOCAL.value,
                row.localRecordIdentity(), TransferActionKind.DELIVER, TransferActionResult.VERIFIED, TransferActionOrigin.DELIVERY)
            LocalFolderDeliveries.finished(app, rule)
        } catch (conflict: FolderDelivery.Conflict) {
            stop(app, rule, conflict.message ?: "The server's files differ.")
        } catch (_: UserAuthException) {
            // Its rule first, so no other delivery can try the refused password meanwhile.
            rule.standing?.let { StandingFolderDeliveries.refused(app, it) }
            settle(LocalFolderDeliveries.Phase.SIGN_IN, "The server refused the sign-in.")
            LocalFolderDeliveries.finished(app, rule)
        } catch (_: WebDavDelivery.SignInRefused) {
            // Its rule first, so no other delivery can try the refused password meanwhile.
            rule.standing?.let { StandingFolderDeliveries.refused(app, it) }
            settle(LocalFolderDeliveries.Phase.SIGN_IN, "The server refused the sign-in.")
            LocalFolderDeliveries.finished(app, rule)
        } catch (failure: Exception) {
            val attempts = rule.attempts + 1
            when {
                guard.stopped -> settle(LocalFolderDeliveries.Phase.WAITING, "Paused until the device conditions are met.")
                !running() || !live() || !mine() -> settle(LocalFolderDeliveries.Phase.RETRY, "Paused.")
                attempts >= MAX_ATTEMPTS -> settle(LocalFolderDeliveries.Phase.REVIEW,
                    "It failed $attempts times without finishing another file. " + if (chosen != null)
                        "Check that the storage is connected, has free space and can hold files this large."
                    else "Check the server's address, fingerprint and free space.")
                else -> {
                    LocalFolderDeliveries.later(rule.owner, SystemClock.elapsedRealtime() + (15_000L shl attempts))
                    settle(LocalFolderDeliveries.Phase.RETRY,
                        if (chosen != null) "The folder could not be written." else "The connection or upload failed.", attempts)
                }
            }
        } finally { LocalFolderDeliveries.sent.remove(rule.owner) }
    }

    /** Asked for every block sent; the full check reads the engine and phone state, so at most every two seconds. */
    private fun throttled(permitted: () -> Boolean, full: () -> Boolean): () -> Boolean {
        var checked: Long? = null
        return {
            val now = System.nanoTime()
            val last = checked
            if (!permitted()) false
            else if (last != null && now - last < 2_000_000_000L) true
            else full().also { checked = if (it) now else null }
        }
    }

    /** Every wanted, complete file that [chosen] takes, read through the same pinned and piece-checked source as library copies. */
    private fun members(engine: LocalTorrentEngine, row: LocalTransferStatus, rule: LocalFolderDeliveries.Rule,
                        cancelled: () -> Boolean): List<FolderDelivery.Member>? {
        if (!engine.flushCompletedForLibraryRead(row.infoHash, 30_000L)) return null
        val source = LocalLibraryCopySource.of(engine, row) ?: return null
        val names = if (!rule.plex) emptyMap() else PlexDeliveryNames.changes(plexRoster(engine, row.infoHash) ?: return null, rule.folder)
        return source.files.filter { rule.files.takes(it.outputPath) }.map { file ->
            val path = (names[file.outputPath] ?: file.outputPath).split('/')
            if (path.any { !RemotePaths.safeSegment(it) } || file.sizeBytes > LocalPinnedPayloadRead.MAX_BYTES) return null
            FolderDelivery.Member(path, file.sizeBytes) { use ->
                LocalPinnedPayloadRead.withVerifiedStream(source.sourceRoot, file.source, file.sizeBytes, cancelled, source.proof, use)
            }
        }
    }

    /** Every path of the transfer, wanted or not, as [LocalLibraryCopySource] lays its wanted files out. */
    fun plexRoster(engine: LocalTorrentEngine, infoHash: String): List<String>? {
        val files = engine.files(infoHash, LocalLibraryCopySelection.PROBE_LIMIT)?.takeIf { it.size <= LocalLibraryCopySelection.MAX_FILES } ?: return null
        val top = files.filter { it.wanted }.map { if ('/' in it.path) it.path.substringBefore('/') + "/" else "" }.distinct().singleOrNull().orEmpty()
        return files.map { it.path.removePrefix(top) }
    }

    private const val PROGRESS_STEP = 1L shl 20
}
