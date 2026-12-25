package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.model.TorrentIdentity

/**
 * A transfer's own RAR, 7z or split ZIP archive, reviewed as a ZIP is so that the archives inside it open too. Files directly in
 * it keep the receipts, and the archive keeps the record, that its ordinary extraction uses: a file saved either way is
 * saved once, and the archive can be cleaned up after either.
 */
internal sealed interface LocalArchiveRoot {
    /** The volumes in decoding order, under the transfer's own paths. */
    val files: List<LocalTransferFile>
    /** Null when only the archive's ZIPs are known: its volumes are found when those are opened. */
    val set: LocalZipInnerSets.Set?
    /** False when saving everything inside still does not show that nothing else is in [files]. */
    val provesWhole: Boolean get() = true
    /** The most private space that copies of the volumes themselves take. */
    val copiedBytes: Long get() = 0L
    val review: LocalZipTransferExtraction.Review

    fun ready(): Boolean
    fun current(engine: LocalTorrentEngine): Boolean
    fun groupId(context: Context, hashes: List<String>): String
    /** The receipt of [member], one of the archive's whole [contents]. */
    fun operationId(context: Context, hashes: List<String>, contents: List<LocalArchiveOutputManifest.Member>,
                    member: LocalArchiveOutputManifest.Member): String

    data class Rar(val inventory: LocalArchiveInventory.Review, val candidate: RarVolumeCandidates.Candidate) : LocalArchiveRoot {
        override val files get() = candidate.volumes.map { it.file }
        override val set get() = LocalZipInnerSets.Set(LocalZipInnerSets.Kind.RAR, files.map { it.path },
            candidate.form == RarVolumeCandidates.Form.LEGACY_OR_SINGLE)
        override val review get() = review(inventory.infoHash, inventory.nativeToken, inventory.savePath, inventory.full, this)
        override fun ready() = candidate.form != RarVolumeCandidates.Form.MIXED &&
            candidate.volumes.size in 1..LocalArchiveOutputManifest.MAX_RAR_VOLUMES &&
            (LocalArchiveInventory.canStageExactBytes(candidate) || LocalArchiveInventory.canPinExactBytes(candidate))
        override fun current(engine: LocalTorrentEngine): Boolean {
            val now = LocalArchiveInventory.review(engine, inventory.infoHash) ?: return false
            return now.full == inventory.full && now.nativeToken == inventory.nativeToken && now.savePath == inventory.savePath &&
                candidate in now.candidates
        }
        override fun groupId(context: Context, hashes: List<String>) =
            LocalRarDownloadsExtraction.operationId(context, inventory, candidate, hashes)
        override fun operationId(context: Context, hashes: List<String>, contents: List<LocalArchiveOutputManifest.Member>,
                                 member: LocalArchiveOutputManifest.Member) = LocalRarMember(inventory.nativeToken, groupId(context, hashes),
            LocalArchiveOutputManifest.Manifest(contents, contents.sumOf { it.size }), contents.indexOf(member)).operationId
    }

    data class SevenZip(val inventory: LocalSevenZipInventory.Review, val group: SevenZipVolumeReview.Group) : LocalArchiveRoot {
        override val files get() = group.files
        override val set get() = LocalZipInnerSets.Set(LocalZipInnerSets.Kind.SEVEN_ZIP, files.map { it.path })
        override val review get() = review(inventory.hash, inventory.token, inventory.place, inventory.full, this)
        override fun ready() = group.canExtract
        override fun current(engine: LocalTorrentEngine) = LocalSevenZipInventory.matches(engine, inventory, group)
        override fun groupId(context: Context, hashes: List<String>) =
            LocalSevenZipDownloadsPublication.groupId(context, inventory, group, hashes)
        override fun operationId(context: Context, hashes: List<String>, contents: List<LocalArchiveOutputManifest.Member>,
                                 member: LocalArchiveOutputManifest.Member) =
            LocalSevenZipDownloadsPublication.operationId(context, inventory, group, member, hashes)
    }

    /** One RAR or 7z archive spread over the ZIPs of one folder. The ZIPs can hold more, such as notes, so they are never cleaned up as a whole. */
    data class ZipPack(val hash: String, val token: String, val place: String, val full: TorrentIdentity?,
                       override val files: List<LocalTransferFile>) : LocalArchiveRoot {
        override val set: LocalZipInnerSets.Set? get() = null
        override val provesWhole get() = false
        override val copiedBytes get() = files.sumOf { it.sizeBytes }
        override val review get() = review(hash, token, place, full, this)
        override fun ready() = files.size in 2..LocalZipPack.MAX_ZIPS && files.all(LocalZipTransferExtraction::complete) &&
            files.sumOf { it.sizeBytes } <= LocalZipTransferExtraction.MAX_ZIP_BYTES
        override fun current(engine: LocalTorrentEngine) = LocalZipPack.current(engine, this)
        override fun groupId(context: Context, hashes: List<String>) = LocalZipPack.groupId(context, hash, place, full, files, hashes)
        override fun operationId(context: Context, hashes: List<String>, contents: List<LocalArchiveOutputManifest.Member>,
                                 member: LocalArchiveOutputManifest.Member) =
            LocalZipTransferExtraction.digest("local-zip-pack-member-v1", groupId(context, hashes), member.path, member.size.toString(), member.sha256)
    }

    /** A ZIP cut into volumes. They are joined into one private copy, which is then read as any ZIP is. */
    data class SplitZip(val hash: String, val token: String, val place: String, val full: TorrentIdentity?,
                        override val files: List<LocalTransferFile>) : LocalArchiveRoot {
        override val set get() = LocalZipInnerSets.Set(LocalZipInnerSets.Kind.ZIP, files.map { it.path })
        override val copiedBytes get() = files.sumOf { it.sizeBytes }
        override val review get() = review(hash, token, place, full, this)
        override fun ready() = files.all { it.wanted && it.priority > 0 && it.sizeBytes > 0 && it.doneBytes == it.sizeBytes } &&
            files.sumOf { it.sizeBytes } <= LocalZipTransferExtraction.MAX_ZIP_BYTES
        override fun current(engine: LocalTorrentEngine) = LocalZipTransferExtraction.review(engine, hash)?.let {
            it.token == token && it.place == place && it.full == full && files in it.splits
        } == true
        override fun groupId(context: Context, hashes: List<String>) =
            LocalZipTransferExtraction.digest("local-split-zip-v1", context.packageName, full?.encode() ?: hash, place,
                *files.flatMap { listOf(it.index.toString(), it.path) }.toTypedArray(), *hashes.toTypedArray())
        override fun operationId(context: Context, hashes: List<String>, contents: List<LocalArchiveOutputManifest.Member>,
                                 member: LocalArchiveOutputManifest.Member) =
            LocalZipTransferExtraction.digest("local-split-zip-member-v1", groupId(context, hashes), member.path, member.size.toString(), member.sha256)
    }

    companion object {
        /** Each split ZIP of a reviewed transfer. */
        fun splitZips(reviewed: LocalZipTransferExtraction.Review): List<SplitZip> =
            reviewed.splits.map { SplitZip(reviewed.hash, reviewed.token, reviewed.place, reviewed.full, it) }

        private fun review(hash: String, token: String, place: String, full: TorrentIdentity?, root: LocalArchiveRoot) =
            LocalZipTransferExtraction.Review(hash, token, place, full, listOf(root.files.first()), root)
    }
}
