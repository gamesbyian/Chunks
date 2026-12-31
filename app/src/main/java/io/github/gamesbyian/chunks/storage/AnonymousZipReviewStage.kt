package io.github.gamesbyian.chunks.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** Linux asm-generic O_TMPFILE = (__O_TMPFILE | O_DIRECTORY). */
internal fun openAnonymousDiskFile(privateCache: File) = Os.open(privateCache.absolutePath,
    0x410000 or OsConstants.O_RDWR or OsConstants.O_CLOEXEC, 0x180)

/**
 * A disposable ZIP verification file with NO directory entry, no filename to
 * replace, and no pathname deletion. The pinned descriptor owns the anonymous
 * inode for the entire ZIP reader lifetime. Closing it releases staging bytes.
 *
 * Linux O_TMPFILE is attempted on the app-private cache filesystem (API29+).
 * On API30+, a memfd is an alternative if O_TMPFILE is unavailable. An
 * unsupported environment fails closed; never fall back to a named temporary
 * file or reopen a created pathname for truncating output.
 *
 * /proc/self/fd/<fd> is a capability path to the still-open anonymous inode.
 * Consumers must use [use] and must NOT retain [file] after [close]. The
 * resulting File works only when that Android kernel permits reopening the
 * process-owned FD through /proc. Independent API29/35 proof is mandatory.
 */
internal class AnonymousZipReviewStage private constructor(
    private val pinned: ParcelFileDescriptor,
    val file: File,
    val copiedBytes: Long,
    val sha256: String?
) : Closeable {
    override fun close() = pinned.close()

    class TooLarge : IOException(tr("storage.anonymous_zip_review_stage.zip_review_exceeds_permitted_staging_bytes",
        "ZIP review exceeds permitted staging bytes"))
    class Stalled : IOException(tr("storage.anonymous_zip_review_stage.zip_input_stream_made_no_progress",
        "ZIP input stream made no progress"))

    companion object {
        private const val MFD_CLOEXEC_LINUX = 0x0001

        /** No named objects are ever created by this method. */
        fun stage(
            resolver: ContentResolver,
            sourceUri: Uri,
            privateCache: File,
            maxBytes: Long,
            cancelled: () -> Boolean = { false },
            captureDigest: Boolean = false
        ): AnonymousZipReviewStage {
            require(maxBytes > 0)
            if (sourceUri.scheme != "content")
                throw IOException(tr("storage.anonymous_zip_review_stage.only_android_document_sources_can_be_inspected",
                    "Only Android document sources can be inspected"))
            return stage(privateCache, maxBytes, cancelled, captureDigest) {
                resolver.openInputStream(sourceUri) ?: throw IOException(tr("storage.anonymous_zip_review_stage.android_could_not_read_the_selected_document",
                    "Android could not read the selected document"))
            }
        }

        /** A member may be staged from an already pinned archive's checked stream. */
        fun stage(
            privateCache: File,
            maxBytes: Long,
            cancelled: () -> Boolean,
            captureDigest: Boolean = false,
            source: () -> InputStream
        ): AnonymousZipReviewStage {
            require(maxBytes > 0)
            if (!privateCache.isDirectory ||
                java.nio.file.Files.isSymbolicLink(privateCache.toPath()))
                throw IOException(tr("storage.anonymous_zip_review_stage.private_review_cache_is_unavailable",
                    "Private review cache is unavailable"))

            val descriptor = openAnonymous(privateCache)
            var transferred = false
            try {
                val buffer = ByteArray(32 * 1024)
                val digest = if (captureDigest) MessageDigest.getInstance("SHA-256") else null
                var total = 0L
                source().use { input ->
                    while (true) {
                        if (cancelled() || Thread.currentThread().isInterrupted)
                            throw IOException(tr("storage.anonymous_zip_review_stage.zip_review_was_cancelled_or_interrupted",
                                "ZIP review was cancelled or interrupted"))
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) throw Stalled()
                        if (count.toLong() > maxBytes - total)
                            throw TooLarge()
                        var offset = 0
                        while (offset < count) {
                            val n = Os.write(descriptor.fileDescriptor, buffer, offset, count - offset)
                            if (n <= 0) throw IOException(tr("storage.anonymous_zip_review_stage.anonymous_staging_write_stopped_making_progress",
                                "Anonymous staging write stopped making progress"))
                            offset += n
                        }
                        digest?.update(buffer, 0, count)
                        total += count
                    }
                }
                if (cancelled() || Thread.currentThread().isInterrupted)
                    throw IOException(tr("storage.anonymous_zip_review_stage.zip_review_was_cancelled_or_interrupted",
                        "ZIP review was cancelled or interrupted"))
                Os.fsync(descriptor.fileDescriptor)
                val stat = Os.fstat(descriptor.fileDescriptor)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0L)
                    throw IOException(tr("storage.anonymous_zip_review_stage.review_staging_is_not_an_anonymous_unlinked",
                        "Review staging is not an anonymous, unlinked regular file"))
                // Verify that the /proc capability path reopens the same
                // anonymous object, without following any user-controlled
                // directory entry. Do not validate ZIP contents here: the
                // existing inventory must still classify malformed archives
                // as a normal read-only BLOCKED verdict.
                val view = File("/proc/self/fd/${descriptor.fd}")
                val readonly = Os.open(view.absolutePath,
                    OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or
                        OsConstants.O_NONBLOCK, 0)
                try {
                    val observed = Os.fstat(readonly)
                    if (!OsConstants.S_ISREG(observed.st_mode) ||
                        observed.st_dev != stat.st_dev || observed.st_ino != stat.st_ino)
                        throw IOException(tr("storage.anonymous_zip_review_stage.anonymous_zip_identity_changed_during_readback",
                            "Anonymous ZIP identity changed during readback"))
                } finally {
                    Os.close(readonly)
                }
                val sha256 = digest?.digest()?.toHexString()
                val staged = AnonymousZipReviewStage(descriptor, view, total, sha256)
                transferred = true
                return staged
            } catch (e: ErrnoException) {
                throw IOException(tr("storage.anonymous_zip_review_stage.anonymous_zip_staging_is_unsupported_or_failed",
                    "Anonymous ZIP staging is unsupported or failed"), e)
            } finally {
                if (!transferred) descriptor.close()
            }
        }

        private fun openAnonymous(privateCache: File): ParcelFileDescriptor {
            val fd = try {
                openAnonymousDiskFile(privateCache)
            } catch (tmpError: ErrnoException) {
                if (Build.VERSION.SDK_INT < 30) {
                    throw IOException(tr("storage.anonymous_zip_review_stage.this_android_filesystem_cannot_safely_stage_a",
                        "This Android filesystem cannot safely stage a ZIP anonymously"), tmpError)
                }
                try {
                    Os.memfd_create("chunks-zip-review", MFD_CLOEXEC_LINUX)
                } catch (memError: ErrnoException) {
                    throw IOException(tr("storage.anonymous_zip_review_stage.no_anonymous_zip_staging_capability_is_available",
                        "No anonymous ZIP staging capability is available"), memError)
                }
            }
            try {
                return ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
        }
    }
}
