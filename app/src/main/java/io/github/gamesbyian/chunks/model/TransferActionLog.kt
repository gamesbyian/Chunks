package io.github.gamesbyian.chunks.model

import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** F13.14: what Chunks asked one exact client to do. Fixed words only; never a name, path, address or reply. */
enum class TransferActionKind(private val labelMessage: Message) {
    ADD(message("common.add", "Add")), START(message("common.start", "Start")), STOP(message("common.stop", "Stop")), RECHECK(message("common.recheck", "Recheck")), REMOVE(message("common.remove_keep_files", "Remove, keep files")),
    REMOVE_DATA(message("common.remove_and_delete_files", "Remove and delete files")), DELETE_FILES(message("model.transfer_action_log.delete_files", "Delete files")), FILE_PRIORITY(message("common.file_priorities", "File priorities")),
    LOCATION(message("common.change_folder", "Change folder")), MOVE_FILES(message("common.move_files", "Move files")), RENAME_FILE(message("model.transfer_action_log.rename_a_file", "Rename a file")),
    TRACKERS(message("model.transfer_action_log.edit_trackers", "Edit trackers")), WEB_SEEDS(message("model.transfer_action_log.edit_web_seeds", "Edit web seeds")), ANNOUNCE(message("common.ask_trackers_for_peers", "Ask trackers for peers")),
    LIMIT(message("common.transfer_limit", "Transfer limit")), QUEUE(message("model.transfer_action_log.queue_order", "Queue order")), COPY_JOB(message("common.copy_job", "Copy job")), RETIRE_SOURCE(message("model.transfer_action_log.finish_job_move",
        "Finish job move")),
    OPTION(message("model.transfer_action_log.transfer_option", "Transfer option")), METADATA(message("common.fetch_metadata", "Fetch metadata")), SMART_SEEDING(message("common.smart_seeding", "Smart Seeding")), FINISH_IN_ORDER(message("common.finish_in_order_2",
        "Finish in Order")),
    PEERS(message("model.transfer_action_log.transfer_peers", "Transfer peers")), PEER_BAN(message("model.transfer_action_log.peer_ban", "Peer ban")),
    CLIENT_SPEED(message("model.transfer_action_log.client_speed_limits", "Client speed limits")), CLIENT_SCHEDULE(message("model.transfer_action_log.client_speed_schedule", "Client speed schedule")), CLIENT_QUEUE(message("model.transfer_action_log.client_queue",
        "Client queue")),
    CLIENT_SEEDING(message("model.transfer_action_log.client_seeding_limits", "Client seeding limits")), CLIENT_CONNECTION(message("model.transfer_action_log.client_connection_settings",
        "Client connection settings")),
    CLIENT_FILES(message("model.transfer_action_log.client_folders_and_file_settings", "Client folders and file settings")),
    DELIVER(message("model.transfer_action_log.deliver_files", "Deliver files")), PUBLISH(message("model.transfer_action_log.copy_files_to_downloads", "Copy files to Downloads")), EXTRACT(message("model.transfer_action_log.extract_archive_files",
        "Extract archive files")),
    LABELS(message("model.transfer_action_log.change_labels", "Change labels")), PIECES(message("model.transfer_action_log.reuse_verified_pieces", "Reuse verified pieces")),
    RELEASE(message("model.transfer_action_log.publish_change_or_withdraw_a_release", "Publish, change or withdraw a release"));
    val label: String get() = labelMessage.text
}

/** Verified means a fresh read showed the effect. Accepted means only that the client took the request. */
enum class TransferActionResult(private val labelMessage: Message) {
    REQUESTED(message("model.transfer_action_log.requested_result_not_recorded", "requested, result not recorded")), VERIFIED(message("model.transfer_action_log.confirmed", "confirmed")), ACCEPTED(message("model.transfer_action_log.accepted_effect_not_confirmed",
        "accepted, effect not confirmed")),
    REFUSED(message("model.transfer_action_log.refused_nothing_changed", "refused, nothing changed")), UNCERTAIN(message("model.transfer_action_log.may_have_been_applied_not_confirmed",
        "may have been applied, not confirmed")),
    FOUND_PRESENT(message("model.transfer_action_log.later_check_found_the_transfer", "later check found the transfer")), FOUND_ABSENT(message("model.transfer_action_log.later_check_did_not_find_the_transfer",
        "later check did not find the transfer"));
    val label: String get() = labelMessage.text
}

