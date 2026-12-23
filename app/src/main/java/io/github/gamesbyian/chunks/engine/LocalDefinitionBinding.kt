package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.security.MessageDigest

/** A reviewed file can prove an existing stopped registration. It never supplies a new job or resume state. */
internal class LocalDefinitionBinding private constructor(
    val engine: LocalTorrentEngine,
    val original: LocalTransferStatus,
    val identity: TorrentIdentity,
    private val definition: ByteArray
) {
    val sha256 = MessageDigest.getInstance("SHA-256").digest(definition)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    fun bytes() = definition.copyOf()

    enum class Outcome(val message: String) {
        VERIFIED("Saved and verified the full identity and definition. The transfer remains stopped."),
        BLOCKED("This registration, folder or saved state cannot be confirmed. No definition was saved by this request."),
        UNKNOWN("The saved identity could not be confirmed. Check the full infohashes after reopening. Nothing was repeated.")
    }

    companion object {
        fun eligible(row: LocalTransferStatus) = row.identityUnresolved && row.verifiedV2Identity == null &&
            row.nativeReviewToken.isNotBlank() && row.metadataKnown && row.stopped && row.error == null &&
            !row.automaticallyManaged && !row.waitingForSlot && !row.stopsAfterCheck && row.doneBytes == 0L &&
            row.payloadDownloadedBytes == 0L && row.state != LocalTransferState.CHECKING

        /** Offline review only. Reconstruct a trackerless definition without importing any data claims. */
        fun fromPayload(engine: LocalTorrentEngine, original: LocalTransferStatus, payload: List<PieceBytes>): LocalDefinitionBinding? {
            if (!eligible(original) || !LocalPeerLayers.validSizes(payload.map { it.size })) return null
            return try {
                val pending = engine.stoppedLayerInput(original, payload.map { it.size }) ?: return null
                val bytes = pending.rebuild(payload) ?: return null
                val identity = TorrentMetainfoReader.inspectV2(bytes).identity
                review(engine, original, TorrentMetainfoReader.trackerlessV2Copy(bytes, identity))
            } catch (cancel: java.util.concurrent.CancellationException) {
                throw cancel
            } catch (_: Exception) { null }
        }

        fun review(engine: LocalTorrentEngine, original: LocalTransferStatus, bytes: ByteArray): LocalDefinitionBinding? {
            if (!eligible(original) || bytes.size !in 1..TorrentMetainfoReader.MAX_BYTES) return null
            return try {
                val frozen = bytes.copyOf()
                val preview = TorrentMetainfoReader.reviewLocalFile(frozen)
                if (preview.v2InfoHash == null || preview.isPrivate || preview.identity.legacyLocator() != original.infoHash)
                    return null
                val review = LocalDefinitionBinding(engine, original, preview.identity, frozen)
                review.takeIf { engine.canBindStoppedDefinition(it) }
            } catch (_: Exception) { null }
        }
    }
}
