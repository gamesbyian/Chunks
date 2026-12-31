package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** Match native payload ordinals (excluding padding) once, before wanted/Skip filtering. */
internal class LocalLibraryPieceProof private constructor(
    private val definition: TorrentV2Definition,
    private val indices: Map<File, Int>
) {
    val identity get() = definition.identity
    val pieceLength get() = definition.pieceLength
    fun member(file: File) = indices[file]?.let { definition.files[it] }
    class PieceMismatch : IOException(tr("local_library_piece_proof.file_piece_failed_verification", "File piece failed verification"))

    /** Positional reads leave the publisher's descriptor offset at zero. */
    fun verify(file: File, expectedSize: Long, expectedSha256: String, cancelled: () -> Boolean,
               read: (offset: Long, block: ByteArray, count: Int) -> Unit) {
        val index = indices[file] ?: throw IOException(tr("local_library_piece_proof.unreviewed_library_file", "Unreviewed library file"))
        if (definition.files[index].length != expectedSize) throw IOException(tr("local_library_piece_proof.file_length_changed",
            "File length changed"))
        val digest = MessageDigest.getInstance("SHA-256")
        var position = 0L
        var ordinal = 0L
        while (position < expectedSize) {
            val piece = definition.piece(index, ordinal++) ?: throw IOException(tr("local_library_piece_proof.missing_file_piece",
                "Missing file piece"))
            if (piece.offsetInFile != position || !piece.matchesBlocks { offset, block, count ->
                    if (cancelled() || piece.offsetInFile + offset != position) throw IOException(tr("local_library_piece_proof.interrupted_file_proof",
                        "Interrupted file proof"))
                    read(position, block, count)
                    digest.update(block, 0, count)
                    position += count
                }) throw PieceMismatch()
        }
        if (cancelled() || position != expectedSize || digest.digest().toHexString() != expectedSha256)
            throw IOException(tr("local_library_piece_proof.pinned_source_changed", "Pinned source changed"))
    }

    companion object {
        /** Only the engine may translate current names into declared piece ordinals. */
        fun bindConfirmedLayout(engine: LocalTorrentEngine, transfer: LocalTransferStatus, bytes: ByteArray,
                                roster: List<LocalTransferFile>): LocalLibraryPieceProof? {
            val identity = transfer.verifiedV2Identity ?: return null
            val root = File(transfer.savePath)
            val owner = LocalFolderOwner(identity, transfer.nativeReviewToken, transfer.savePath)
            val declared = engine.declaredRelinkRoster(owner, roster) ?: return null
            val original = bind(bytes, identity, root, declared) ?: return null
            val paths = roster.mapIndexed { index, row -> File(root, row.path) to index }.toMap()
            if (paths.size != roster.size) return null
            return LocalLibraryPieceProof(original.definition, paths)
        }

        fun bind(bytes: ByteArray, identity: TorrentIdentity, root: File, roster: List<LocalTransferFile>): LocalLibraryPieceProof? {
            val definition = TorrentMetainfoReader.inspectV2(bytes)
            if (definition.identity != identity || !root.isAbsolute || definition.files.size != roster.size) return null
            val indices = mutableMapOf<File, Int>()
            for ((index, member) in definition.files.withIndex()) {
                val row = roster[index]
                if (row.index < 0 || index > 0 && row.index <= roster[index - 1].index ||
                    member.length != row.sizeBytes || definition.declaredBackingPath(member) != row.path ||
                    indices.put(File(root, row.path), index) != null) return null
            }
            return LocalLibraryPieceProof(definition, indices)
        }
    }
}