/** Who asked. Anything that is not a named rule came from a person's own command. */
enum class TransferActionOrigin(private val labelMessage: Message) {
    PERSON(message("model.transfer_action_log.you", "you")), RETRY(message("model.transfer_action_log.retry_after_an_error", "retry after an error")), STALL(message("model.transfer_action_log.stall_watch", "stall watch")), CONDITIONS(message("model.transfer_action_log.transfer_conditions",
        "transfer conditions")),
    STORAGE(message("model.transfer_action_log.storage_hold", "storage hold")), DATA_LIMIT(message("model.transfer_action_log.data_limit", "data limit")), SEEDING(message("common.smart_seeding", "Smart Seeding")), ORDER(message("common.finish_in_order_2",
        "Finish in Order")),
    SERVICE(message("model.transfer_action_log.engine_service", "engine service")), FEED(message("model.transfer_action_log.automatic_intake", "automatic intake")), DELIVERY(message("model.transfer_action_log.folder_delivery", "folder delivery")), ARCHIVES(message("model.transfer_action_log.automatic_extraction",
        "automatic extraction")),
    ROUTING(message("common.smart_routing", "Smart Routing")), TIMER(message("model.transfer_action_log.a_time_you_set", "a time you set")), PHONE(message("model.transfer_action_log.device_rule", "device rule"));
    val label: String get() = labelMessage.text
}

/** Names the rule behind the commands a coroutine sends. */
class TransferActionRule(val origin: TransferActionOrigin) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransferActionRule>
}

/**
 * The one path every command funnel reports through. It observes and never decides: a missing or failing [sink]
 * cannot change a command, and nothing read back from the records can authorize or repeat one.
 */
object TransferActionLog {
    interface Sink {
        /** An opaque id for [settled], or null when nothing is kept. */
        fun requested(environment: String, identity: String, kind: TransferActionKind, origin: TransferActionOrigin): Long?
        fun settled(id: Long, result: TransferActionResult)
    }

    @Volatile var sink: Sink? = null

    private val origin = ThreadLocal<TransferActionOrigin?>()
    private val nested = ThreadLocal<Boolean?>()
    /** Active reviewed commands cover their nested engine records until each command first settles. */
    private val covered = ConcurrentHashMap<String, Int>()

    private fun transfer(environment: String, identity: String) = environment + "\u0000" + identity.lowercase()

    /** Names the rule behind every command [block] sends from this thread. */
    fun <T> by(rule: TransferActionOrigin, block: () -> T): T {
        val previous = origin.get()
        origin.set(rule)
        try { return block() } finally { if (previous == null) origin.remove() else origin.set(previous) }
    }

    internal class Recorded(private val sink: Sink, private val id: Long) {
        fun settle(result: TransferActionResult) {
            try { sink.settled(id, result) } catch (_: Exception) { }
        }
    }

    private fun record(target: Sink, environment: String, identity: String, kind: TransferActionKind,
                       by: TransferActionOrigin?): Recorded? = try {
        target.requested(environment, identity, kind, by ?: origin.get() ?: TransferActionOrigin.PERSON)
            ?.let { Recorded(target, it) }
    } catch (_: Exception) { null }

    private fun request(environment: String, identity: String, kind: TransferActionKind,
                        by: TransferActionOrigin?): Recorded? {
        val target = sink ?: return null
        return if (covered.containsKey(transfer(environment, identity))) null
            else record(target, environment, identity, kind, by)
    }

