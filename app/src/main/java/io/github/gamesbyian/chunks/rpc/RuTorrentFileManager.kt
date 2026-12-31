package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Separate, exact-tenant ruTorrent File Manager capability.
 * Only the typed newDirectory command is allowed; never generic file operations
 * or rTorrent execute.*, and no directory is created merely by opening Add.
 */
internal sealed interface RemoteFolderCreateCapability {
    data class Ready(val root: String) : RemoteFolderCreateCapability
    data class Unavailable(val reason: Reason) : RemoteFolderCreateCapability
    enum class Reason { NOT_INSTALLED, ACCESS_DENIED, ROOT_MISMATCH, INCOMPLETE_PARENT, CANNOT_VERIFY }
}

internal sealed interface RemoteFolderCreateOutcome {
    data class Created(val path: String) : RemoteFolderCreateOutcome
    data object AlreadyExists : RemoteFolderCreateOutcome
    data object Refused : RemoteFolderCreateOutcome
    data object Uncertain : RemoteFolderCreateOutcome
}

/** Independent, non-mutating status of one reviewed child path.
 * INCONSISTENT never authorizes retry or a claim of physical creation.
 */
internal enum class RemoteFolderReadback {
    VERIFIED_DIRECTORY, NOT_PRESENT, INCONSISTENT, CANNOT_VERIFY
}

/** Fixed, path-free read-only witness: never grants permission to write. */
internal enum class RemoteFolderPresence {
    BOTH_DIRECTORIES, BOTH_ABSENT, BROWSER_ONLY, FILE_MANAGER_ONLY,
    FILE_MANAGER_NON_DIRECTORY
}

/** Directional, path-free inventory evidence. A shared child is a real typed FM folder,
 * not a symlink or non-directory row. An empty 200 listing alone proves little:
 * upstream File Manager's shell-backed find does not check the exit status.
 */
internal data class RemoteFolderInventoryComparison(
    val browserDirectories: Int,
    val fileManagerDirectories: Int,
    val sharedDirectories: Int
)

internal fun folderInventoryComparison(
    browserFolders: Collection<String>, fileManagerEntries: Set<String>
): RemoteFolderInventoryComparison {
    return RemoteFolderInventoryComparison(
        browserFolders.size,
        fileManagerEntries.count { it.length > 1 && it.endsWith("/") },
        browserFolders.count { it.isNotEmpty() && "$it/" in fileManagerEntries }
    )
}

/** Classify two independent directory witnesses without exposing a tenant path. */
internal fun folderPresence(
    inBrowser: Boolean, inFileManager: Boolean, nonDirectoryEntry: Boolean
): RemoteFolderPresence = when {
    inBrowser && inFileManager -> RemoteFolderPresence.BOTH_DIRECTORIES
    nonDirectoryEntry -> RemoteFolderPresence.FILE_MANAGER_NON_DIRECTORY
    inBrowser -> RemoteFolderPresence.BROWSER_ONLY
    inFileManager -> RemoteFolderPresence.FILE_MANAGER_ONLY
    else -> RemoteFolderPresence.BOTH_ABSENT
}

internal object RuTorrentFileManager {
    private const val MAX_RESPONSE_BYTES = 64_000
    private val formType = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
    private data class Reply(val code: Int, val body: String, val challenges: List<String>)
    private val encodedByte = Regex("%[0-9A-Fa-f]{2}")
    private data class Verified(val parentPath: String, val challenges: List<String>)
    private data class ParentContents(val browserFolders: List<String>, val typedEntries: Set<String>) {
        fun presence(child: String) = folderPresence(child in browserFolders, "$child/" in typedEntries, child in typedEntries)
    }
    private data class CreateRequest(val parentPath: String, val body: JSONObject, val authorization: String?)
    private sealed interface Configuration {
        data class Accepted(val value: Verified) : Configuration
        data class Rejected(val reason: RemoteFolderCreateCapability.Reason) : Configuration
    }

    fun endpoint(rpc: URI): URI? =
        RuTorrentDirectoryListing.endpoint(rpc)?.let {
            URI.create(it.toString().removeSuffix("_getdir/listdir.php") +
                "filemanager/action.php")
        }

