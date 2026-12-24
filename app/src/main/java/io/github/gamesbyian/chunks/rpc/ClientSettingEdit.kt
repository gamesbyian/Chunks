package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * One family of daemon or transfer settings ([S] observation, [F] field, [T] requested state).
 * Families only describe their native shape; [ClientSettingEdit] owns the safety workflow.
 */
internal interface ClientSettingFamily<S : Any, F : Any, T : Any> {
    /** A fresh bounded read, or null when it cannot be confirmed. */
    suspend fun read(): S?
    /** ONE write of only [field]'s native keys. [ClientRefusedException] means nothing was sent. */
    suspend fun write(reviewed: S, field: F, target: T)
    /** Null when [target] is exactly expressible on this observed client, else why not. */
    fun representable(reviewed: S, field: F, target: T): String?
    fun satisfies(observed: S, field: F, target: T): Boolean
    /** Every field other than [field] still reads as reviewed. */
    fun unchangedExcept(reviewed: S, observed: S, field: F): Boolean
}

/** Result of one native setting edit. Only [Verified] means the change was observed. */
internal sealed interface SettingEditOutcome<out S> {
    data class Verified<S>(val observed: S) : SettingEditOutcome<S>
    /** Nothing was written: the fresh read already showed the requested state. */
    data class Unchanged<S>(val observed: S) : SettingEditOutcome<S>
    /** Nothing was written: the client changed since the person reviewed it. */
    data class ChangedSinceReview<S>(val observed: S?) : SettingEditOutcome<S>
    /** Nothing was written (unrepresentable value, unsupported field or definite refusal). */
    data class Refused(val reason: String) : SettingEditOutcome<Nothing>
    /** Acknowledged, but readback did not show exactly the requested state. */
    data class Pending<S>(val observed: S?, val reason: String) : SettingEditOutcome<S>
    /** Delivery unknown. Refresh read-only; never repeat automatically. */
    data class Uncertain(val reason: String) : SettingEditOutcome<Nothing>
}

/** The exact transfer a setting belongs to; a null [environment] records nothing. */
internal class SettingEditTransfer(val environment: String?, val hash: String, val kind: TransferActionKind)

private fun recordedSetting(outcome: SettingEditOutcome<*>): TransferActionResult = when (outcome) {
    is SettingEditOutcome.Verified, is SettingEditOutcome.Unchanged -> TransferActionResult.VERIFIED
    is SettingEditOutcome.ChangedSinceReview, is SettingEditOutcome.Refused -> TransferActionResult.REFUSED
    is SettingEditOutcome.Pending -> TransferActionResult.ACCEPTED
    is SettingEditOutcome.Uncertain -> TransferActionResult.UNCERTAIN
}

/**
 * The shared setting edit workflow: a fresh read must equal the reviewed observation
 * (compare-before-write), exactly one write of one field is sent under the caller's write fence,
 * and an independent read must show that field as requested with every other field as reviewed.
 * No replay after an unknown outcome.
 */
internal class ClientSettingEdit<S : Any, F : Any, T : Any>(
    private val family: ClientSettingFamily<S, F, T>,
    private val readbackAttempts: Int = 6,
    private val readbackDelayMillis: Long = 500,
    /** Set when the family belongs to one transfer, so that its command history shows the change. */
    private val transfer: SettingEditTransfer? = null
) {
    suspend fun apply(
        reviewed: S, field: F, target: T, checkBeforeWrite: (suspend () -> String?)? = null
    ): SettingEditOutcome<S> {
        val job = transfer ?: return edit(reviewed, field, target, checkBeforeWrite) {}
        return TransferActionLog.remote(job.environment, job.hash, job.kind, ::recordedSetting) { beforeWrite ->
            edit(reviewed, field, target, checkBeforeWrite, beforeWrite)
        }
    }

    private suspend fun edit(
        reviewed: S, field: F, target: T, checkBeforeWrite: (suspend () -> String?)?, beforeWrite: () -> Unit
    ): SettingEditOutcome<S> {
        family.representable(reviewed, field, target)?.let { return SettingEditOutcome.Refused(it) }
        val fresh = read() ?: return SettingEditOutcome.ChangedSinceReview(null)
        if (fresh != reviewed) return SettingEditOutcome.ChangedSinceReview(fresh)
        if (family.satisfies(fresh, field, target)) return SettingEditOutcome.Unchanged(fresh)
        try {
            val context = currentCoroutineContext()
            checkBeforeWrite?.invoke()?.let { return SettingEditOutcome.Refused(it) }
            context.ensureActive()
            RemoteWriteOwnerFence.check()
            context[ClientOperationWriteBoundary]?.beforeWrite()
            beforeWrite()
            family.write(reviewed, field, target)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            return SettingEditOutcome.Refused(refused.message ?: "Refused by the client")
        } catch (_: Exception) {
            return SettingEditOutcome.Uncertain("The client's reply was lost; refresh before trying again")
        }
        var last: S? = null
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            val observed = read() ?: return@repeat
            last = observed
            if (family.satisfies(observed, field, target) && family.unchangedExcept(reviewed, observed, field))
                return SettingEditOutcome.Verified(observed)
        }
        return if (last == null) SettingEditOutcome.Uncertain("Could not read the client after the change")
        else SettingEditOutcome.Pending(last, "The client does not yet show exactly the requested setting")
    }

    private suspend fun read(): S? = try {
        family.read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