    /** One reviewed command that settles later, possibly after a restart of the screen that sent it. */
    class Pending internal constructor(private val record: Recorded?, private var coveredTransfer: String?) {
        /** May record subsequent readback, but only the original settlement releases this command's cover. */
        @Synchronized
        fun settled(result: TransferActionResult) {
            coveredTransfer?.let { key ->
                covered.computeIfPresent(key) { _, count -> (count - 1).takeIf { it > 0 } }
                coveredTransfer = null
            }
            record?.settle(result)
        }
    }

    /** Call immediately before dispatch, and settle the returned command exactly as its receipt settles. */
    fun begin(environment: String, identity: String, kind: TransferActionKind, by: TransferActionOrigin? = null): Pending {
        val target = sink ?: return Pending(null, null)
        val key = transfer(environment, identity)
        val outer = covered.merge(key, 1) { count, _ -> count + 1 } == 1
        val id = if (outer) record(target, environment, identity, kind, by) else null
        return Pending(id, key)
    }

    /**
     * Reports one blocking command. Only the outermost command counts, so a compound one is a single action.
     * [identity] returns null when the exact transfer is not proven, and then nothing is recorded.
     */
    fun <T> blocking(environment: String, kind: TransferActionKind, identity: () -> String?,
                     result: (T) -> TransferActionResult, block: () -> T): T {
        if (sink == null || nested.get() == true) return block()
        nested.set(true)
        try {
            val id = try { identity() } catch (_: Exception) { null }?.let { request(environment, it, kind, null) }
            val value = try { block() } catch (failure: Throwable) {
                id?.settle(TransferActionResult.UNCERTAIN)
                throw failure
            }
            val outcome = result(value)
            id?.settle(outcome)
            return value
        } finally { nested.remove() }
    }

    /**
     * Reports file work that has its own journal and has already finished, so nothing is recorded for a pass that
     * found everything done before. [identity] is null when the exact transfer is not proven.
     */
    fun finished(environment: String, identity: String?, kind: TransferActionKind, result: TransferActionResult,
                 by: TransferActionOrigin? = null) {
        if (identity != null) request(environment, identity, kind, by)?.settle(result)
    }

    /** The one action that the separate file writes of a reviewed change belong to. */
    private class Batch : AbstractCoroutineContextElement(Batch) {
        companion object Key : CoroutineContext.Key<Batch>
        var asked = false
        var id: Recorded? = null
        var result = TransferActionResult.VERIFIED
        fun add(next: TransferActionResult) { if (next != TransferActionResult.VERIFIED && result != TransferActionResult.UNCERTAIN) result = next }
    }

    /**
     * Reports every [remote] command that [block] sends for one transfer as a single action, so a change to hundreds
     * of files is one row. A change that stopped partway is uncertain as a whole, whatever its first writes showed.
     */
    suspend fun <T> batch(complete: (T) -> Boolean, block: suspend () -> T): T {
        val batch = Batch()
        val value = try { withContext(batch) { block() } } catch (failure: Throwable) {
            batch.id?.settle(TransferActionResult.UNCERTAIN)
            throw failure
        }
        val outcome = if (complete(value)) batch.result else TransferActionResult.UNCERTAIN
        batch.id?.settle(outcome)
        return value
    }

    /**
     * Reports one suspending command. [block] calls its argument immediately before the first write, so a refusal by
     * the checks before it leaves no record. Null [environment] means the exact client is not proven.
     */
    suspend fun <T> remote(environment: String?, identity: String, kind: TransferActionKind,
                           result: (T) -> TransferActionResult, block: suspend (beforeWrite: () -> Unit) -> T): T {
        val rule = currentCoroutineContext()[TransferActionRule]?.origin ?: origin.get()
        val batch = currentCoroutineContext()[Batch]
        if (batch != null) return block {
            if (!batch.asked && environment != null) {
                batch.asked = true
                batch.id = request(environment, identity, kind, rule)
            }
        }.also { batch.add(result(it)) }
        var id: Recorded? = null
        val value = try {
            block { if (id == null && environment != null) id = request(environment, identity, kind, rule) }
        } catch (failure: Throwable) {
            id?.settle(TransferActionResult.UNCERTAIN)
            throw failure
        }
        val outcome = result(value)
        id?.settle(outcome)
        return value
    }
}
