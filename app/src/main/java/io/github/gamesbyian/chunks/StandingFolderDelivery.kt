package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import io.github.gamesbyian.chunks.storage.writeVerifiedRecord
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * "Deliver every finished download" (O094/O113). One confirmed rule covers the downloads in a folder, in a collection
 * or everywhere on this device that are still running, and those added later. For each one it only sets up an ordinary
 * [LocalFolderDeliveries] rule, once, which does all the sending, reading back, waiting and asking.
 */
internal object StandingFolderDeliveries {
    data class Standing(
        val route: String, /** Null covers every download. */ val scope: LocalArchiveRule?,
        val unmetered: Boolean, val charging: Boolean,
        val since: Long = System.currentTimeMillis() / 1000 * 1000,
        /** Opaque references of transfers already set up, so ending one delivery is final. */
        val seen: Set<String> = emptySet(),
        val problem: String? = null,
        val id: String = UUID.randomUUID().toString(),
        val files: FolderDeliveryRecord.Files = FolderDeliveryRecord.Files.ALL,
        val plex: Boolean = false
    )

    const val MAX_RULES = 8
    val PASSWORD_NEEDED: String get() = tr("standing_folder_delivery.enter_the_password_to_deliver_more_downloads",
        "Enter the password to deliver more downloads.")
    val REFUSED: String get() = tr("common.the_server_refused_the_sign_in_enter", "The server refused the sign-in. Enter the password again.")
    private const val MAX_SEEN = 20_000
    private const val CHECK_MS = 3_000L

