package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.model.TorrentIdentity

/**
 * A transfer's own RAR or 7z archive, reviewed as a ZIP is so that the archives inside it open too. Files directly in
 * it keep the receipts, and the archive keeps the record, that its ordinary extraction uses: a file saved either way is
 * saved once, and the archive can be cleaned up after either.
 */
internal sealed interface LocalArchiveRoot {
    /** The volumes in decoding order, under the transfer's own paths. */
    val files: List<LocalTransferFile>
    val set: LocalZipInnerSets.Set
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

    companion object {
        private fun review(hash: String, token: String, place: String, full: TorrentIdentity?, root: LocalArchiveRoot) =
            LocalZipTransferExtraction.Review(hash, token, place, full, listOf(root.files.first()), root)
    }
}
