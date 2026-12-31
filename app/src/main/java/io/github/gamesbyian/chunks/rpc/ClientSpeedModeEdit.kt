package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/** The one field of a speed-mode edit: whether the client is on its alternative limits now. */
internal enum class SpeedModeField { ALTERNATIVE_LIMITS }

/**
 * O037/O043: switch a remote client between its normal and alternative limits now, through the shared
 * [ClientSettingEdit] workflow (compare-before-write, one exact write, verified readback, no replay). Only an
 * exact set is used. qBittorrent's toggle is never sent, because a replayed or doubled toggle lands on the
 * wrong mode. While the client's speed schedule is on, the client switches again at the window's next edge.
 */
internal class ClientSpeedModeEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeBandwidth, SpeedModeField, Boolean> {
        override suspend fun read() = client.nativeBandwidth()
        override suspend fun write(reviewed: NativeBandwidth, field: SpeedModeField, target: Boolean) =
            client.setAlternativeLimitsActive(reviewed, target)
        override fun representable(reviewed: NativeBandwidth, field: SpeedModeField, target: Boolean) =
            if (reviewed.alternate == null) tr("common.this_client_has_no_alternative_limits", "This client has no alternative limits") else null
        override fun satisfies(observed: NativeBandwidth, field: SpeedModeField, target: Boolean) =
            observed.alternate?.enabled == target
        override fun unchangedExcept(reviewed: NativeBandwidth, observed: NativeBandwidth, field: SpeedModeField) =
            unchangedExceptMode(reviewed, observed)
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_SPEED) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeBandwidth, on: Boolean): SettingEditOutcome<NativeBandwidth> =
        edit.apply(reviewed, SpeedModeField.ALTERNATIVE_LIMITS, on)

    companion object {
        /** Every limit and saved alternative rate reads as reviewed; only the mode may differ. */
        fun unchangedExceptMode(reviewed: NativeBandwidth, observed: NativeBandwidth): Boolean =
            reviewed.copy(alternate = reviewed.alternate?.copy(enabled = false)) ==
                observed.copy(alternate = observed.alternate?.copy(enabled = false))
    }
}
