package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.storage.writeVerifiedRecord
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.storage.SafRoute
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import net.schmizz.sshj.userauth.UserAuthException
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.savedNoteText
import io.github.gamesbyian.chunks.l10n.tr

/**
 * "Copy every finished transfer" (O116/O113): one confirmed rule per mapped folder of a saved client. For each
 * transfer that finishes in it, the rule finds and checks the files as Details does and starts an ordinary
 * [RemoteFolderCopies] copy, which does all the reading, writing and reading back. The client is only read.
 */
internal object RemoteStandingCopies {
    data class Rule(
        val profileId: String,
        /** [CompletionHandoff.clientBinding]: another server or account under the same name is never read. */
        val binding: String,
        /** The client folder, exactly as its mapping in Details names it. */
        val remoteRoot: String,
        val target: String, val unmetered: Boolean, val charging: Boolean,
        val files: FolderDeliveryRecord.Files = FolderDeliveryRecord.Files.ALL,
        /** [RemoteFolderCopies.owner] of every transfer settled for good. It does not reveal the transfer. */
        val settled: Set<String> = emptySet(),
        /** The first checks record what is finished already, twice because a client may still be loading its list. */
        val checks: Int = 0,
        val failures: Int = 0, val nextDue: Long = 0,
        val note: String? = null,
        /** Nothing more is copied until the person acts on [note]. */
        val stopped: Boolean = false,
        val plex: Boolean = false,
        /** Also during this client's background checks, where the person allowed its automation there. */
        val background: Boolean = false,
        /**
         * Transfers a background check began, with their progress at that moment. Android ends a check after some minutes,
         * and not every folder's app can continue a file, so without progress the transfer waits until Chunks is open.
         */
        val begun: Map<String, Long> = emptyMap(),
        val id: String = UUID.randomUUID().toString(),
        /** The exact verified route to which the standing password belongs. */
        val sourceRoute: String? = null
    )

    const val MAX_RULES = 8
    val PASSWORD_NEEDED = message("remote_standing_copies.enter_the_servers_password_to_copy_more",
        "Enter the server's password to copy more transfers.")
    val REFUSED = message("common.the_server_refused_the_sign_in_enter", "The server refused the sign-in. Enter the password again.")
    val TARGET_PASSWORD_NEEDED = message("remote_standing_copies.enter_the_password_of_the_server_that",
        "Enter the password of the server that gets the copies.")
    val TARGET_REFUSED = message("remote_standing_copies.the_server_that_gets_the_copies_refused",
        "The server that gets the copies refused the sign-in. Enter its password again.")
    val CLIENT_CHANGED = message("remote_standing_copies.the_saved_client_now_points_at_a",
        "The saved client now points at a different address or account. Stop this rule and set it up again.")
    val NOT_MAPPED = message("remote_standing_copies.the_clients_folder_is_no_longer_set",
        "The client's folder is no longer set up under Files on this device.")
    val UNREACHABLE = message("remote_standing_copies.the_folder_that_holds_the_clients_files",
        "The folder that holds the client's files could not be reached. It is tried again later.")
    private val NOTES = arrayOf(PASSWORD_NEEDED, REFUSED, TARGET_PASSWORD_NEEDED, TARGET_REFUSED, CLIENT_CHANGED, NOT_MAPPED, UNREACHABLE)
    fun shown(rule: Rule): String? = rule.note?.let { savedNoteText(it, *NOTES) }
    private const val FIRST_CHECKS = 2
    private const val MAX_SETTLED = 20_000
    private const val MAX_WAITING = 3
    private const val MAX_TRIES = 5

    /** Null when the saved rules cannot be read. Then nothing is copied. */
    var rules by mutableStateOf<List<Rule>?>(emptyList())
        private set
    @Volatile private var loaded = false
    private class Try(val count: Int, val progress: Long, val after: Long)
    private val tries = HashMap<String, MutableMap<String, Try>>()

