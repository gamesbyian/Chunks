package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.net.Uri
import android.os.SystemClock
import android.system.Os
import android.webkit.MimeTypeMap
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.io.File
import java.io.FileDescriptor
import java.util.Locale
import java.util.UUID

/**
 * Process-memory-only, single-file read authority. Never starts a native
 * engine, makes a cache copy, exports a filesystem path or gives a recipient
 * arbitrary path authority. Initial scope deliberately excludes locked
 * profiles (even temporarily unlocked ones).
 */
internal object LocalPayloadAccess {
    const val MAX_BYTES = 64L * 1024 * 1024 * 1024
    const val TTL_MS = 10 * 60 * 1000L
    /** A file stays readable while an app keeps reading it, such as a film, up to this long. */
    const val READING_MAX_MS = 6 * 60 * 60 * 1000L
    private const val MAX_GRANTS = 8
    private const val MAX_READERS = 4

    /** One reviewed file. Issuing, expiry, privacy and revocation are the same for every kind. */
    internal sealed class Source(val revision: Int, internal val revocationEpoch: Any) {
        internal var issued = false
        abstract val name: String
        abstract val size: Long
        open val mime: String get() = mimeOf(name)
        abstract val privacyScope: String
        /** Memory-only check made as the grant is issued. */
        abstract fun issuable(): Boolean
    }

    internal fun mimeOf(name: String) = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "application/octet-stream"

    /**
     * One file of a transfer that is complete on its remote client, read from where its bytes were found.
     * [bytes] returns only data from pieces that match the torrent. [authorized] rechecks the saved route.
     */
    internal class Remote(
        override val name: String, override val size: Long, override val privacyScope: String,
        revision: Int, epoch: Any, val authorized: () -> Boolean, val bytes: (() -> Boolean) -> MediaByteSource
    ) : Source(revision, epoch) {
        override fun issuable() = true
    }

    /** Off main. Refused while the client's transfers are protected. */
    fun prepareRemote(context: Context, name: String, size: Long, privacyScope: String,
                      authorized: () -> Boolean, bytes: (() -> Boolean) -> MediaByteSource): Remote? {
        val epoch = currentRevocationEpoch()
        val revision = TransferPrivacyPolicyStore.revision
        if (size !in 0..MAX_BYTES || !privacyAllows(context, revision, privacyScope) || !authorized()) return null
        return Remote(name, size, privacyScope, revision, epoch, authorized, bytes)
    }

    internal class Prepared(
        val engine: LocalTorrentEngine,
        val review: LocalFileInspection.Review,
        val file: LocalTransferFile,
        val root: File,
        val source: File,
        val identity: LocalPinnedReadIdentity,
        revision: Int,
        revocationEpoch: Any
    ) : Source(revision, revocationEpoch) {
        override val name = file.path.substringAfterLast('/')
        override val size get() = file.sizeBytes
        override val privacyScope get() = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        override fun issuable() = engine.fileCopyGeneration(review.infoHash) == review.nativeToken
    }

    internal class Grant(val source: Source, val issuedAt: Long) {
        var expires = issuedAt + TTL_MS
        var readers = 0
    }

    private val grants = LinkedHashMap<String, Grant>()
    private var revocationEpoch = Any()

    @Synchronized
    private fun currentRevocationEpoch(): Any = revocationEpoch
    // Revoked/expired grants may still have open proxy descriptors. Count
    // them until onRelease; removing a token cannot free a reader slot.
    private var activeReaders = 0

    private fun privacyAllows(context: Context, revision: Int,
                              scope: String = TransferCollectionStore.LOCAL_ENGINE_SCOPE): Boolean = try {
        revision == TransferPrivacyPolicyStore.revision &&
            TransferPrivacyPolicyStore(context).mode(scope) == TransferLockMode.NEVER &&
            revision == TransferPrivacyPolicyStore.revision
    } catch (_: Exception) { false }

    /** Whether files of [scope] may be given to other apps at all. */
    fun unprotected(context: Context, scope: String) = privacyAllows(context, TransferPrivacyPolicyStore.revision, scope)

    fun available(context: Context) = privacyAllows(context, TransferPrivacyPolicyStore.revision)

    private fun reviewed(engine: LocalTorrentEngine, review: LocalFileInspection.Review,
                         file: LocalTransferFile): Boolean {
        val fresh = LocalFileInspection.review(engine, review.infoHash) ?: return false
        return fresh.sameOwner(review) &&
            fresh.files.singleOrNull { it.index == file.index } == file
    }

    private fun onDisk(root: File, file: LocalTransferFile) =
        LocalFileDiskCheck.check(root, listOf(file)).results.singleOrNull()?.status ==
            LocalFileDiskCheck.Status.PRESENT

    /** Off main. No URI is issued by an abandoned/cancelled preparation. */
    fun prepare(context: Context, engine: LocalTorrentEngine,
                review: LocalFileInspection.Review, file: LocalTransferFile,
                cancelled: () -> Boolean): Prepared? {
        val epoch = currentRevocationEpoch()
        val revision = TransferPrivacyPolicyStore.revision
        fun authorized() = !cancelled() && epoch === currentRevocationEpoch() &&
            privacyAllows(context, revision) && reviewed(engine, review, file)
        if (file !in review.files || file.sizeBytes !in 0..MAX_BYTES ||
            !authorized()) return null
        return try {
            if (!engine.flushCompletedForLibraryRead(review.infoHash, 30_000L) || !authorized()) return null
            val selected = File(review.savePath)
            if (!onDisk(selected, file)) return null
            val root = selected.canonicalFile
            val source = File(root, file.path)
            val fd = LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(source)
            try {
                val stat = Os.fstat(fd)
                val identity = LocalPinnedReadIdentity.from(stat)
                if (stat.st_size != file.sizeBytes || !identity.matches(Os.lstat(source.absolutePath)) ||
                    !onDisk(selected, file) || selected.canonicalFile != root || !authorized()) null
                else Prepared(engine, review.copy(files = listOf(file)), file, root, source, identity, revision, epoch)
            } finally { Os.close(fd) }
        } catch (_: Exception) { null }
    }

