package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalStoppedFilePriorityReview

/** The immutable choices from the archive paired with one exact stopped Local observation. */
internal class LocalSnapshotPriorityRestore private constructor(
    val target: LocalStoppedFilePriorityReview,
    val files: List<SnapshotFilePriorities.Mapping>
) {
    val changeCount: Int = files.indices.count { files[it].level.local != target.files[it].priority }

    val desiredByIndex: Map<Int, Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        files.associate { it.file.index to it.level.local }
    }

    val wouldReselectSkippedFile: Boolean = files.indices.any {
        target.files[it].priority == 0 && files[it].level != SnapshotFilePriorities.Level.SKIP
    }

    companion object {
        fun plan(
            source: LocalBep52Restore.Review,
            target: LocalStoppedFilePriorityReview?
        ): LocalSnapshotPriorityRestore? {
            val row = source.row
            val saved = row.filePriorities ?: return null
            if (!source.eligible || !source.present || target == null || target.verifiedV2Identity != row.identity ||
                target.infoHash != row.identity.legacyLocator() || target.name != row.originalName) return null
            val observed = source.inventory.singleOrNull { it.identity == row.identity } ?: return null
            if (observed.registration != target.registration || observed.place != target.place ||
                observed.locator != target.infoHash || saved.size != target.files.size) return null
            val files = target.files.map { SnapshotFilePriorities.File(it.index, it.path, it.sizeBytes) }
            if (!SnapshotFilePriorities.bep52Files(source.archive.originalDefinition(row), row.identity, files)) return null
            return LocalSnapshotPriorityRestore(target.copy(files = target.files.toList()),
                files.zip(saved) { file, level -> SnapshotFilePriorities.Mapping(file, level) })
        }

        fun plan(
            entry: SnapshotRestorePreviewV1.Entry,
            target: LocalStoppedFilePriorityReview?
        ): LocalSnapshotPriorityRestore? {
            if (target == null || target.verifiedV2Identity != null || entry.decision != SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT ||
                target.infoHash != entry.infoHashV1 || target.name != entry.originalName ||
                entry.fileMappings.size !in 1..SnapshotFilePriorities.MAX_FILES)
                return null
            if (entry.fileMappings.size != target.files.size || entry.fileMappings.indices.any { position ->
                    val saved = entry.fileMappings[position].file
                    val actual = target.files[position]
                    saved.index != actual.index || saved.path != actual.path || saved.sizeBytes != actual.sizeBytes
                }) return null
            return LocalSnapshotPriorityRestore(target.copy(files = target.files.toList()),
                entry.fileMappings.toList())
        }
    }
}
