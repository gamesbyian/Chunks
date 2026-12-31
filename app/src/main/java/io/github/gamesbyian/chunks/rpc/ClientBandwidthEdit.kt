package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/** One client-wide rate a person can change; the unit of a reviewed bandwidth edit. */
internal enum class BandwidthField { DOWNLOAD, UPLOAD, ALTERNATE_DOWNLOAD, ALTERNATE_UPLOAD }

/** The requested state of ONE field. [Unlimited] keeps a client's saved value where it has one. */
internal sealed interface BandwidthTarget {
    data class Stored(val bytesPerSecond: Long) : BandwidthTarget
    data object Unlimited : BandwidthTarget
    data class Limit(val bytesPerSecond: Long) : BandwidthTarget
}

/**
 * Result of one client-wide bandwidth edit. Only [Verified] means a fresh read observed the
 * requested field with every other observed field unchanged.
 */
internal sealed interface BandwidthEditOutcome {
    data class Verified(val observed: NativeBandwidth) : BandwidthEditOutcome
    /** Nothing was written: the fresh read already showed the requested state. */
    data class Unchanged(val observed: NativeBandwidth) : BandwidthEditOutcome
    /** Nothing was written: the client changed since the person reviewed it. */
    data class ChangedSinceReview(val observed: NativeBandwidth?) : BandwidthEditOutcome
    /** Nothing was written (unrepresentable value, unsupported field or definite refusal). */
    data class Refused(val reason: String) : BandwidthEditOutcome
    /** The write was acknowledged, but readback did not show exactly the requested state. */
    data class Pending(val observed: NativeBandwidth?, val reason: String) : BandwidthEditOutcome
    /** Delivery unknown. Refresh read-only; never repeat automatically. */
    data class Uncertain(val reason: String) : BandwidthEditOutcome
}

/**
 * Client-wide bandwidth edits for every remote client, through the shared [ClientSettingEdit]
 * workflow (compare-before-write, one write of one field, verified readback, no replay).
 */
