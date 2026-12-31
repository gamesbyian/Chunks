package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One family of daemon or transfer settings ([S] observation, [F] field, [T] requested state).
 * Families only describe their native shape; [ClientSettingEdit] owns the safety workflow.
 */
internal interface ClientSettingFamily<S : Any, F : Any, T : Any> {
    /** A fresh bounded read, or null when it cannot be confirmed. */
    suspend fun read(): S?
    /** True when [write] itself calls [ClientOperationWriteBoundary] just before the wire, after its own last reads. */
    val marksWrite: Boolean get() = false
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

internal fun SettingEditOutcome<*>.recorded(): TransferActionResult = when (this) {
    is SettingEditOutcome.Verified, is SettingEditOutcome.Unchanged -> TransferActionResult.VERIFIED
    is SettingEditOutcome.Refused, is SettingEditOutcome.ChangedSinceReview -> TransferActionResult.REFUSED
    is SettingEditOutcome.Pending -> TransferActionResult.ACCEPTED
    is SettingEditOutcome.Uncertain -> TransferActionResult.UNCERTAIN
}

/** The saved-client ID these credentials would have. */
internal fun actionEnvironment(kind: RemoteBackendKind, credentials: RemoteCredentials, delugeHost: String? = null): String? = try {
    RemoteBackendIdentity.of(kind, credentials.endpoint, credentials.username, delugeHost).value
} catch (_: IllegalArgumentException) { null }

/** O077: how a setting change appears in the command history: of the client itself, or of the one transfer [hash]. */
internal class ClientSettingRecord(val kind: TransferActionKind, val hash: String = WHOLE_CLIENT, val environment: () -> String?) {
    companion object {
        /** Stands where a transfer's digest would be. No torrent has it. */
        const val WHOLE_CLIENT = "0000000000000000000000000000000000000000"
    }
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
    /** Null when the caller records the change itself. */
    private val record: ClientSettingRecord? = null
) {
    suspend fun apply(
        reviewed: S, field: F, target: T, checkBeforeWrite: (suspend () -> String?)? = null
    ): SettingEditOutcome<S> = if (record == null) applyNow(reviewed, field, target, checkBeforeWrite) {}
        else TransferActionLog.remote(record.environment(), record.hash, record.kind,
            SettingEditOutcome<S>::recorded) { applyNow(reviewed, field, target, checkBeforeWrite, it) }

    private suspend fun applyNow(
        reviewed: S, field: F, target: T, checkBeforeWrite: (suspend () -> String?)?, recordWrite: () -> Unit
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
            if (!family.marksWrite) context[ClientOperationWriteBoundary]?.beforeWrite()
            recordWrite()
            family.write(reviewed, field, target)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            return SettingEditOutcome.Refused(refused.message ?: tr("common.refused_by_the_client", "Refused by the client"))
        } catch (_: Exception) {
            return SettingEditOutcome.Uncertain(tr("common.the_clients_reply_was_lost_refresh_before",
                "The client's reply was lost; refresh before trying again"))
        }
        var last: S? = null
        repeat(readbackAttempts) { attempt ->
            if (attempt > 0) delay(readbackDelayMillis)
            val observed = read() ?: return@repeat
            last = observed
            if (family.satisfies(observed, field, target) && family.unchangedExcept(reviewed, observed, field))
                return SettingEditOutcome.Verified(observed)
        }
        return if (last == null) SettingEditOutcome.Uncertain(tr("rpc.client_setting_edit.could_not_read_the_client_after_the",
            "Could not read the client after the change"))
        else SettingEditOutcome.Pending(last, tr("rpc.client_setting_edit.the_client_does_not_yet_show_exactly",
            "The client does not yet show exactly the requested setting"))
    }

    private suspend fun read(): S? = try {
        family.read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