    fun validLeaf(name: String): Boolean =
        name.length in 1..120 && name.trim() == name && name.isNotBlank() &&
            name != "." && name != ".." && name.none {
                it == '/' || it == '\\' || it.code < 32 || it.code == 127
            } && !encodedByte.containsMatchIn(name)

    private fun relative(root: String, absolute: String): String? {
        val canonicalRoot = RuTorrentDirectoryListing.canonical(root) ?: return null
        val canonicalPath = RuTorrentDirectoryListing.canonical(absolute) ?: return null
        if (canonicalRoot == "/" ||
            !RuTorrentDirectoryListing.contains(canonicalRoot, canonicalPath)) return null
        return canonicalPath.removePrefix(canonicalRoot).trimStart('/')
    }

    private suspend fun post(uri: URI, account: String, json: JSONObject, authorization: String?): Reply {
        val encoded = "action=" + URLEncoder.encode(json.toString(), Charsets.UTF_8.name())
        return ClientRpcHttp.exchange(uri, account, "POST", encoded.toByteArray(Charsets.UTF_8), formType,
            mapOf("Accept" to "application/json", "Authorization" to authorization), timeoutMs = 7_000) { response ->
            val status = response.code
            val challenges = if (status == 401)
                response.headers("WWW-Authenticate").take(8).filter { it.length <= 8192 }
            else emptyList()
            val body = if (status == 200) {
                val result = response.body.byteStream().readAtMost(MAX_RESPONSE_BYTES + 1)
                if (result.size > MAX_RESPONSE_BYTES) throw IOException(tr("rpc.ru_torrent_file_manager.oversized_file_manager_response",
                    "Oversized File Manager response"))
                result.toString(Charsets.UTF_8)
            } else ""
            Reply(status, body, challenges)
        }
    }

    /** Read-only typed API calls can retry once after HTTP authentication; writes cannot. */
    private suspend fun read(
        endpoint: URI, credentials: RemoteCredentials, json: JSONObject
    ): Reply {
        val first = post(endpoint, credentials.username, json, null)
        if (first.code != 401 || credentials.username.isBlank()) return first
        val authorization = HttpRpcAuthorization.fromChallenge(
            first.challenges, credentials, "POST", endpoint.rawPath.orEmpty())
        val response = post(endpoint, credentials.username, json, authorization)
        return if (response.code == 200) response.copy(challenges = first.challenges) else response
    }

    private suspend fun readDirectory(endpoint: URI, credentials: RemoteCredentials, path: String): Reply =
        read(endpoint, credentials, JSONObject().put("method", "listDirectory")
            .put("dir", path.ifEmpty { "/" }))

    private suspend fun browserFolders(rpc: URI, credentials: RemoteCredentials, path: String): List<String>? =
        (RuTorrentDirectoryListing.read(rpc, credentials, path) as? RemoteDirectoryLookup.Ready)
            ?.page?.takeIf { it.path == path }?.folders

    private suspend fun readParentContents(
        rpc: URI, endpoint: URI, credentials: RemoteCredentials, parent: String, parentPath: String
    ): ParentContents? {
        val browser = browserFolders(rpc, credentials, parent) ?: return null
        val typed = readDirectory(endpoint, credentials, parentPath)
        val entries = if (typed.code == 200) directoryNames(typed.body) else null
        return entries?.let { ParentContents(browser, it) }
    }