internal class ClientBandwidthEditor(
    private val client: TorrentClient,
    private val readbackAttempts: Int = 6,
    private val readbackDelayMillis: Long = 500
) {
    private val family = object : ClientSettingFamily<NativeBandwidth, BandwidthField, BandwidthTarget> {
        override val marksWrite get() = client.marksBandwidthWrite
        override suspend fun read() = client.nativeBandwidth()
        override suspend fun write(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) =
            client.setNativeBandwidth(reviewed, field, target)
        override fun representable(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) =
            Companion.satisfies(observed, field, target)
        override fun unchangedExcept(reviewed: NativeBandwidth, observed: NativeBandwidth, field: BandwidthField) =
            Companion.unchangedExcept(reviewed, observed, field)
    }
    private val edit = ClientSettingEdit(family, readbackAttempts, readbackDelayMillis,
        ClientSettingRecord(TransferActionKind.CLIENT_SPEED) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget): BandwidthEditOutcome =
        when (val outcome = edit.apply(reviewed, field, target)) {
            is SettingEditOutcome.Verified -> BandwidthEditOutcome.Verified(outcome.observed)
            is SettingEditOutcome.Unchanged -> BandwidthEditOutcome.Unchanged(outcome.observed)
            is SettingEditOutcome.ChangedSinceReview -> BandwidthEditOutcome.ChangedSinceReview(outcome.observed)
            is SettingEditOutcome.Refused -> BandwidthEditOutcome.Refused(outcome.reason)
            is SettingEditOutcome.Pending ->
                BandwidthEditOutcome.Pending(outcome.observed, tr("rpc.client_bandwidth_edit.the_client_does_not_yet_show_exactly",
                    "The client does not yet show exactly the requested limit"))
            is SettingEditOutcome.Uncertain -> BandwidthEditOutcome.Uncertain(outcome.reason)
        }

    companion object {
        /** Null when the request can be expressed exactly by this observed client, else why not. */
        fun representable(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget): String? {
            val alternate = field == BandwidthField.ALTERNATE_DOWNLOAD || field == BandwidthField.ALTERNATE_UPLOAD
            if (alternate && reviewed.alternate == null) return tr("common.this_client_has_no_alternative_limits",
                "This client has no alternative limits")
            if (alternate && target == BandwidthTarget.Unlimited && reviewed.alternate?.zeroIsUnlimited != true)
                return tr("rpc.client_bandwidth_edit.this_clients_alternative_limits_cannot_be_unlimited",
                    "This client's alternative limits cannot be unlimited")
            val step = reviewed.nativeStepBytes ?: 1024L
            val bytes = when (target) {
                BandwidthTarget.Unlimited -> return null
                is BandwidthTarget.Limit -> target.bytesPerSecond.takeIf { it > 0 }
                    ?: return tr("rpc.client_bandwidth_edit.choose_a_positive_limit", "Choose a positive limit")
                is BandwidthTarget.Stored -> {
                    val current = if (field == BandwidthField.DOWNLOAD) reviewed.download else reviewed.upload
                    if (alternate || !reviewed.canStoreDisabledRate || current.enabled || reviewed.nativeStepBytes == null)
                        return tr("rpc.client_bandwidth_edit.only_disabled_normal_limits_with_a_separate",
                            "Only disabled normal limits with a separate saved rate can be restored")
                    target.bytesPerSecond
                }
            }
            if (step <= 0 || bytes < 0 || bytes % step != 0L || bytes / step > Int.MAX_VALUE)
                return tr("rpc.client_bandwidth_edit.choose_a_limit_in_whole_steps_of",
                    "Choose a limit in whole steps of {step} bytes per second",
                    step)
            return null
        }

        fun satisfies(observed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget): Boolean =
            when (field) {
                BandwidthField.DOWNLOAD -> limitIs(observed.download, target)
                BandwidthField.UPLOAD -> limitIs(observed.upload, target)
                BandwidthField.ALTERNATE_DOWNLOAD -> observed.alternate?.let { alternateIs(it, it.downloadBytesPerSecond, target) } == true
                BandwidthField.ALTERNATE_UPLOAD -> observed.alternate?.let { alternateIs(it, it.uploadBytesPerSecond, target) } == true
            }

        private fun limitIs(limit: NativeBandwidth.Limit, target: BandwidthTarget) = when (target) {
            is BandwidthTarget.Stored -> !limit.enabled && limit.bytesPerSecond == target.bytesPerSecond
            BandwidthTarget.Unlimited -> !limit.enabled
            is BandwidthTarget.Limit -> limit.enabled && limit.bytesPerSecond == target.bytesPerSecond
        }

        private fun alternateIs(alternate: NativeBandwidth.Alternate, bytes: Long, target: BandwidthTarget) = when (target) {
            is BandwidthTarget.Stored -> false
            BandwidthTarget.Unlimited -> alternate.zeroIsUnlimited && bytes == 0L
            is BandwidthTarget.Limit -> bytes == target.bytesPerSecond
        }

        /** Every field other than [field], and the alternate mode, must still read as reviewed. */
        fun unchangedExcept(reviewed: NativeBandwidth, observed: NativeBandwidth, field: BandwidthField): Boolean {
            if (reviewed.canStoreDisabledRate != observed.canStoreDisabledRate) return false
            if (reviewed.nativeStepBytes != observed.nativeStepBytes) return false
            if ((reviewed.alternate == null) != (observed.alternate == null)) return false
            if (field != BandwidthField.DOWNLOAD && observed.download != reviewed.download) return false
            if (field != BandwidthField.UPLOAD && observed.upload != reviewed.upload) return false
            val before = reviewed.alternate ?: return true
            val after = observed.alternate ?: return false
            if (after.enabled != before.enabled || after.zeroIsUnlimited != before.zeroIsUnlimited) return false
            if (field != BandwidthField.ALTERNATE_DOWNLOAD && after.downloadBytesPerSecond != before.downloadBytesPerSecond) return false
            if (field != BandwidthField.ALTERNATE_UPLOAD && after.uploadBytesPerSecond != before.uploadBytesPerSecond) return false
            return true
        }
    }
}
