package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.SplitZip
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.ZipArchiveInventory
import io.github.gamesbyian.chunks.model.ZipCentralDirectoryTypes
import io.github.gamesbyian.chunks.model.ZipEntryPreflight
import io.github.gamesbyian.chunks.model.ZipPreflightLimits
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O052: one RAR, 7z or split ZIP archive whose volumes are spread over the ZIP files of one folder, as many releases are packed.
 * The volumes are copied out of the ZIPs privately, each checked, and then opened as the transfer's own volumes are.
 */
internal object LocalZipPack {
    const val MAX_ZIPS = LocalArchiveOutputManifest.MAX_RAR_VOLUMES
    val NOT_ONE: String get() = tr("local_zip_pack.these_zip_files_do_not_hold_exactly",
        "These ZIP files do not hold exactly one complete RAR, 7z or split ZIP archive between them.")

    /** The ZIPs of [file]'s own folder, in name order, when there are enough to hold a pack. */
    fun folder(zips: List<LocalTransferFile>, file: LocalTransferFile): List<LocalTransferFile>? {
        val folder = file.path.substringBeforeLast('/', "")
        return zips.filter { it.path.substringBeforeLast('/', "") == folder }.sortedBy { it.path }.takeIf { it.size in 2..MAX_ZIPS }
    }

    fun review(reviewed: LocalZipTransferExtraction.Review, file: LocalTransferFile): LocalZipTransferExtraction.Review? =
        folder(reviewed.zips, file)?.takeIf { reviewed.root == null }?.let { zips ->
            LocalArchiveRoot.ZipPack(reviewed.hash, reviewed.token, reviewed.place, reviewed.full, zips).review
        }

    /** Whether [names], the files of one ZIP, include an archive volume that is no whole archive without other ZIPs. */
    fun holdsOnlyAPart(names: List<Pair<String, Long>>): Boolean {
        val whole = LocalZipInnerSets.find(names).flatMap { it.volumes }.toSet()
        return names.any { (path, _) -> path !in whole && LocalZipInnerSets.isVolume(path) } ||
            // The first volume of a set looks like a whole archive by its name alone.
            names.filter { LocalZipInnerSets.isVolume(it.first) }.let { it.size == 1 && it.single().first in whole }
    }

    /**
     * Whether opening [files] together is worth the work: one of the first two holds [onlyAPart]. The second is asked too,
     * because the last volume of a split ZIP is named like a whole one, and only one ZIP can hold it.
     */
    fun worthOpening(files: List<LocalTransferFile>, onlyAPart: (LocalTransferFile) -> Boolean) = files.take(2).any(onlyAPart)

