package io.github.gamesbyian.chunks.rpc

// What a client offers on one transfer beyond the shared workflow. A screen asks for the interface, and the client says
// whether the version it is talking to was reviewed for it. A version nobody reviewed, or one not read yet, is a no.

/** Reports which pieces of one transfer it holds. Read-only. */
internal interface PieceMapClient {
    fun reportsPieces(version: String?): Boolean
    /** Null when the report is missing, or is not of this exact transfer and [sessionVersion]. */
    suspend fun readPieceMap(hash: String, sessionVersion: String): ReportedPieceMap?
}

/** Keeps its own limits and download settings for one transfer, read and changed one setting at a time. */
internal interface TransferSettingsClient {
    fun changesTransferSettings(version: String?): Boolean
    suspend fun transferLimits(hash: String): ClientTransferLimits
    /** One write of [field], only while the client still reports [before]. */
    suspend fun changeTransferLimit(before: ClientTransferLimits, field: String, target: Long): ClientOperationOutcome
}
