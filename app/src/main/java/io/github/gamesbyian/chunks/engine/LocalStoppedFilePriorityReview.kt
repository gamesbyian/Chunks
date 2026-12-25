package io.github.gamesbyian.chunks.engine

/** Complete file choices and the native registration observed in one stopped Local job. */
internal data class LocalStoppedFilePriorityReview(
    val infoHash: String,
    val name: String,
    val place: String,
    val registration: String,
    val files: List<LocalTransferFile>,
    val verifiedV2Identity: io.github.gamesbyian.chunks.model.TorrentIdentity? = null
) {
    companion object {
        const val MAX_FILES = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.MAX_FILES
    }
}
