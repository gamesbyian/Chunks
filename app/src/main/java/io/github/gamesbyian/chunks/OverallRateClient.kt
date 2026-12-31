package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.InventoryReadClient
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.BiglyBtLimits
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.BiglyLimit
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O043: the overall download and upload limits of a saved aria2 or BiglyBT client, as [TimedLimits] reads and sets them.
 * Every other call is refused. A write goes through the same reviewed setting as the client's own editor.
 */
internal class OverallRateClient<S : Any> private constructor(
    kind: TorrentClientKind,
    private val environment: () -> String?,
    private val rates: (S) -> NativeBandwidth?,
    private val read: suspend () -> S,
    private val write: suspend (S, BandwidthField, Long) -> Unit
) : TorrentClient by InventoryReadClient(kind, read = { emptyList() }) {
    override val actionEnvironment get() = environment()
    override val marksBandwidthWrite get() = kind == TorrentClientKind.BIGLYBT
    private var last: Pair<S, NativeBandwidth>? = null

    override suspend fun nativeBandwidth(): NativeBandwidth? {
        last = null
        val observed = read()
        return rates(observed)?.also { last = observed to it }
    }

    override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
        val (observed, shown) = last ?: throw ClientRefusedException(tr("overall_rate_client.read_the_limits_first",
            "Read the limits first"))
        if (shown != reviewed) throw ClientRefusedException(tr("overall_rate_client.the_limits_changed", "The limits changed"))
        val bytes = when (target) {
            BandwidthTarget.Unlimited -> 0L
            is BandwidthTarget.Limit -> target.bytesPerSecond
            is BandwidthTarget.Stored -> throw ClientRefusedException(tr("overall_rate_client.this_client_keeps_no_separate_saved_rate",
                "This client keeps no separate saved rate"))
        }
        if (field != BandwidthField.DOWNLOAD && field != BandwidthField.UPLOAD)
            throw ClientRefusedException(tr("common.this_client_has_no_alternative_limits", "This client has no alternative limits"))
        write(observed, field, bytes)
    }

    companion object {
        private const val KIB = 1024L

        /** Both clients report no limit as zero. */
        private fun rates(download: Long, upload: Long, step: Long) = NativeBandwidth(
            NativeBandwidth.Limit(download > 0, download * step, 0), NativeBandwidth.Limit(upload > 0, upload * step, 0), null, step)

        fun rates(limits: Aria2GlobalLimits) = rates(limits[Aria2Limit.DOWNLOAD], limits[Aria2Limit.UPLOAD], 1)

        /** Null when BiglyBT does not say whether a limit is on. */
        fun rates(limits: BiglyBtLimits) = if (BiglyLimit.RATE !in limits.reported || BiglyLimit.UPLOAD !in limits.reported) null
            else rates(limits[BiglyLimit.RATE], limits[BiglyLimit.UPLOAD], KIB)

        fun field(limit: Aria2Limit) = when (limit) {
            Aria2Limit.DOWNLOAD -> BandwidthField.DOWNLOAD
            Aria2Limit.UPLOAD -> BandwidthField.UPLOAD
            else -> null
        }

        fun field(limit: BiglyLimit) = when (limit) {
            BiglyLimit.RATE -> BandwidthField.DOWNLOAD
            BiglyLimit.UPLOAD -> BandwidthField.UPLOAD
            else -> null
        }

        /** Reads the aria2 process that runs now. After a restart its startup limits are back, and those are left alone. */
        fun aria2(rpc: Aria2Rpc): TorrentClient {
            var running: Aria2Rpc.RegistrationRead? = null
            suspend fun registration() = running ?: rpc.inspectForLifecycle().also { running = it }
            return OverallRateClient(TorrentClientKind.ARIA2, { rpc.queueScope }, { rates(it) }, { registration().limits() }) { reviewed, field, bytes ->
                registration().limitFamily { true }.write(reviewed,
                    if (field == BandwidthField.DOWNLOAD) Aria2Limit.DOWNLOAD else Aria2Limit.UPLOAD, bytes)
            }
        }

        fun biglyBt(rpc: BiglyBtRpc): TorrentClient =
            OverallRateClient(TorrentClientKind.BIGLYBT, { rpc.queueScope }, { rates(it) }, { rpc.limits() }) { reviewed, field, bytes ->
                rpc.limitFamily { true }.write(reviewed,
                    if (field == BandwidthField.DOWNLOAD) BiglyLimit.RATE else BiglyLimit.UPLOAD, bytes / KIB)
            }

        /** Null for a client with its own typed commands. */
        fun of(profile: RememberedRemoteProtocolProfiles.Profile): TorrentClient? = when (profile.backend) {
            RemoteBackendKind.ARIA2 -> aria2(Aria2Rpc(profile.credentials.endpoint, profile.credentials.password))
            RemoteBackendKind.BIGLYBT -> biglyBt(BiglyBtRpc(profile.credentials))
            else -> null
        }
    }
}
