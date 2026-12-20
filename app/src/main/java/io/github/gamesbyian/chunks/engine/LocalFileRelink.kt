package io.github.gamesbyian.chunks.engine

/** Outcome of [LocalTorrentEngine.relinkFiles]; only [Relinked] committed a new layout. */
internal sealed interface LocalFileRelink {
    /** The committed layout was admitted stopped; [verified] means every mapped file hash-checked. */
    data class Relinked(
        val status: LocalTransferStatus?, val check: LocalCommandOutcome, val verified: Boolean
    ) : LocalFileRelink

    /** Nothing changed. */
    data class Refused(val reason: String) : LocalFileRelink

    /** The outcome is not established; never retried automatically. */
    data class Uncertain(val reason: String) : LocalFileRelink
}

/** A reattachment awaiting confirmation; [unresolved] when its backing no longer matches the review. */
internal data class LocalPendingReattachment(val unresolved: Boolean, val files: Int, val canRestore: Boolean = true)
