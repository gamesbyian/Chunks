package io.github.gamesbyian.chunks.model

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** F13.14: what Chunks asked one exact client to do. Fixed words only; never a name, path, address or reply. */
enum class TransferActionKind(val label: String) {
    ADD("Add"), START("Start"), STOP("Stop"), RECHECK("Recheck"), REMOVE("Remove, keep files"),
    REMOVE_DATA("Remove and delete files"), DELETE_FILES("Delete files"), FILE_PRIORITY("File priorities"),
    LOCATION("Change folder"), MOVE_FILES("Move files"), RENAME_FILE("Rename a file"),
    TRACKERS("Edit trackers"), WEB_SEEDS("Edit web seeds"), ANNOUNCE("Ask trackers for peers"),
    LIMIT("Transfer limit"), QUEUE("Queue order"), COPY_JOB("Copy job"), RETIRE_SOURCE("Finish job move"),
    OPTION("Transfer option"), METADATA("Fetch metadata"), SMART_SEEDING("Smart Seeding"), FINISH_IN_ORDER("Finish in Order"),
    PEERS("Transfer peers"), PEER_BAN("Peer ban"),
    CLIENT_SPEED("Client speed limits"), CLIENT_SCHEDULE("Client speed schedule"), CLIENT_QUEUE("Client queue"),
    CLIENT_SEEDING("Client seeding limits"), CLIENT_CONNECTION("Client connection settings"),
    CLIENT_FILES("Client folders and file settings"),
    DELIVER("Deliver files"), PUBLISH("Copy files to Downloads"), EXTRACT("Extract archive files"),
    LABELS("Change labels"), PIECES("Reuse verified pieces"),
    RELEASE("Publish, change or withdraw a release")
}

/** Verified means a fresh read showed the effect. Accepted means only that the client took the request. */
enum class TransferActionResult(val label: String) {
    REQUESTED("requested, result not recorded"), VERIFIED("confirmed"), ACCEPTED("accepted, effect not confirmed"),
    REFUSED("refused, nothing changed"), UNCERTAIN("may have been applied, not confirmed"),
    FOUND_PRESENT("later check found the transfer"), FOUND_ABSENT("later check did not find the transfer")
}

/** Who asked. Anything that is not a named rule came from a person's own command. */
enum class TransferActionOrigin(val label: String) {
    PERSON("you"), RETRY("retry after an error"), STALL("stall watch"), CONDITIONS("transfer conditions"),
    STORAGE("storage hold"), DATA_LIMIT("data limit"), SEEDING("Smart Seeding"), ORDER("Finish in Order"),
    SERVICE("engine service"), FEED("automatic intake"), DELIVERY("folder delivery"), ARCHIVES("automatic extraction"),
    ROUTING("Smart Routing"), TIMER("a time you set"), PHONE("device rule")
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
    /** Transfers whose reviewed command already has a record, so the engine under it does not add a second one. */
    private val covered: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())

    private fun transfer(environment: String, identity: String) = environment + "\u0000" + identity.lowercase()

    /** Names the rule behind every command [block] sends from this thread. */
    fun <T> by(rule: TransferActionOrigin, block: () -> T): T {
        val previous = origin.get()
        origin.set(rule)
        try { return block() } finally { if (previous == null) origin.remove() else origin.set(previous) }
    }

    private fun request(environment: String, identity: String, kind: TransferActionKind,
                        by: TransferActionOrigin?): Long? {
        if (transfer(environment, identity) in covered) return null
        return try {
            sink?.requested(environment, identity, kind, by ?: origin.get() ?: TransferActionOrigin.PERSON)
        } catch (_: Exception) { null }
    }

    private fun settle(id: Long?, result: TransferActionResult) {
        if (id == null) return
        try { sink?.settled(id, result) } catch (_: Exception) { }
    }

    /** One reviewed command that settles later, possibly after a restart of the screen that sent it. */
    class Pending internal constructor(private val id: Long?, private val transfer: String) {
        /** May be called again when a later read learns more. */
        fun settled(result: TransferActionResult) {
            covered.remove(transfer)
            settle(id, result)
        }
    }

    /** Call immediately before dispatch, and settle the returned command exactly as its receipt settles. */
    fun begin(environment: String, identity: String, kind: TransferActionKind, by: TransferActionOrigin? = null): Pending {
        val id = request(environment, identity, kind, by)
        return Pending(id, transfer(environment, identity).also { covered.add(it) })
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
                settle(id, TransferActionResult.UNCERTAIN)
                throw failure
            }
            settle(id, result(value))
            return value
        } finally { nested.remove() }
    }

    /**
     * Reports file work that has its own journal and has already finished, so nothing is recorded for a pass that
     * found everything done before. [identity] is null when the exact transfer is not proven.
     */
    fun finished(environment: String, identity: String?, kind: TransferActionKind, result: TransferActionResult,
                 by: TransferActionOrigin? = null) {
        if (identity != null) settle(request(environment, identity, kind, by), result)
    }

    /** The one action that the separate file writes of a reviewed change belong to. */
    private class Batch : AbstractCoroutineContextElement(Batch) {
        companion object Key : CoroutineContext.Key<Batch>
        var asked = false
        var id: Long? = null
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
            settle(batch.id, TransferActionResult.UNCERTAIN)
            throw failure
        }
        settle(batch.id, if (complete(value)) batch.result else TransferActionResult.UNCERTAIN)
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
        var id: Long? = null
        val value = try {
            block { if (id == null && environment != null) id = request(environment, identity, kind, rule) }
        } catch (failure: Throwable) {
            settle(id, TransferActionResult.UNCERTAIN)
            throw failure
        }
        settle(id, result(value))
        return value
    }
}
