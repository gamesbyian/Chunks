package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ZipMemberDescriptor
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.enums.AesVersion
import net.lingala.zip4j.model.enums.EncryptionMethod
import io.github.gamesbyian.chunks.l10n.tr

/** The members of one ZIP, whether or not some need a password. Each [Entry] opens to its decompressed bytes. */
internal class LocalZipMemberSource private constructor(
    val entries: List<Entry>, private val source: Closeable
) : Closeable by source {
    /**
     * [crc] is null only for AES members that omit it; their authentication code is checked at the end instead.
     * [copy] when the whole entry is already a private checked copy, as for the files of a RAR or 7z archive.
     */
    class Entry(val name: String, val directory: Boolean, val size: Long, val compressedSize: Long, val crc: Long?,
                val encrypted: Boolean, val copy: LocalZipInnerSets.Copy? = null, val open: () -> InputStream)

    companion object {
        const val MAX_PASSWORD = 128

        fun open(path: File, encrypted: Boolean, password: CharArray?): LocalZipMemberSource =
            if (encrypted) protected(path, password) else plain(path)

        private fun plain(path: File): LocalZipMemberSource {
            val zip = ZipFile(path)
            return LocalZipMemberSource(zip.entries().asSequence().map { entry ->
                Entry(entry.name, entry.isDirectory, entry.size, entry.compressedSize, entry.crc, false) { zip.getInputStream(entry) }
            }.toList(), zip)
        }

        private fun protected(path: File, password: CharArray?): LocalZipMemberSource {
            val zip = net.lingala.zip4j.ZipFile(path, password ?: CharArray(0)).apply { charset = Charsets.UTF_8 }
            return LocalZipMemberSource(headers(zip).map { header ->
                val crc = header.crc.takeUnless { header.isEncrypted && header.encryptionMethod == EncryptionMethod.AES &&
                    header.aesExtraDataRecord?.aesVersion == AesVersion.TWO }
                Entry(header.fileName, header.isDirectory, header.uncompressedSize, header.compressedSize, crc,
                    header.isEncrypted) { zip.getInputStream(header) }
            }, zip)
        }

        private fun headers(zip: net.lingala.zip4j.ZipFile): List<FileHeader> = zip.fileHeaders.onEach { header ->
            // An undecodable name must not be saved under a substitute.
            if (header.fileName.isNullOrEmpty() || '\uFFFD' in header.fileName) throw IOException(tr("local_zip_member_source.unreadable_zip_member_name",
                "Unreadable ZIP member name"))
        }

        fun describe(path: File): List<ZipMemberDescriptor> = protected(path, null).use { zip ->
            zip.entries.map { ZipMemberDescriptor(rawName = it.name, directory = it.directory,
                declaredSizeBytes = it.size.takeIf { size -> size >= 0 },
                compressedSizeBytes = it.compressedSize.takeIf { size -> size >= 0 }) }
        }
    }
}
