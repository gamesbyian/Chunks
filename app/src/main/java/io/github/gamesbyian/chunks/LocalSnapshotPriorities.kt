package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities

/** Never enrich a definition from a replacement job that happens to have the same layout. */
internal fun LocalTorrentEngine.snapshotPriorities(
    storedIdentity: String, inventory: List<LocalTransferStatus>
): List<LocalTransferFile>? = synchronized(this) {
    val owner = UnifiedTransferKey.restore(EnvironmentSnapshots.LOCAL, storedIdentity).identity
    val key = owner.legacyLocator()
    val row = inventory.singleOrNull { it.infoHash == key } ?: return null
    if (row.exportIdentity() != owner || !registrationCurrent(row)) return null
    val expected = LocalFolderOwner(owner, row.nativeReviewToken, row.savePath)
    val files = if (owner.v2 == null) readFilePriorities(key, SnapshotFilePriorities.MAX_FILES)
        else readStoppedFilePriorities(key, owner)?.files
    files?.takeIf { rows -> rows.all { it.registration == expected } && registrationCurrent(row) }
}
