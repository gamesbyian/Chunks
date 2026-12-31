package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O029: how one rTorrent registration shares this client's slots and bandwidth with the others. rTorrent has no queue
 * order; this is its only order between transfers. The load time and place bind the answer to this exact registration.
 */
internal data class RTorrentTransferPriority(
    val level: Level, private val name: String, private val directory: String, private val loaded: Long
) {
    /** [OFF] can be set elsewhere and is shown, never offered: rTorrent keeps such a transfer started. */
    enum class Level(private val labelMessage: Message) { OFF(message("common.off", "Off")), LOW(message("common.low", "Low")), NORMAL(message("common.normal", "Normal")), HIGH(message("common.high", "High"));
        val label: String get() = labelMessage.text }

    override fun toString() = "rTorrent transfer priority (redacted)"
}

internal class RTorrentTransferPriorityEditor(private val remote: RTorrentRemote, private val job: RemoteTransfer) {
    private val family = object : ClientSettingFamily<RTorrentTransferPriority, Unit, RTorrentTransferPriority.Level> {
        override suspend fun read() = remote.transferPriority(job)
        override fun representable(reviewed: RTorrentTransferPriority, field: Unit, target: RTorrentTransferPriority.Level) =
            if (target == RTorrentTransferPriority.Level.OFF) tr("rpc.r_torrent_transfer_priority.stop_the_transfer_instead",
                "Stop the transfer instead.") else null
        override suspend fun write(reviewed: RTorrentTransferPriority, field: Unit, target: RTorrentTransferPriority.Level) {
            remote.call("d.priority.set", listOf(job.hash, target.ordinal.toLong()))
        }
        override fun satisfies(observed: RTorrentTransferPriority, field: Unit, target: RTorrentTransferPriority.Level) =
            observed.level == target
        override fun unchangedExcept(reviewed: RTorrentTransferPriority, observed: RTorrentTransferPriority, field: Unit) =
            reviewed.copy(level = observed.level) == observed
    }
    private val edit = ClientSettingEdit(family,
        record = ClientSettingRecord(TransferActionKind.OPTION, job.hash) { remote.actionEnvironment })
    suspend fun read() = try { family.read() } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    suspend fun set(reviewed: RTorrentTransferPriority, level: RTorrentTransferPriority.Level) = edit.apply(reviewed, Unit, level)
}