    /** Resolve and prove the typed path to the selected parent once from the File Manager homedir. */
    private suspend fun verifyParent(
        endpoint: URI, credentials: RemoteCredentials, browserRoot: String, parent: String
    ): Configuration {
        val result = read(endpoint, credentials,
            JSONObject().put("method", "getConfig"))
        val reason = when (result.code) {
            404, 405 -> RemoteFolderCreateCapability.Reason.NOT_INSTALLED
            401, 403, 407 -> RemoteFolderCreateCapability.Reason.ACCESS_DENIED
            200 -> null
            else -> RemoteFolderCreateCapability.Reason.CANNOT_VERIFY
        }
        if (reason != null) return Configuration.Rejected(reason)
        val response = try {
            ExactRpcJson.objectBody(result.body)
        } catch (_: IOException) {
            return Configuration.Rejected(RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
        }
        if (response.has("error") || response.has("errcode"))
            return Configuration.Rejected(RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
        val fileRoot = (response.opt("homedir") as? String)?.let(RuTorrentDirectoryListing::canonical)
            ?: return Configuration.Rejected(RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
        // _getdir may start below the configured homedir. Require both the browser
        // anchor and the selected parent to be reached by real directory rows.
        if (relative(fileRoot, browserRoot) == null || !RuTorrentDirectoryListing.contains(browserRoot, parent))
            return Configuration.Rejected(RemoteFolderCreateCapability.Reason.ROOT_MISMATCH)
        val parentPath = relative(fileRoot, parent)
            ?: return Configuration.Rejected(RemoteFolderCreateCapability.Reason.ROOT_MISMATCH)
        var walked = ""
        for (segment in parentPath.split('/')) {
            if (segment.isEmpty()) continue
            val listing = readDirectory(endpoint, credentials, walked)
            val entries = when (listing.code) {
                401, 403, 407 -> return Configuration.Rejected(RemoteFolderCreateCapability.Reason.ACCESS_DENIED)
                200 -> directoryNames(listing.body)
                else -> null
            } ?: return Configuration.Rejected(RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
            if (segment + "/" !in entries)
                return Configuration.Rejected(RemoteFolderCreateCapability.Reason.ROOT_MISMATCH)
            walked = if (walked.isEmpty()) segment else walked + "/" + segment
        }
        return Configuration.Accepted(Verified(parentPath, result.challenges))
    }

    /**
     * Create eligibility belongs to the currently viewed parent, not merely
     * to an installed File Manager plugin. On the real Seedhost account the
     * root has 250 browser directories but File Manager sees only 69; three
     * sampled small nested parents had complete agreement. Never imply New
     * folder is usable until the exact current parent has matching evidence.
     */
    suspend fun capability(
        rpc: URI, credentials: RemoteCredentials, observedRoot: String,
        selectedParent: String = observedRoot
    ): RemoteFolderCreateCapability = withContext(Dispatchers.IO) {
        val uri = endpoint(rpc) ?: return@withContext RemoteFolderCreateCapability.Unavailable(
            RemoteFolderCreateCapability.Reason.NOT_INSTALLED)
        val root = RuTorrentDirectoryListing.canonical(observedRoot)
            ?: return@withContext RemoteFolderCreateCapability.Unavailable(
                RemoteFolderCreateCapability.Reason.ROOT_MISMATCH)
        if (!RuTorrentDirectoryListing.contains(root, selectedParent))
            return@withContext RemoteFolderCreateCapability.Unavailable(
                RemoteFolderCreateCapability.Reason.ROOT_MISMATCH)
        try {
            val verified = when (val result = verifyParent(uri, credentials, root, selectedParent)) {
                is Configuration.Accepted -> result.value
                is Configuration.Rejected -> return@withContext RemoteFolderCreateCapability.Unavailable(result.reason)
            }
            val typedReply = readDirectory(uri, credentials, verified.parentPath)
            if (typedReply.code != 200) return@withContext RemoteFolderCreateCapability.Unavailable(
                when (typedReply.code) {
                    401, 403, 407 -> RemoteFolderCreateCapability.Reason.ACCESS_DENIED
                    404, 405 -> RemoteFolderCreateCapability.Reason.NOT_INSTALLED
                    else -> RemoteFolderCreateCapability.Reason.CANNOT_VERIFY
                })
            val entries = directoryNames(typedReply.body)
                ?: return@withContext RemoteFolderCreateCapability.Unavailable(
                    RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
            val browser = browserFolders(rpc, credentials, selectedParent)
                ?: return@withContext RemoteFolderCreateCapability.Unavailable(
                    RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
            val overlap = folderInventoryComparison(browser, entries)
            if (overlap.sharedDirectories != overlap.browserDirectories ||
                overlap.sharedDirectories != overlap.fileManagerDirectories)
                RemoteFolderCreateCapability.Unavailable(
                    RemoteFolderCreateCapability.Reason.INCOMPLETE_PARENT)
            else RemoteFolderCreateCapability.Ready(root)
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) {
              RemoteFolderCreateCapability.Unavailable(
                  RemoteFolderCreateCapability.Reason.CANNOT_VERIFY)
          }
    }

    /** File Manager uses '/' suffix for real directory rows; symlinks lack it. */
    internal fun directoryNames(body: String): Set<String>? = try {
        if (body.length !in 2..MAX_RESPONSE_BYTES) null
        else {
            val json = ExactRpcJson.objectBody(body)
            if (json.has("error") || json.has("errcode")) null
            else {
                val entries = json.getJSONArray("listing")
                if (entries.length() > 1024) null
                else buildSet {
                    for (index in 0 until entries.length()) {
                        // JSON getters may coerce scalars and a Set silently
                        // discards duplicate rows. Neither is acceptable as
                        // authoritative filesystem inventory evidence.
                        val name = entries.getJSONObject(index).opt("name") as? String
                            ?: throw IOException(tr("rpc.ru_torrent_file_manager.file_manager_name_is_not_a_string",
                                "File Manager name is not a string"))
                        if (name.length !in 1..255 ||
                            name.any { it.code < 32 || it.code == 127 } ||
                            !add(name)) throw IOException(tr("rpc.ru_torrent_file_manager.ambiguous_file_manager_listing",
                                "Ambiguous File Manager listing"))
                    }
                }
            }
        }
    } catch (_: Exception) { null }

    /**
     * Read-only reconciliation after an uncertain one-shot mkdir. Uses the
     * independently typed File Manager listing AND the exact-account _getdir
     * listing. Neither reads bytes, mutates files, nor relies on a POST receipt.
     */
    suspend fun observeChild(
        rpc: URI, credentials: RemoteCredentials, observedRoot: String,
        parent: String, child: String,
        onPresence: ((RemoteFolderPresence) -> Unit)? = null,
        onInventory: ((RemoteFolderInventoryComparison) -> Unit)? = null
    ): RemoteFolderReadback = withContext(Dispatchers.IO) {
        if (!validLeaf(child) || relative(observedRoot, parent) == null)
            return@withContext RemoteFolderReadback.CANNOT_VERIFY
        val endpoint = endpoint(rpc) ?: return@withContext RemoteFolderReadback.CANNOT_VERIFY
        try {
            val verified = (verifyParent(endpoint, credentials, observedRoot, parent) as? Configuration.Accepted)
                ?.value ?: return@withContext RemoteFolderReadback.CANNOT_VERIFY
            val observed = readParentContents(rpc, endpoint, credentials, parent, verified.parentPath)
                ?: return@withContext RemoteFolderReadback.CANNOT_VERIFY
            if (onInventory != null) onInventory(folderInventoryComparison(observed.browserFolders, observed.typedEntries))
            val presence = observed.presence(child)
            onPresence?.invoke(presence)
            when (presence) {
                RemoteFolderPresence.BOTH_DIRECTORIES -> RemoteFolderReadback.VERIFIED_DIRECTORY
                RemoteFolderPresence.BOTH_ABSENT -> RemoteFolderReadback.NOT_PRESENT
                else -> RemoteFolderReadback.INCONSISTENT
            }
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { RemoteFolderReadback.CANNOT_VERIFY }
    }

    /**
     * Explicit one-child mutation, with fresh exact-root check and read-only
     * corroboration of every parent component. No retry after dispatch. The
     * PHP provider may use mkdir -p internally; verifying an existing parent
     * means Chunks never intentionally asks it to create missing ancestors.
     */
    suspend fun create(
        rpc: URI, credentials: RemoteCredentials, root: String,
        parent: String, name: String
    ): RemoteFolderCreateOutcome = withContext(Dispatchers.IO) {
        val endpoint = endpoint(rpc) ?: return@withContext RemoteFolderCreateOutcome.Refused
        // Restrict the reviewed target to the browser-observed root even if
        // File Manager's own validated root is an ancestor of that tree.
        if (relative(root, parent) == null) return@withContext RemoteFolderCreateOutcome.Refused
        if (!validLeaf(name)) return@withContext RemoteFolderCreateOutcome.Refused
        val confirmedPath = if (parent == "/") "/" + name else parent + "/" + name
        val request = try {
            val verified = (verifyParent(endpoint, credentials, root, parent) as? Configuration.Accepted)
                ?.value ?: return@withContext RemoteFolderCreateOutcome.Refused
            val rel = verified.parentPath
            val target = if (rel.isEmpty()) name else rel + "/" + name
            // Cross-check this actual parent with _getdir before any mutation.
            val before = browserFolders(rpc, credentials, parent) ?: return@withContext RemoteFolderCreateOutcome.Refused
            if (name in before) return@withContext RemoteFolderCreateOutcome.AlreadyExists
            val parentList = readDirectory(endpoint, credentials, rel)
            val parentEntries = if (parentList.code == 200)
                directoryNames(parentList.body) else null
            if (parentEntries == null) return@withContext RemoteFolderCreateOutcome.Refused
            // A partial positive File Manager list is not a complete witness:
            // actual Seedhost readback saw 250 _getdir directories but only
            // 69 typed File Manager directories, all shared. In that condition
            // we cannot establish a fresh child after a write, and must not
            // dispatch a write that cannot be independently verified.
            // Refuse any parent with non-identical real-directory inventories,
            // including browser-followed symlinks and extra FM-only entries.
            val overlap = folderInventoryComparison(before, parentEntries)
            if (overlap.sharedDirectories != overlap.browserDirectories ||
                overlap.sharedDirectories != overlap.fileManagerDirectories)
                return@withContext RemoteFolderCreateOutcome.Refused
            if (name in parentEntries || name + "/" in parentEntries)
                return@withContext RemoteFolderCreateOutcome.AlreadyExists

            // Only a user-initiated create may reach this point. Never submit
            // again after 401, timeout, cancellation or malformed receipt.
            // Digest Authorization includes a nonce-count/client nonce pair.
            // The header used for getConfig may have been consumed already.
            // Construct a FRESH write authorization from the verified, same-
            // endpoint challenge before dispatch; never retry the mutation.
            val writeAuthorization = verified.challenges.takeIf { it.isNotEmpty() }?.let {
                HttpRpcAuthorization.fromChallenge(it, credentials, "POST", endpoint.rawPath.orEmpty())
            }
            CreateRequest(rel, JSONObject().put("method", "newDirectory").put("target", target), writeAuthorization)
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { return@withContext RemoteFolderCreateOutcome.Refused }

        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val reply = try {
            post(endpoint, credentials.username, request.body, request.authorization)
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { null }

        // Check both read-only witnesses even after a lost acknowledgement. _getdir follows
        // symlinks, so its directory alone cannot establish this child's physical type.
        val bothServicesSeeDirectory = try {
            readParentContents(rpc, endpoint, credentials, parent, request.parentPath)?.presence(name) ==
                RemoteFolderPresence.BOTH_DIRECTORIES
        } catch (cancel: CancellationException) { throw cancel }
          catch (_: Exception) { false }
        // A folder observed after a lost/failed acknowledgment might have been
        // created by a different actor. Two readbacks prove presence, but not
        // that this one write succeeded. Require an explicit successful receipt.
        val receipt = reply?.takeIf { it.code == 200 }?.let { response ->
            runCatching { ExactRpcJson.objectBody(response.body) }.getOrNull()
        }
        val error = receipt?.opt("error")
        val acknowledged = error == false && receipt?.has("errcode") == false
        if (bothServicesSeeDirectory && acknowledged)
            return@withContext RemoteFolderCreateOutcome.Created(confirmedPath)
        // The write may have reached the provider. Never automatically replay it.
        val explicitRefusal = error == true ||
            (error == null && exactWireInteger(receipt?.opt("errcode")) != null)
        if (explicitRefusal && !bothServicesSeeDirectory) RemoteFolderCreateOutcome.Refused
        else RemoteFolderCreateOutcome.Uncertain
    }
}