    /**
     * Private checked copies of the volumes that [zips] hold between them, for [use]. Refused unless they are exactly one
     * complete set and every ZIP holds a part of it. Notes that repeat in the ZIPs are ignored; a repeated volume is not.
     */
    fun <T> withVolumes(zips: List<File>, password: CharArray?, stage: LocalZipTransferExtraction.InnerStage, limits: ZipPreflightLimits,
                        cancelled: () -> Boolean, use: (LocalZipInnerSets.Set, Map<String, LocalZipMemberSource.Entry>) -> T): T {
        fun refuse(reason: String, password: Boolean? = null): Nothing = throw LocalZipTransferExtraction.Refusal(reason, password)
        val opened = mutableListOf<LocalZipMemberSource>()
        val held = mutableListOf<LocalZipTransferExtraction.Held>()
        var protected = false
        try {
            val entries = mutableListOf<Pair<Int, LocalZipMemberSource.Entry>>()
            zips.forEachIndexed { at, zip ->
                if (cancelled()) refuse(tr("common.review_was_cancelled", "Review was cancelled."))
                val preflight = ZipArchiveInventory.inspect(zip, limits, limits.maxDeclaredBytes, LocalZipMemberSource::describe)
                if (preflight.status == ZipPreflightStatus.BLOCKED) refuse(preflight.reasons.firstOrNull() ?: tr("local_zip_pack.a_zips_directory_is_unsafe",
                    "A ZIP's directory is unsafe."))
                val encrypted = ZipCentralDirectoryTypes.scan(zip, limits.maxEntries).encrypted
                protected = protected || encrypted
                if (encrypted && (password == null || password.isEmpty())) refuse(tr("local_zip_pack.these_archives_need_a_password",
                    "These archives need a password."), password = false)
                val source = LocalZipMemberSource.open(zip, encrypted, password).also { opened += it }
                source.entries.filterNot { it.directory }.forEach { entry ->
                    if (ZipEntryPreflight.canonicalPath(entry.name, false, limits.maxDepth) != entry.name) refuse(tr("common.a_zip_member_has_an_unsafe_name",
                        "A ZIP member has an unsafe name."))
                    if (entry.size !in 0L..limits.maxDeclaredBytes || entry.crc?.let { it < 0 } == true) refuse(tr("common.a_zip_member_has_an_unknown_size",
                        "A ZIP member has an unknown size or CRC."))
                    entries += at to entry
                }
                if (entries.size > limits.maxEntries) refuse(tr("local_zip_pack.the_zip_files_hold_too_many_files",
                    "The ZIP files hold too many files to review together."))
            }
            // The last volume of a split ZIP is known only by the others.
            val split = SplitZip.sets(entries.map { it.second.name }.distinct()).flatten().toSet()
            val volumes = entries.filter { LocalZipInnerSets.isVolume(it.second.name) || it.second.name in split }
            val set = LocalZipInnerSets.find(volumes.map { it.second.name to it.second.size }.distinctBy { it.first }).singleOrNull()
            if (set == null || set.volumes.size != volumes.size || volumes.map { it.first }.toSet().size != zips.size)
                throw LocalZipTransferExtraction.Refusal(NOT_ONE, notOne = true)
            val byName = volumes.associate { it.second.name to it.second }
            return use(set, set.volumes.associateWith { path ->
                val entry = byName.getValue(path)
                val copy = stage.hold(entry.size) {
                    LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, cancelled)
                }.also { held += it }
                LocalZipMemberSource.Entry(path, false, entry.size, entry.size, null, false,
                    LocalZipInnerSets.Copy(copy.file, entry.size, copy.sha256)) { copy.file.inputStream() }
            })
        } catch (refusal: LocalZipTransferExtraction.Refusal) {
            throw refusal
        } catch (_: Exception) {
            if (cancelled()) refuse(tr("common.review_was_cancelled", "Review was cancelled."))
            if (protected) refuse(tr("common.the_password_is_wrong_or_a_file",
                "The password is wrong, or a file failed its integrity check."), password = true)
            refuse(tr("local_zip_pack.a_zip_uses_an_unsupported_method_or",
                "A ZIP uses an unsupported method or a file in it failed its size or CRC check."))
        } finally {
            held.asReversed().forEach { runCatching { it.close() } }
            opened.asReversed().forEach { runCatching { it.close() } }
        }
    }

    /** What saving gives one file its receipt: this transfer, its exact ZIPs in order and their bytes. */
    fun groupId(context: Context, hash: String, place: String, full: TorrentIdentity?, files: List<LocalTransferFile>, hashes: List<String>) =
        archiveReceiptId("local-zip-pack-v1", context.packageName, full?.encode() ?: hash, place,
            *files.flatMap { listOf(it.index.toString(), it.path) }.toTypedArray(), *hashes.toTypedArray())

    fun current(engine: LocalTorrentEngine, pack: LocalArchiveRoot.ZipPack): Boolean {
        val now = LocalZipTransferExtraction.review(engine, pack.hash) ?: return false
        return now.token == pack.token && now.place == pack.place && now.full == pack.full &&
            pack.files.firstOrNull()?.let { folder(now.zips, it) } == pack.files
    }
}
