package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.checkedByteTotal
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only, bounded, same-client path-mapping check before typed Remove + data.
 *
 * Transmission, qBittorrent and Deluge delete the files of the job they are
 * asked about and never ask whether a cross-seeded sibling still needs them.
 * Local and rTorrent prove this inside their own adapters.
 *
 * Both scans must observe the reviewed target directory and the same complete
 * roster of registrations. Both compare overlapping directory trees and their
 * file mappings; a final inventory brackets the last file-list reads. This
 * narrows, but cannot eliminate, an external writer's race. Reported paths
 * are not independent filesystem evidence of hardlinks or symlink aliases.
 */
internal object ClientPayloadOverlap {
    const val MAX_SIBLINGS = 300

    val UNREADABLE: String get() = Refusal.UNREADABLE.deletion
    val CHANGED: String get() = Refusal.CHANGED.deletion
    val SHARED: String get() = Refusal.SHARED.deletion

    private enum class Refusal(private val delete: Message, private val rename: Message) {
        UNREADABLE(message("rpc.client_payload_overlap.could_not_check_this_clients_other_transfers",
            "Could not check this client's other transfers for shared files. Nothing was deleted"),
            message("rpc.client_payload_overlap.could_not_check_this_clients_other_transfers_2",
                "Could not check this client's other transfers for shared files. Nothing was renamed")),
        CHANGED(message("rpc.client_payload_overlap.this_clients_transfers_changed_while_checking_for",
            "This client's transfers changed while checking for shared files. Nothing was deleted"),
            message("rpc.client_payload_overlap.this_clients_transfers_changed_while_checking_for_2",
                "This client's transfers changed while checking for shared files. Nothing was renamed")),
        SHARED(message("rpc.client_payload_overlap.another_transfer_in_this_client_uses_some",
            "Another transfer in this client uses some of these files. Nothing was deleted"),
            message("rpc.client_payload_overlap.another_transfer_in_this_client_uses_one",
                "Another transfer in this client uses one of these names. Nothing was renamed")),
        TOO_MANY(message("rpc.client_payload_overlap.too_many_other_transfers_share_this_folder",
            "Too many other transfers share this folder to check their files. Nothing was deleted"),
            message("rpc.client_payload_overlap.too_many_other_transfers_share_this_folder_2",
                "Too many other transfers share this folder to check their files. Nothing was renamed"));
        val deletion get() = delete.text
        val renaming get() = rename.text
    }

    /** [address] is what the client's file list takes. For a v2 or hybrid job it is shortened, so it is used only between
     * inventories that hold the same complete registrations, which the roster keys name. */
    private data class Job(val directory: String, val address: String)

    private data class Scan(
        val targetFiles: List<ClientFile> = emptyList(),
        val layouts: Map<String, String> = emptyMap(),
        val refusal: Refusal? = null
    )

    /** Null only after two matching, disjoint observations of the reported mappings. */
    suspend fun refusal(client: TorrentClient, target: ClientTorrent): String? = check(client, target, null)?.deletion

    /**
     * The same check before a rename. [touches] says whether an absolute, lower-case path is one that the rename
     * takes away, creates or moves along with its folder.
     */
    suspend fun renameRefusal(client: TorrentClient, target: ClientTorrent, touches: (String) -> Boolean): String? =
        check(client, target, touches)?.renaming

    private suspend fun check(client: TorrentClient, target: ClientTorrent, touches: ((String) -> Boolean)?): Refusal? {
        try {
            val exact = ClientHashes.requireHash(target.hash)
            val reviewed = safeDirectory(target.downloadDirectory) ?: return Refusal.UNREADABLE
            val initial = inventory(client) ?: return Refusal.UNREADABLE
            // A v2 or hybrid job is listed under its complete registration, never its shortened address.
            val own = key(target)
            if (initial[own]?.directory != reviewed) return Refusal.CHANGED
            val first = scan(client, exact, own, reviewed, initial, touches)
            first.refusal?.let { return it }

            val confirming = inventory(client) ?: return Refusal.UNREADABLE
            if (confirming != initial) return Refusal.CHANGED
            val second = scan(client, exact, own, reviewed, confirming, touches)
            second.refusal?.let { return it }
            if (first.targetFiles != second.targetFiles || first.layouts != second.layouts) return Refusal.CHANGED

            // A registration or directory change during the last file reads is
            // also a refusal, not permission to operate on the earlier target.
            val final = inventory(client) ?: return Refusal.UNREADABLE
            return if (final == initial) null else Refusal.CHANGED
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Refusal.UNREADABLE
        }
    }

    /**
     * What deleting one transfer's files would free, for the person to read before confirming. [received] counts the
     * bytes the client says these files hold; [shared] is the part that the [users] transfers also use. [complete] is
     * false when some overlapping transfer could not be compared. This never replaces [refusal], which runs again.
     */
    data class Space(val files: Int, val received: Long, val shared: Long, val users: List<String>, val complete: Boolean,
        val free: Long?)