    fun authority(context: Context) = context.packageName + ".local-payload"

    @Synchronized
    fun issue(context: Context, prepared: Source): Uri? {
        // A preparation is authority for one handoff attempt, not a reusable grant factory.
        if (prepared.issued || prepared.revocationEpoch !== revocationEpoch) return null
        prepared.issued = true
        if (!prepared.issuable() || !privacyAllows(context, prepared.revision, prepared.privacyScope)) return null
        val now = SystemClock.elapsedRealtime()
        grants.entries.removeAll { now >= it.value.expires }
        // Opening another file ends the one that no app has read for the longest, never one that is being read.
        if (grants.size >= MAX_GRANTS)
            grants.remove((grants.entries.filter { it.value.readers == 0 }.minByOrNull { it.value.expires } ?: return null).key)
        val token = UUID.randomUUID().toString()
        grants[token] = Grant(prepared, now)
        return Uri.Builder().scheme("content").authority(authority(context)).appendPath(token).build()
    }

    private fun token(context: Context, uri: Uri): String? =
        uri.pathSegments.singleOrNull()?.takeIf {
            uri.scheme == "content" && uri.authority == authority(context) &&
                uri.query == null && uri.fragment == null &&
                it.matches(Regex("[0-9a-f-]{36}"))
        }

    @Synchronized
    fun lookup(context: Context, uri: Uri): Grant? {
        val id = token(context, uri) ?: return null
        val grant = grants[id] ?: return null
        if (SystemClock.elapsedRealtime() >= grant.expires ||
            !privacyAllows(context, grant.source.revision, grant.source.privacyScope)) {
            grants.remove(id)
            return null
        }
        return grant
    }

    fun revoke(context: Context, uri: Uri) {
        val id = token(context, uri) ?: return
        synchronized(this) { grants.remove(id) }
        // Removing the process-memory token is the authoritative denial;
        // platform grant cleanup is best effort and cannot resurrect access.
        try { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        catch (_: RuntimeException) { }
    }

    fun revokeAll(context: Context) {
        val ids = synchronized(this) {
            // Atomically retire both issued tokens and preparations that
            // started before this revocation, including a pending cache flush.
            revocationEpoch = Any()
            grants.keys.toList().also { grants.clear() }
        }
        ids.forEach { id ->
            val uri = Uri.Builder().scheme("content").authority(authority(context)).appendPath(id).build()
            revoke(context, uri)
        }
        // One "revoke temporary access" also ends every download preview grant.
        LocalPreviewAccess.revokeAll(context)
    }

    @Synchronized
    fun acquire(context: Context, uri: Uri): Grant? {
        val grant = lookup(context, uri) ?: return null
        if (activeReaders >= MAX_READERS) return null
        activeReaders++
        grant.readers++
        return grant
    }

    @Synchronized
    fun release(grant: Grant) {
        if (grant.readers > 0) {
            grant.readers--
            activeReaders--
        }
    }

    /** Exact grant, native generation, current file row and pinned identity.
     * A failed observation permanently removes this grant; no implicit rebind.
     */
    fun current(context: Context, uri: Uri, grant: Grant, fd: FileDescriptor? = null): Boolean {
        val source = grant.source
        if (source !is Prepared) {
            val valid = source is Remote && try {
                lookup(context, uri) === grant && source.authorized() && lookup(context, uri) === grant
            } catch (_: Exception) { false }
            if (!valid) revoke(context, uri)
            return valid
        }
        val valid = try {
            lookup(context, uri) === grant &&
                reviewed(source.engine, source.review, source.file) &&
                File(source.review.savePath).canonicalFile == source.root &&
                onDisk(File(source.review.savePath), source.file) &&
                source.identity.matches(Os.lstat(source.source.absolutePath)) &&
                (fd == null || source.identity.matches(Os.fstat(fd))) &&
                lookup(context, uri) === grant
        } catch (_: Exception) { false }
        if (!valid) revoke(context, uri)
        return valid
    }

    fun open(context: Context, uri: Uri, grant: Grant): FileDescriptor? {
        val source = grant.source as? Prepared ?: return null
        if (!current(context, uri, grant)) return null
        val fd = try { LocalSingleLibraryMediaStoreCopy.openPinnedRegularSource(source.source) }
            catch (_: Exception) { revoke(context, uri); return null }
        if (current(context, uri, grant, fd)) return fd
        Os.close(fd)
        return null
    }

    /** Reading a file keeps its grant alive. Every other check still runs on each read. */
    @Synchronized
    fun renew(grant: Grant) {
        if (SystemClock.elapsedRealtime() < grant.expires)
            grant.expires = minOf(SystemClock.elapsedRealtime() + TTL_MS, grant.issuedAt + READING_MAX_MS)
    }

    /** Narrow temporary Android read grant, never a file:// URI or write grant. */
    fun chooser(uri: Uri, mime: String, share: Boolean): Intent {
        val target = if (share) Intent(Intent.ACTION_SEND).setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
        else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        target.clipData = ClipData.newRawUri("Completed file", uri)
        target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(target, if (share) "Share file" else "Open with")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
