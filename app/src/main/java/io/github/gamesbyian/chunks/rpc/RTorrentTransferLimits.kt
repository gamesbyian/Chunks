package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import kotlinx.coroutines.CancellationException

internal enum class RTorrentTransferField(val method: String, val label: String, val minimum: Boolean) {
    PEER_MIN("d.peers_min", "Minimum peers", true),
    PEER_MAX("d.peers_max", "Maximum peers", false),
    UP_MIN("d.uploads_min", "Minimum upload slots", true),
    UP_MAX("d.uploads_max", "Maximum upload slots", false),
    DOWN_MIN("d.downloads_min", "Minimum download slots", true),
    DOWN_MAX("d.downloads_max", "Maximum download slots", false);

    val range get() = (if (minimum) 0L else 1L)..ClientNetworkEditor.MAX_PEERS
}

internal data class RTorrentTransferLimits(
    private val source: RTorrentRemote, private val job: RemoteTransfer,
    private val build: String, private val loaded: Long, val open: Boolean,
    val values: Map<RTorrentTransferField, Long>
) {
    fun valid() = RTorrentTransferField.entries.all { values.getValue(it) in it.range } &&
        values.getValue(RTorrentTransferField.PEER_MIN) <= values.getValue(RTorrentTransferField.PEER_MAX) &&
        values.getValue(RTorrentTransferField.UP_MIN) <= values.getValue(RTorrentTransferField.UP_MAX) &&
        values.getValue(RTorrentTransferField.DOWN_MIN) <= values.getValue(RTorrentTransferField.DOWN_MAX)

    fun proposed(field: RTorrentTransferField, target: Long) = copy(values = values + (field to target))
    override fun toString() = "rTorrent transfer limits (redacted)"
}

internal class RTorrentTransferEditor(private val remote: RTorrentRemote, private val job: RemoteTransfer) {
    private val family = object : ClientSettingFamily<RTorrentTransferLimits, RTorrentTransferField, Long> {
        override suspend fun read() = remote.transferLimits(job)
        override fun representable(reviewed: RTorrentTransferLimits, field: RTorrentTransferField, target: Long) =
            if (reviewed.proposed(field, target).valid()) null else "Check the minimum and maximum together."
        override suspend fun write(reviewed: RTorrentTransferLimits, field: RTorrentTransferField, target: Long) {
            remote.call(field.method + ".set", listOf(job.hash, target))
        }
        override fun satisfies(observed: RTorrentTransferLimits, field: RTorrentTransferField, target: Long) =
            observed.values[field] == target
        override fun unchangedExcept(reviewed: RTorrentTransferLimits, observed: RTorrentTransferLimits,
            field: RTorrentTransferField) = reviewed.proposed(field, observed.values.getValue(field)) == observed
    }
    val edit = ClientSettingEdit(family,
        record = ClientSettingRecord(TransferActionKind.LIMIT, job.hash) { remote.actionEnvironment })
    suspend fun read() = try { family.read() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
}
