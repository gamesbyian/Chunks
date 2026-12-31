package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal enum class RTorrentTransferField(val method: String, private val labelMessage: Message, val minimum: Boolean) {
    PEER_MIN("d.peers_min", message("rpc.r_torrent_transfer_limits.minimum_peers", "Minimum peers"), true),
    PEER_MAX("d.peers_max", message("rpc.r_torrent_transfer_limits.maximum_peers", "Maximum peers"), false),
    UP_MIN("d.uploads_min", message("rpc.r_torrent_transfer_limits.minimum_upload_slots", "Minimum upload slots"), true),
    UP_MAX("d.uploads_max", message("rpc.r_torrent_transfer_limits.maximum_upload_slots", "Maximum upload slots"), false),
    DOWN_MIN("d.downloads_min", message("rpc.r_torrent_transfer_limits.minimum_download_slots", "Minimum download slots"), true),
    DOWN_MAX("d.downloads_max", message("rpc.r_torrent_transfer_limits.maximum_download_slots", "Maximum download slots"), false);
    val label: String get() = labelMessage.text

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
            if (reviewed.proposed(field, target).valid()) null else tr("rpc.r_torrent_transfer_limits.check_the_minimum_and_maximum_together",
                "Check the minimum and maximum together.")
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
