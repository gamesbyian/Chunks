package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult

/**
 * Reports newly saved files of one Local transfer to the action record. [saved] counts only files this run wrote and
 * read back; a run that wrote nothing is not reported. [all]: every file it was asked for is saved and verified.
 */
internal fun recordSavedFiles(engine: LocalTorrentEngine, infoHash: String, kind: TransferActionKind, saved: Int, all: Boolean) {
    if (saved <= 0) return
    val identity = try {
        engine.status(infoHash)?.takeIf { it.metadataKnown && !it.identityUnresolved }?.localRecordIdentity()
    } catch (_: Exception) { null }
    TransferActionLog.finished(EnvironmentSnapshots.LOCAL.value, identity, kind,
        if (all) TransferActionResult.VERIFIED else TransferActionResult.UNCERTAIN)
}