    /** One bounded read, or null when the client did not report enough. */
    suspend fun space(client: TorrentClient, hash: String): Space? {
        return try {
            val exact = ClientHashes.requireHash(hash)
            val rows = client.torrents()
            val registration = (client as? QBittorrentRegisteredView)?.registration
            val target = rows.singleOrNull { it.hash.equals(exact, true) && it.reportedBep52 == registration }
            val directory = safeDirectory(target?.downloadDirectory)
            if (target == null || directory == null) return null
            val held = LinkedHashMap<String, Long>()
            val targetFiles = client.files(exact)
            if (!validPaths(targetFiles)) return null
            for (file in targetFiles) {
                if (held.putIfAbsent(full(directory, file.path), file.completedBytes ?: file.sizeBytes) != null)
                    return null
            }
            val received = held.values.checkedByteTotal { it } ?: return null
            var complete = true
            val shared = HashSet<String>()
            val users = ArrayList<String>()
            val near = rows.mapNotNull { row ->
                val other = safeDirectory(row.downloadDirectory)
                if (other == null) complete = false
                if (row !== target && other != null && (nested(directory, other) || nested(other, directory)))
                    row to other
                else null
            }
            if (near.size > MAX_SIBLINGS) complete = false
            else for ((row, other) in near) {
                val files = try { client.files(ClientHashes.requireHash(row.hash)) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                if (!validPaths(files)) { complete = false; continue }
                var overlaps = false
                for (file in files) {
                    val path = full(other, file.path)
                    if (path in held) {
                        shared += path
                        overlaps = true
                    }
                }
                if (overlaps) users += row.name
            }
            val free = try { client.freeSpaceFor(exact) }
                catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val sharedBytes = shared.checkedByteTotal { held.getValue(it) } ?: return null
            Space(held.size, received, sharedBytes, users, complete, free)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun inventory(client: TorrentClient): Map<String, Job>? {
        val jobs = mutableMapOf<String, Job>()
        for (row in client.torrents()) {
            val hash = key(row)
            val directory = safeDirectory(row.downloadDirectory) ?: return null
            if (jobs.put(hash, Job(directory, ClientHashes.requireHash(row.hash))) != null) return null
        }
        return jobs
    }

    private fun key(row: ClientTorrent): String =
        row.reportedBep52?.let { "bep52:${it.identity.encode()}:${it.addedSeconds}" } ?: ClientHashes.requireHash(row.hash)

    private suspend fun scan(
        client: TorrentClient, targetHash: String, targetKey: String, targetDirectory: String,
        jobs: Map<String, Job>, touches: ((String) -> Boolean)?
    ): Scan {
        val targetFiles = client.files(targetHash)
        if (layoutSignature(targetFiles) == null) return Scan(refusal = Refusal.UNREADABLE)
        val selected = if (touches == null) targetFiles.mapTo(HashSet()) { full(targetDirectory, it.path) } else emptySet()
        val siblings = jobs.filter { (hash, job) ->
            hash != targetKey &&
                (nested(targetDirectory, job.directory) || nested(job.directory, targetDirectory))
        }
        if (siblings.size > MAX_SIBLINGS) return Scan(refusal = Refusal.TOO_MANY)
        val layouts = mutableMapOf<String, String>()
        for ((hash, job) in siblings) {
            val (directory, address) = job
            val otherFiles = client.files(address)
            val layout = layoutSignature(otherFiles) ?: return Scan(refusal = Refusal.UNREADABLE)
            if (otherFiles.any { row -> full(directory, row.path).let { touches?.invoke(it) ?: (it in selected) } }) return Scan(refusal = Refusal.SHARED)
            layouts[hash] = layout
        }
        return Scan(targetFiles, layouts)
    }

    /** Retain only bounded digests of sibling rosters between scans, not their full inventories.
     * Progress/priority changes do not change a sibling's physical mapping. A missing metadata
     * roster, duplicate index, negative length or unsafe pathname cannot prove non-overlap. */
    private fun layoutSignature(files: List<ClientFile>): String? {
        if (!validPaths(files)) return null
        val digest = MessageDigest.getInstance("SHA-256")
        for (file in files.sortedBy { it.index }) {
            // Control characters (including newline) cannot occur in a validated path.
            digest.update("${file.index}:${file.sizeBytes}:${file.path}\n".toByteArray(Charsets.UTF_8))
        }
        return digest.digest().toHexString()
    }

    private fun validPaths(files: List<ClientFile>) =
        files.isNotEmpty() && ClientFileLayout.validRoster(files) && files.all { safeRelativePath(it.path) }

    fun full(directory: String, path: String) =
        (directory.trimEnd('/') + "/" + path).lowercase(Locale.ROOT)

    // Use the same conservative case-folding for directory ancestry and file
    // equality, so a possible case-insensitive alias cannot bypass the scan.
    private fun nested(path: String, ancestor: String): Boolean {
        val p = path.lowercase(Locale.ROOT)
        val a = ancestor.lowercase(Locale.ROOT)
        return a == "/" || p == a || p.startsWith("$a/")
    }

    private fun safeDirectory(path: String?): String? {
        if (path == null || !path.startsWith("/") || path.startsWith("//") || path.length > 4096 ||
            path.any { it.isISOControl() || it == '\\' }) return null
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        if (normalized != "/" && normalized.removePrefix("/").split('/').any {
                it.isEmpty() || it == "." || it == ".."
            }) return null
        return normalized
    }

    private fun safeRelativePath(path: String): Boolean =
        path.isNotBlank() && !path.startsWith("/") && path.length <= 4096 &&
            path.none { it.isISOControl() || it == '\\' } &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }
}