    internal fun usesTree(tree: String): Boolean = !loaded || rules?.any { SafRoute.of(it.target)?.tree == tree } != false

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "remote-standing-copies.json"))

    @Synchronized fun load(context: Context) {
        if (loaded) return
        val stored = file(context)
        rules = if (!stored.baseFile.exists() && !File(stored.baseFile.path + ".bak").exists()) emptyList()
            else runCatching { decode(JSONObject(String(stored.readFully(), Charsets.UTF_8))) }.getOrNull()
        loaded = true
    }

    /** Bind older permissions to their existing route before its mapping can change. */
    @Synchronized fun pinLegacySources(context: Context, profileId: String): Boolean {
        load(context)
        val now = rules ?: return true // An unreadable rule store cannot dispatch any automation.
        val next = now.map { rule ->
            if (rule.profileId == profileId && rule.sourceRoute == null)
                rule.copy(sourceRoute = mapping(context, rule)?.treeUri.orEmpty())
            else rule
        }
        return next == now || save(context, next)
    }

    @androidx.annotation.VisibleForTesting
    @Synchronized internal fun restart() { loaded = false; rules = emptyList(); tries.clear() }

    private fun save(context: Context, next: List<Rule>): Boolean {
        val target = file(context)
        try {
            target.writeVerifiedRecord(encode(next).toString().encodeToByteArray())
        } catch (_: IOException) {
            return false
        }
        rules = next
        return true
    }

    @Synchronized private fun change(context: Context, id: String, edit: (Rule) -> Rule): Boolean {
        val now = rules ?: return false
        if (now.none { it.id == id }) return false
        val next = now.map { if (it.id == id) edit(it) else it }
        return next == now || save(context, next)
    }

    @Synchronized
    private fun settle(context: Context, id: String, owners: Collection<String>, note: String? = null) {
        val saved = change(context, id) { rule ->
            val all = rule.settled + owners
            rule.copy(begun = rule.begun - owners.toSet(),
                settled = if (all.size > MAX_SETTLED) all.drop(all.size - MAX_SETTLED).toSet() else all,
                note = note ?: rule.note)
        }
        if (saved) tries[id]?.keys?.removeAll(owners.toSet())
    }

    private fun targetKey(id: String) = "$id:to"
    /** The saved password of the server a rule copies to. */
    internal fun targetPassword(context: Context, id: String) = LocalFolderDeliveries.standingPassword(context, targetKey(id))
    private fun toServer(rule: Rule) = SafRoute.of(rule.target) == null

    internal fun targetWasRefused(id: String) = rules.orEmpty().any { it.id == id && it.stopped && it.note == TARGET_REFUSED.english }

    internal fun targetRefused(context: Context, id: String) {
        LocalFolderDeliveries.forgetStanding(context, targetKey(id))
        change(context, id) { it.copy(stopped = true, note = TARGET_REFUSED.english) }
    }

    /**
     * [password] is kept encrypted for a folder read over SFTP or WebDAV, because a later copy needs it, and
     * [targetPassword] for a server the copies go to.
     */
    @Synchronized fun add(context: Context, rule: Rule, mapping: RemotePathRule, password: String, targetPassword: String = ""): Boolean {
        load(context)
        val now = rules ?: return false
        if (now.size >= MAX_RULES || now.any { it.profileId == rule.profileId && it.remoteRoot == rule.remoteRoot } ||
            mapping.remoteRoot != rule.remoteRoot ||
            toServer(rule) && SftpReadRoutes.place(rule.target) == null && LocalFolderDeliveries.DavRoute.of(rule.target)?.place(targetPassword) == null) return false
        return ((!isAccountRoute(mapping.treeUri) || LocalFolderDeliveries.keepStanding(context, rule.id, password)) &&
            (!toServer(rule) || LocalFolderDeliveries.keepStanding(context, targetKey(rule.id), targetPassword)) &&
            save(context, now + rule.copy(sourceRoute = mapping.treeUri))).also { if (!it) endPasswords(context, rule.id) }
    }

    private fun endPasswords(context: Context, id: String) {
        LocalFolderDeliveries.endStanding(context, id)
        LocalFolderDeliveries.endStanding(context, targetKey(id))
    }

    /** Continues a stopped rule, with a new password where one is needed. */
    @Synchronized fun resume(context: Context, id: String, password: String?, targetPassword: String? = null): Boolean {
        if (rules?.none { it.id == id } != false ||
            password != null && !LocalFolderDeliveries.keepStanding(context, id, password) ||
            targetPassword != null && !LocalFolderDeliveries.keepStanding(context, targetKey(id), targetPassword)) return false
        return change(context, id) { it.copy(stopped = false, note = null, failures = 0, nextDue = 0) }
            .also { if (it) tries.remove(id) }
    }

    @Synchronized fun setBackground(context: Context, id: String, on: Boolean) = change(context, id) { it.copy(background = on) }

    /** Ends the rule, its password and its unfinished copies. Copied files stay. */
    @Synchronized fun remove(context: Context, id: String): Boolean {
        val now = rules ?: return false
        val rule = now.firstOrNull { it.id == id } ?: return false
        if (!save(context, now - rule)) return false
        tries.remove(id)
        // These still need the saved password to remove an unfinished file.
        RemoteFolderCopies.copies.values.filter { it.standing == id }.forEach { RemoteFolderCopies.forget(context, it.owner) }
        endPasswords(context, id)
        FolderDeliveryTreeGrants.release(context, rule.target)
        return true
    }

    @Synchronized fun reset(context: Context): Boolean =
        (rules == null && save(context, emptyList())).also { if (it) tries.clear() }

    /** The person stopped or ended this copy, so the rule does not start it again. */
    fun leave(context: Context, owner: String) {
        RemoteFolderCopies.copies[owner]?.standing?.let { settle(context, it, listOf(owner)) }
    }

    private fun mapping(context: Context, rule: Rule) =
        (RemotePathRuleStore(context).read(rule.profileId) as? RemotePathRuleStore.Read.Rules)?.rules?.singleOrNull {
            it.remoteRoot == rule.remoteRoot && (rule.sourceRoute?.let { route -> route == it.treeUri } ?: !it.complementary)
        }

    /** Every SFTP or WebDAV address these rules sign in to by themselves, with its kept password. Off main. */
    internal fun signIns(context: Context): List<Pair<String, String>> {
        load(context)
        return rules.orEmpty().flatMap { rule ->
            listOfNotNull(mapping(context, rule)?.treeUri?.takeIf(::isAccountRoute)?.let { it to LocalFolderDeliveries.standingPassword(context, rule.id) },
                rule.target.takeIf { toServer(rule) }?.let { it to targetPassword(context, rule.id) })
        }.mapNotNull { (route, password) -> password?.let { route to it } }
    }

    /** An unreachable server or a full device is tried again later, at most every half hour. */
    private fun failed(context: Context, rule: Rule, now: Long, note: String) = change(context, rule.id) {
        it.copy(failures = it.failures + 1, nextDue = now + minOf(30 * 60_000L, 60_000L shl minOf(it.failures, 5)), note = note)
    }

    private fun stop(context: Context, rule: Rule, note: String) = change(context, rule.id) { it.copy(stopped = true, note = note) }

    /**
     * One pass over the rules of the saved client whose [CompletionHandoff.clientBinding] is [binding], while Chunks is
     * open. Copies it starts continue on their own, as ones started in Details do.
     */
    suspend fun tick(context: Context, profileId: String, binding: String, ownerCurrent: () -> Boolean,
                     metainfo: (suspend (String) -> ByteArray?)? = null, clock: () -> Long = System::currentTimeMillis,
                     trees: (Context, String) -> MappedTree = ::mappedTree, service: (Context) -> Unit = { LocalEngineService.start(it) },
                     /** An Android background check. Its copies end with it. */ background: Boolean = false,
                     batch: RemoteFolderCopies.Batch? = null,
                     client: () -> TorrentClient) {
        val app = context.applicationContext
        load(app)
        val now = clock()
        val due = rules.orEmpty().filter { it.profileId == profileId && !it.stopped && now >= it.nextDue && (!background || it.background) }
        if (due.isEmpty() || !ownerCurrent()) return
        RemoteFolderCopies.load(app)
        for (rule in due.filter { it.binding != binding }) stop(app, rule, CLIENT_CHANGED.english)
        val bound = due.filter { it.binding == binding }
        if (bound.isEmpty()) return
        val reader = client()
        val listed = reader.torrents()
        if (!ownerCurrent()) return
        val complete = listed.filter { CompletionHandoff.complete(it, reader.kind) }.associateBy { RemoteFolderCopies.owner(profileId, it.hash) }
        for (rule in bound) {
            if (!ownerCurrent()) return
            if (rule.checks < FIRST_CHECKS) {
                change(app, rule.id) { it.copy(checks = it.checks + 1, settled = it.settled + complete.keys) }
                continue
            }
            val settled = ArrayList<String>()
            val waiting = buildMap {
                for ((owner, row) in complete) {
                    if (owner in rule.settled ||
                        row.downloadDirectory?.let { RemotePaths.contains(rule.remoteRoot, it) } != true) continue
                    val copy = RemoteFolderCopies.copies[owner]
                    when {
                        copy == null -> put(owner, row)
                        copy.standing != rule.id || copy.phase == FolderDeliveryRecord.Phase.DONE ||
                            copy.phase == FolderDeliveryRecord.Phase.REVIEW -> settled.add(owner)
                        copy.phase != FolderDeliveryRecord.Phase.SENDING -> put(owner, row)
                    }
                }
            }
            if (!ownerCurrent()) return
            if (settled.isNotEmpty()) settle(app, rule.id, settled)
            if (waiting.isNotEmpty()) copy(app, rule, waiting, reader, metainfo ?: { reader.metainfo(it) },
                now, trees, service, background, batch, ownerCurrent)
        }
    }

    private suspend fun copy(app: Context, rule: Rule, waiting: Map<String, ClientTorrent>, client: TorrentClient,
                             metainfo: suspend (String) -> ByteArray?, now: Long, trees: (Context, String) -> MappedTree,
                             service: (Context) -> Unit, background: Boolean, batch: RemoteFolderCopies.Batch?, ownerCurrent: () -> Boolean) {
        val mapping = mapping(app, rule) ?: run { stop(app, rule, NOT_MAPPED.english); return }
        if (!FolderRequirements(rule.unmetered, rule.charging).guard(app).permits()) return
        if (!signedIn(app, rule, mapping.treeUri, now)) return
        val targetPassword = if (!toServer(rule)) null else targetPassword(app, rule.id) ?: run { stop(app, rule, TARGET_PASSWORD_NEEDED.english); return }
        for ((owner, row) in waiting) {
            if (rules.orEmpty().any { it.id == rule.id && it.stopped }) return
            if (RemoteFolderCopies.active >= MAX_WAITING || !ownerCurrent()) return
            val copy = RemoteFolderCopies.copies[owner]
            val progress = copy?.state?.progress ?: 0
            if (background && rule.begun[owner]?.let { progress <= it } == true) continue
            // A copy that stopped for its phone conditions was not a failure, and progress starts the count again.
            val before = synchronized(this) { tries[rule.id]?.get(owner) }
                ?.takeIf { it.progress == progress && copy?.note != RemoteFolderCopies.INTERRUPTED.english }
            if (before != null && now < before.after) continue
            val count = (before?.count ?: 0) + 1
            if (count > MAX_TRIES) {
                settle(app, rule.id, listOf(owner), tr("remote_standing_copies.one_transfer_could_not_be_copied_it",
                    "One transfer could not be copied. It is not tried again; copy it from its Details."))
                continue
            }
            synchronized(this) { tries.getOrPut(rule.id) { HashMap() }[owner] = Try(count, progress, now + (60_000L shl count)) }
            val exact = client.torrent(row.hash)?.takeIf { CompletionHandoff.complete(it, client.kind) } ?: continue
            if (exact.downloadDirectory?.let { RemotePaths.contains(rule.remoteRoot, it) } != true) continue
            val tree = trees(app, mapping.treeUri)
            val names = try { client.finishedFiles(row.hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            val check = RemotePathMapper.check(mapping.remoteRoot, tree, exact, metainfo(row.hash), files = names,
                current = ownerCurrent)
            if (!ownerCurrent()) return
            when (check) {
                is MappingCheck.Refused -> if (!reachable(tree)) {
                    // Not this transfer's fault, so it is not counted against it.
                    synchronized(this) { tries[rule.id]?.remove(owner) }
                    failed(app, rule, now, UNREACHABLE.english)
                    return
                }
                is MappingCheck.Verified -> {
                    val items = mappedCopyItems(check.files, app, mapping, trees).filter { rule.files.takes(it.path) }
                    if (items.isEmpty()) { settle(app, rule.id, listOf(owner)); continue }
                    val guard = FolderRequirements(rule.unmetered, rule.charging).guard(app)
                    val taken = RemoteFolderCopies.copies.values.filter { it.route == rule.target && it.owner != owner }.map { it.folder.lowercase() }
                    val folder = copy?.folder ?: StandingFolderDeliveries.folderName(exact.name, exact.hash, taken)
                    // Saved before anything is written, so an ended process cannot begin it over and over.
                    if (background && !change(app, rule.id) { it.copy(begun = it.begun + (owner to progress)) }) return
                    val started = RemoteFolderCopies.startTo(app, owner, exact.hash, rule.target, targetPassword, folder, items, rule.id, copy?.plex ?: rule.plex,
                        rule.profileId.takeIf { check.others == 0 && items.size == check.files.size }, batch) {
                        rules.orEmpty().any { it.id == rule.id } && mapping(app, rule) == mapping && guard.permits() &&
                            (!background || ownerCurrent())
                    }
                    if (!started) { failed(app, rule, now, tr("remote_standing_copies.a_copy_could_not_start_check_the",
                        "A copy could not start. Check the free space on this device.")); return }
                    // The server that gets the copies may have refused already.
                    change(app, rule.id) { if (it.stopped) it else it.copy(failures = 0, nextDue = 0, note = null) }
                    if (!background) service(app)
                }
            }
        }
    }

    private fun reachable(tree: MappedTree) = try { tree.root() != null } catch (_: IOException) { false }

    /** Uses the sign-in held now, or opens one with the saved password. A refused password is tried once. */
    private fun signedIn(app: Context, rule: Rule, route: String, now: Long): Boolean {
        val sftp = SftpReadRoutes.isSftp(route)
        if (!sftp && !WebDavReadRoutes.isWebDav(route) || if (sftp) SftpReadRoutes.signedIn(route) else WebDavReadRoutes.signedIn(route)) return true
        val password = LocalFolderDeliveries.standingPassword(app, rule.id) ?: run { stop(app, rule, PASSWORD_NEEDED.english); return false }
        if (!(if (sftp) SftpReadRoutes.signIn(route, password) else WebDavReadRoutes.signIn(route, password))) {
            stop(app, rule, PASSWORD_NEEDED.english)
            return false
        }
        try {
            if (sftp) SftpReadRoutes.connect(route) { true }.close() else if (WebDavReadRoutes.tree(route).root() == null) throw IOException(tr("remote_standing_copies.no_such_folder",
                "No such folder"))
            return true
        } catch (_: UserAuthException) { refused(app, rule) } catch (_: io.github.gamesbyian.chunks.storage.WebDavDelivery.SignInRefused) { refused(app, rule)
        } catch (_: Exception) { failed(app, rule, now, UNREACHABLE.english) }
        signOutServerRoute(route)
        return false
    }

    private fun refused(app: Context, rule: Rule) {
        LocalFolderDeliveries.forgetStanding(app, rule.id)
        stop(app, rule, REFUSED.english)
    }

    internal fun encode(rules: List<Rule>): JSONObject = JSONObject().put("v", 1).put("rules", JSONArray(rules.map {
        JSONObject().put("id", it.id).put("profile", it.profileId).put("binding", it.binding).put("root", it.remoteRoot).put("target", it.target)
            .put("unmetered", it.unmetered).put("charging", it.charging).put("files", it.files.name).put("checks", it.checks)
            .put("failures", it.failures).put("due", it.nextDue).put("note", it.note ?: JSONObject.NULL).put("stopped", it.stopped).put("plex", it.plex).put("background", it.background)
            .put("begun", JSONObject(it.begun as Map<*, *>))
            .put("source", it.sourceRoute ?: JSONObject.NULL)
            .put("settled", JSONArray(it.settled))
    }))

    internal fun decode(json: JSONObject): List<Rule> {
        require(json.getInt("v") == 1)
        val stored = json.getJSONArray("rules")
        require(stored.length() <= MAX_RULES)
        return (0 until stored.length()).map { index ->
            val one = stored.getJSONObject(index)
            val settled = one.getJSONArray("settled")
            Rule(one.getString("profile"), one.getString("binding"), one.getString("root"), one.getString("target"),
                one.getBoolean("unmetered"), one.getBoolean("charging"), FolderDeliveryRecord.Files.valueOf(one.getString("files")),
                (0 until settled.length()).mapTo(LinkedHashSet()) { settled.getString(it) }, one.getInt("checks"), one.getInt("failures"),
                one.getLong("due"), if (one.isNull("note")) null else one.getString("note"), one.getBoolean("stopped"), one.optBoolean("plex"), one.optBoolean("background"),
                one.optJSONObject("begun")?.let { begun -> begun.keys().asSequence().associateWith(begun::getLong) }.orEmpty(), one.getString("id"),
                if (one.isNull("source")) null else one.getString("source"))
        }
    }
}
