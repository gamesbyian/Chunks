package io.github.gamesbyian.chunks.exports

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.SharedSignInCopies
import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness
import io.github.gamesbyian.chunks.storage.PinnedReadOnlyShare
import io.github.gamesbyian.chunks.storage.PrivateShareFiles
import io.github.gamesbyian.chunks.storage.syncDirectory
import io.github.gamesbyian.chunks.storage.writeAndSync
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Shares independently created diagnostic/snapshot bytes from app-private cache.
 * It NEVER opens an Android picker-returned URI for writing, renames a foreign
 * destination, or deletes a pathname based on a saved journal. A receiving app
 * controls its own final Save operation after the user's explicit share choice.
 *
 * The cache is private to this app's UID. No promise of resilience against
 * malicious code running with the same UID which can rename its parent root.
 */
class OwnedDiagnosticExportProvider : ContentProvider() {
    companion object {
        private const val MAX_BYTES = 64 * 1024 * 1024
        private val VALID_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._() -]{0,159}\\.(json|chunksnap|torrent|txt|atom)")

        fun authority(context: Context) = context.packageName + ".owned-exports"
        fun folder(context: Context) = File(context.cacheDir, "owned-diagnostic-exports")

        private fun mime(name: String) = when {
            name.endsWith(".chunksnap") -> "application/octet-stream"
            name.endsWith(".json") -> "application/json"
            name.endsWith(".atom") -> "application/atom+xml"
            name.endsWith(".torrent") -> "application/x-bittorrent"
            name.endsWith(".txt") -> "text/plain"
            else -> null
        }

        internal fun prepare(context: Context, name: String, bytes: ByteArray): PreparedExport {
            require(VALID_NAME.matches(name) && bytes.isNotEmpty() && bytes.size <= MAX_BYTES) {
                tr("exports.owned_diagnostic_export_provider.invalid_diagnostic_export", "Invalid diagnostic export")
            }
            val root = PrivateShareFiles.prepare(folder(context))
            // A process can live for days, so app start alone would leave an old copy with passwords here.
            SharedSignInCopies.retire(context)
            // The random suffix prevents misleading reuse across simultaneous
            // exports, while CREATE_NEW is the actual no-replace protection.
            // The provider also validates the *generated* basename on every
            // read. Reserve 33 characters for the hyphen and 128-bit UUID;
            // otherwise a valid 160-character input can create an unreadable URI.
            val stem = name.substringBeforeLast('.').take(127)
            val extension = name.substringAfterLast('.')
            for (attempt in 0 until 16) {
                val unique = "${stem}-" + UUID.randomUUID().toString().replace("-", "") +
                    "." + extension
                check(VALID_NAME.matches(unique)) { tr("exports.owned_diagnostic_export_provider.export_name_is_not_round_trip_safe",
                    "Export name is not round-trip safe") }
                val file = root.resolve(unique)
                val channel = try {
                    FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
                } catch (_: FileAlreadyExistsException) { continue }
                var prepared: PreparedExport? = null
                try {
                    channel.use { out ->
                        val uri = PrivateShareFiles.uri(authority(context), unique)
                        val key = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
                        prepared = OwnedPreparedExport(uri, file, key)
                        out.writeAndSync(bytes)
                        out.position(0)
                        // The channel belongs to this block. Read the exact
                        // written bytes and EOF from the same pinned object.
                        if (!IndependentReadbackWitness.matchesBytes(Channels.newInputStream(out), bytes))
                            throw IOException(tr("exports.owned_diagnostic_export_provider.export_bytes_failed_independent_descriptor_readback",
                                "Export bytes failed independent descriptor readback"))
                    }
                    syncDirectory(root)
                    SharedSignInCopies.prepared(context, unique)
                    return requireNotNull(prepared)
                } catch (failure: IOException) {
                    try { prepared?.close() } catch (cleanup: IOException) { failure.addSuppressed(cleanup) }
                    throw failure
                }
            }
            throw IOException(tr("exports.owned_diagnostic_export_provider.could_not_exclusively_create_export_output",
                "Could not exclusively create export output"))
        }
    }

    /** Only the creator can discard this pending, never-shared cache object. */
    internal interface PreparedExport : AutoCloseable {
        val uri: Uri
        fun handoff(): Uri
    }

    private class OwnedPreparedExport(
        override val uri: Uri, private val file: Path, private val key: Any?
    ) : PreparedExport {
        private var handedOff = false

        @Synchronized
        override fun handoff(): Uri {
            handedOff = true
            return uri
        }

        @Synchronized
        override fun close() {
            if (handedOff || !Files.isDirectory(file.parent, LinkOption.NOFOLLOW_LINKS)) return
            val current = try { Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
                catch (_: java.nio.file.NoSuchFileException) { return }
            if (key == null || !current.isRegularFile || current.fileKey() != key)
                throw IOException(tr("exports.owned_diagnostic_export_provider.pending_export_identity_could_not_be_confirmed",
                    "Pending export identity could not be confirmed"))
            Files.delete(file)
        }
    }

    private fun ownedFile(uri: Uri): File {
        val ctx = requireNotNull(context)
        val file = PrivateShareFiles.file(uri, authority(ctx), folder(ctx)) {
            VALID_NAME.matches(it) && mime(it) != null
        }
        if (SharedSignInCopies.expired(file)) {
            file.delete()
            throw FileNotFoundException(tr("exports.owned_diagnostic_export_provider.this_copy_has_expired",
                "This copy has expired. Share it from Chunks again."))
        }
        return file
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException(tr("exports.owned_diagnostic_export_provider.export_documents_are_read_only",
            "Export documents are read-only"))
        return PinnedReadOnlyShare.open(ownedFile(uri))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        return PinnedReadOnlyShare.query(ownedFile(uri), projection)
    }

    override fun getType(uri: Uri): String {
        return mime(PinnedReadOnlyShare.verifiedName(ownedFile(uri))) ?: throw FileNotFoundException()
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