    /** Null when the saved rules cannot be read. Then nothing new is set up. */
    var rules by mutableStateOf<List<Standing>?>(emptyList())
        private set
    @Volatile private var loaded = false
    internal fun usesTree(tree: String): Boolean = !loaded || rules?.any { SafRoute.of(it.route)?.tree == tree } != false
    private var nextCheck = 0L

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "standing-folder-deliveries.json"))

    @Synchronized fun load(context: Context) {
        if (loaded) return
        val stored = file(context)
        rules = if (!stored.baseFile.exists() && !File(stored.baseFile.path + ".bak").exists()) emptyList()
            else runCatching { decode(JSONObject(String(stored.readFully(), Charsets.UTF_8))) }.getOrNull()
        loaded = true
    }

    @androidx.annotation.VisibleForTesting
    @Synchronized internal fun restart() { loaded = false; rules = emptyList(); nextCheck = 0L }

    private fun save(context: Context, next: List<Standing>): Boolean {
        val target = file(context)
        try {
            target.writeVerifiedRecord(encode(next).toString().encodeToByteArray())
        } catch (_: java.io.IOException) {
            return false
        }
        rules = next
        return true
    }

    private fun change(context: Context, id: String, edit: (Standing) -> Standing): Boolean {
        val now = rules ?: return false
        if (now.none { it.id == id }) return false
        val next = now.map { if (it.id == id) edit(it) else it }
        return next == now || save(context, next)
    }

    /** The password is always kept, encrypted, because a later download needs it without the person. */
    @Synchronized fun add(context: Context, rule: Standing, password: String): Boolean {
        load(context)
        val now = rules ?: return false
        val chosen = SafRoute.of(rule.route) != null
        if (now.size >= MAX_RULES || now.any { it.route == rule.route && it.scope == rule.scope } ||
            !chosen && SftpReadRoutes.place(rule.route) == null && LocalFolderDeliveries.DavRoute.of(rule.route)?.place(password) == null ||
            !chosen && !LocalFolderDeliveries.keepStanding(context, rule.id, password)) return false
        nextCheck = 0L
        return save(context, now + rule).also { if (!it) LocalFolderDeliveries.endStanding(context, rule.id) }
    }

    /** A folder reached with the sign-in [route] already has. Null for a folder on this device, or an address that is not valid. */
    fun sameServer(route: String, folder: String): String? {
        SftpReadRoutes.place(route)?.let { place ->
            return RemotePaths.normalRoot(folder.trim())?.let { SftpReadRoutes.encode(place.copy(root = it)) }
        }
        val dav = LocalFolderDeliveries.DavRoute.of(route) ?: return null
        val next = serverFolderRoute(folder, dav.user) ?: return null
        fun origin(address: String) = runCatching { java.net.URI(address).let {
            Triple(it.scheme.lowercase(), it.host.lowercase(), if (it.port != -1) it.port else if (dav.ftps) 21 else 443) } }.getOrNull()
        return next.takeIf { origin(dav.folder) != null && origin(dav.folder) == origin(LocalFolderDeliveries.DavRoute.of(it)!!.folder) }
    }

    /**
     * Changes what [reviewed] covers, sends and waits for, and its folder where the same sign-in reaches it. Downloads
     * already set up keep their folder and are not sent twice. Nothing that finished earlier becomes covered.
     */
    @Synchronized fun edit(context: Context, reviewed: Standing, next: Standing): Boolean {
        load(context)
        LocalFolderDeliveries.load(context)
        val now = rules ?: return false
        val current = now.firstOrNull { it.id == reviewed.id } ?: return false
        fun same(a: Standing, b: Standing) = a.route == b.route && a.scope == b.scope && a.files == b.files && a.plex == b.plex &&
            a.unmetered == b.unmetered && a.charging == b.charging
        if (!same(current, reviewed) || now.any { it.id != current.id && it.route == next.route && it.scope == next.scope }) return false
        if (next.route != current.route) {
            val from = SafRoute.of(current.route)
            val folder = SftpReadRoutes.place(next.route)?.root ?: LocalFolderDeliveries.DavRoute.of(next.route)?.folder
            if (from != null && SafRoute.of(next.route) == null ||
                from == null && (folder == null || sameServer(current.route, folder) != next.route)) return false
        }
        val changed = current.copy(route = next.route, scope = next.scope, files = next.files, plex = next.plex, unmetered = next.unmetered,
            charging = next.charging, since = if (next.scope == current.scope) current.since else System.currentTimeMillis() / 1000 * 1000)
        // The rule goes first. Interrupted here, waiting downloads keep their earlier phone conditions.
        if (!save(context, now.map { if (it.id == current.id) changed else it })) return false
        LocalFolderDeliveries.standingConditions(context, changed)
        if (changed.route != current.route) FolderDeliveryTreeGrants.release(context, current.route)
        nextCheck = 0L
        return true
    }

    @Synchronized fun signIn(context: Context, id: String, password: String): Boolean {
        LocalFolderDeliveries.load(context)
        if (rules?.none { it.id == id } != false || !LocalFolderDeliveries.keepStanding(context, id, password)) return false
        nextCheck = 0L
        return change(context, id) { it.copy(problem = null) }
    }

    /** Every server these rules sign in to by themselves, with its kept password. Off main. */
    internal fun signIns(context: Context): List<Pair<String, String>> {
        load(context)
        return rules.orEmpty().filter { isServerRoute(it.route) }
            .mapNotNull { rule -> LocalFolderDeliveries.standingPassword(context, rule.id)?.let { rule.route to it } }
    }

    @Synchronized fun remove(context: Context, id: String): Boolean {
        LocalFolderDeliveries.load(context)
        val now = rules ?: return false
        if (!save(context, now.filter { it.id != id })) return false
        LocalFolderDeliveries.endStanding(context, id)
        now.firstOrNull { it.id == id }?.let { FolderDeliveryTreeGrants.release(context, it.route) }
        return true
    }

    /** Clears rules that can no longer be read. Deliveries they set up keep their own records. */
    @Synchronized fun reset(context: Context): Boolean = rules == null && save(context, emptyList())

    @Synchronized fun refused(context: Context, id: String) {
        LocalFolderDeliveries.forgetStanding(context, id)
        change(context, id) { it.copy(problem = REFUSED) }
    }

    private fun reference(row: LocalTransferStatus, owner: String) =
        sha256("standing-delivery-v1:$owner:${row.addedAtEpochMillis ?: 0}".toByteArray())

    /** Still downloading, or a short download that finished between two checks. Data that was only checked is neither. */
    private fun fresh(row: LocalTransferStatus, since: Long) = LocalCompletionWatches.canWatch(row) ||
        LocalCompletionWatches.completed(row) && row.payloadDownloadedBytes > 0 && (row.addedAtEpochMillis ?: 0) >= since

    /** Cheap enough for every engine poll. */
    @Synchronized fun due(rows: List<LocalTransferStatus>): Boolean {
        val active = rules.orEmpty().filter { it.problem == null }
        return active.isNotEmpty() && SystemClock.elapsedRealtime() >= nextCheck &&
            rows.any { row -> active.any { fresh(row, it.since) } }
    }

    @Synchronized fun arm(context: Context, rows: List<LocalTransferStatus>, current: () -> Boolean) {
        nextCheck = SystemClock.elapsedRealtime() + CHECK_MS
        // The most specific rule sets the delivery up. A transfer has one delivery.
        val order = rules.orEmpty().sortedBy { when (it.scope) { is LocalArchiveRule.Collection -> 0; is LocalArchiveRule.Place -> 1; null -> 2 } }
        for (row in rows) {
            val owner = row.seedingIdentity() ?: continue
            val job = reference(row, owner)
            val before = order.firstOrNull { job in it.seen }
            if (before != null) {
                if (current()) more(context, before, owner, row)
                continue
            }
            val match = order.firstOrNull { fresh(row, it.since) &&
                it.scope?.covers(context, row.savePath, row.localRecordIdentity()) != false } ?: continue
            if (match.problem != null) continue
            if (!current()) return
            if (LocalFolderDeliveries.rules[owner]?.owns(row) != true) {
                val password = if (SafRoute.of(match.route) != null) "" else LocalFolderDeliveries.standingPassword(context, match.id)
                if (password == null) {
                    change(context, match.id) { it.copy(problem = PASSWORD_NEEDED) }
                    return
                }
                val taken = LocalFolderDeliveries.rules.values.filter { it.route == match.route && it.owner != owner }.map { it.folder.lowercase() }
                val rule = FolderDeliveryRecord.Rule(owner, row.infoHash, row.addedAtEpochMillis, match.route,
                    folderName(row, taken), match.unmetered, match.charging, standing = match.id, files = match.files, plex = match.plex)
                // The delivery is saved first. Interrupted here, the next check finds it and only marks it.
                if (!LocalFolderDeliveries.arm(context, rule, password)) continue
            }
            change(context, match.id) { it.copy(seen = (it.seen + job).let { all -> if (all.size > MAX_SEEN) all.drop(1).toSet() else all }) }
        }
    }

    /** Files chosen after a delivery finished are downloading, or complete already: its folder is brought up to date once all are. */
    private fun more(context: Context, rule: Standing, owner: String, row: LocalTransferStatus) {
        val done = LocalFolderDeliveries.rules[owner] ?: return
        if (done.phase != FolderDeliveryRecord.Phase.DONE || done.standing != rule.id || rule.problem != null ||
            !done.owns(row) || !LocalCompletionWatches.canWatch(row) &&
            !(LocalCompletionWatches.completed(row) && done.wanted != null && row.wantedBytes > done.wanted)) return
        val password = if (SafRoute.of(done.route) != null) "" else LocalFolderDeliveries.standingPassword(context, rule.id)
        if (password != null) LocalFolderDeliveries.rearm(context, owner, password)
        else change(context, rule.id) { it.copy(problem = PASSWORD_NEEDED) }
    }

    /** Forgets transfers that are gone, only from a complete reading. */
    @Synchronized fun prune(context: Context, rows: List<LocalTransferStatus>, hashes: Set<String>) {
        LocalFolderDeliveries.rules.values.filter { it.standing != null && it.phase == FolderDeliveryRecord.Phase.DONE && it.hash !in hashes }
            .forEach { LocalFolderDeliveries.forget(context, it.owner) }
        if (rows.size != hashes.size || rows.any { it.infoHash !in hashes || it.seedingIdentity() == null }) return
        if (rules.orEmpty().all { it.seen.isEmpty() }) return
        val present = rows.mapTo(HashSet()) { reference(it, it.seedingIdentity()!!) }
        val next = rules.orEmpty().map { it.copy(seen = it.seen.filterTo(LinkedHashSet()) { job -> job in present }) }
        if (next != rules) save(context, next)
    }

    fun hasPrunableHistory(): Boolean = rules.orEmpty().any { it.seen.isNotEmpty() } ||
        LocalFolderDeliveries.rules.values.any { it.standing != null && it.phase == FolderDeliveryRecord.Phase.DONE }

    /** The download's own name where a server can hold it, kept apart from another delivery to the same place. */
    internal fun folderName(row: LocalTransferStatus, taken: List<String>) = folderName(row.name, row.infoHash, taken)

    internal fun folderName(title: String, hash: String, taken: List<String>): String {
        fun fitted(text: String, bytes: Int): String {
            var end = text.length
            while (text.substring(0, end).toByteArray(Charsets.UTF_8).size > bytes) end = text.offsetByCodePoints(end, -1)
            return text.substring(0, end).trim()
        }
        val clean = fitted(title.filter { it != '/' && it != '\\' && it.code >= 32 && it.code != 127 }.trim(), 200)
        val name = clean.takeIf { RemotePaths.safeSegment(it) } ?: hash
        return if (name.lowercase() !in taken) name else "$name (${hash.take(8)})"
    }

    internal fun encode(rules: List<Standing>): JSONObject = JSONObject().put("v", 1).put("rules", JSONArray(rules.map {
        JSONObject().put("id", it.id).put("route", it.route).put("scope", it.scope?.encoded ?: JSONObject.NULL)
            .put("unmetered", it.unmetered).put("charging", it.charging).put("since", it.since).put("files", it.files.name).put("plex", it.plex)
            .put("problem", it.problem ?: JSONObject.NULL).put("seen", JSONArray(it.seen))
    }))

    internal fun decode(json: JSONObject): List<Standing> {
        require(json.getInt("v") == 1)
        val stored = json.getJSONArray("rules")
        require(stored.length() <= MAX_RULES)
        return (0 until stored.length()).map { index ->
            val one = stored.getJSONObject(index)
            val seen = one.getJSONArray("seen")
            Standing(one.getString("route"),
                if (one.isNull("scope")) null else requireNotNull(LocalArchiveRule.decode(one.getString("scope"))),
                one.getBoolean("unmetered"), one.getBoolean("charging"), one.getLong("since"),
                (0 until seen.length()).mapTo(LinkedHashSet()) { seen.getString(it) },
                if (one.isNull("problem")) null else one.getString("problem"), one.getString("id"),
                FolderDeliveryRecord.Files.valueOf(one.optString("files", FolderDeliveryRecord.Files.ALL.name)), one.optBoolean("plex"))
        }
    }
}
