package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** One client-wide rate a person can change; the unit of a reviewed bandwidth edit. */
internal enum class BandwidthField { DOWNLOAD, UPLOAD, ALTERNATE_DOWNLOAD, ALTERNATE_UPLOAD }

/** The requested state of ONE field. [Unlimited] keeps a client's saved value where it has one. */
internal sealed interface BandwidthTarget {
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
 * The single client-wide bandwidth edit workflow shared by every remote client. A fresh bounded
 * read must equal the reviewed observation (compare-before-write), exactly one write of one field
 * is sent under the caller's write fence, and an independent read must show that field in the
 * requested state with every other field as reviewed. No replay after an unknown outcome.
 */
internal class ClientBandwidthEditor(
    private val client: TorrentClient,
    private val readbackAttempts: Int = 6,
    private val readbackDelayMillis: Long = 500
) {
    suspend fun apply(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget): BandwidthEditOutcome {
        representable(reviewed, field, target)?.let { return BandwidthEditOutcome.Refused(it) }
        val fresh = read() ?: return BandwidthEditOutcome.ChangedSinceReview(null)
        if (fresh != reviewed) return BandwidthEditOutcome.ChangedSinceReview(fresh)
        if (satisfies(fresh, field, target)) return BandwidthEditOutcome.Unchanged(fresh)
        try {
            val context = currentCoroutineContext()
            context.ensureActive()
            RemoteWriteOwnerFence.check()
            context[ClientOperationWriteBoundary]?.beforeWrite()
            client.setNativeBandwidth(reviewed, field, target)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            return BandwidthEditOutcome.Refused(refused.message ?: "Refused by the client")
        } catch (_: Exception) {
            return BandwidthEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
        }
        var last: NativeBandwidth? = null
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            val observed = read() ?: return@repeat
            last = observed
            if (satisfies(observed, field, target) && unchangedExcept(reviewed, observed, field))
                return BandwidthEditOutcome.Verified(observed)
        }
        return if (last == null) BandwidthEditOutcome.Uncertain("Could not read the client after the change")
        else BandwidthEditOutcome.Pending(last, "The client does not yet show exactly the requested limit")
    }

    private suspend fun read(): NativeBandwidth? = try {
        client.nativeBandwidth()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    companion object {
        /** Null when the request can be expressed exactly by this observed client, else why not. */
        fun representable(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget): String? {
            val alternate = field == BandwidthField.ALTERNATE_DOWNLOAD || field == BandwidthField.ALTERNATE_UPLOAD
            if (alternate && reviewed.alternate == null) return "This client has no alternative limits"
            if (alternate && target == BandwidthTarget.Unlimited && reviewed.alternate?.zeroIsUnlimited != true)
                return "This client's alternative limits cannot be unlimited"
            val bytes = (target as? BandwidthTarget.Limit)?.bytesPerSecond ?: return null
            val step = reviewed.nativeStepBytes ?: 1024L
            if (bytes <= 0 || bytes % step != 0L || bytes / step > Int.MAX_VALUE)
                return "Choose a limit in whole steps of $step bytes per second"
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
            BandwidthTarget.Unlimited -> !limit.enabled
            is BandwidthTarget.Limit -> limit.enabled && limit.bytesPerSecond == target.bytesPerSecond
        }

        private fun alternateIs(alternate: NativeBandwidth.Alternate, bytes: Long, target: BandwidthTarget) = when (target) {
            BandwidthTarget.Unlimited -> alternate.zeroIsUnlimited && bytes == 0L
            is BandwidthTarget.Limit -> bytes == target.bytesPerSecond
        }

        /** Every field other than [field], and the alternate mode, must still read as reviewed. */
        fun unchangedExcept(reviewed: NativeBandwidth, observed: NativeBandwidth, field: BandwidthField): Boolean {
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
