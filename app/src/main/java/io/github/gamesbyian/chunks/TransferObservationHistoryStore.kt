package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in durable observations for an authorized owner and exact transfer. No torrent metadata is stored. */
internal class TransferObservationHistoryStore(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    data class History(
        val enabledAfter: Long, val changes: List<ObservedChange>, val generation: String,
        val saveObservations: Boolean = true, val commands: Commands? = null
    )

    data class Commands(val enabledAt: Long, val receipts: List<CommandReceipt>)
    data class CommandReceipt(val id: String, val kind: ProtocolOperationKind, val requestedAt: Long,
                              val outcome: CommandOutcome? = null, val settledAt: Long? = null)
    enum class CommandOutcome { VERIFIED, REFUSED, ACKNOWLEDGED, UNCERTAIN }

    enum class Edit { ENABLE, CLEAR, DISABLE }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Removes expired entries and accepts events from at most one current Details observation. */
    fun observe(scope: String, hash: String, at: Long?, changes: List<ObservedChange>): History? = synchronized(lock) {
        val key = transferObservationHistoryKey(scope, hash)
        val current = readKey(key) ?: return@synchronized null
        val now = clock()
        if (current.expired(now)) {
            commit(key, null)
            return@synchronized null
        }
        val recent = current.recent(now)
        val newRows = if (current.saveObservations && at != null && at > current.enabledAfter && at in (now - RETENTION_MILLIS)..now &&
            at >= (recent.changes.lastOrNull()?.atEpochMillis ?: 0L)) {
            changes.filter { it.atEpochMillis == at && it.text in TransferChangeRecord.changeLabels }
        } else emptyList()
        val next = recent.copy(changes = (recent.changes + newRows).distinct().takeLast(TransferChangeRecord.MAX_CHANGES))
        if (next != current) commit(key, next)
        next
    }

    /** A cancelled or stale UI edit cannot reset a newer review's retained observations. */
    fun edit(scope: String, hash: String, expectedGeneration: String?, edit: Edit): History? = synchronized(lock) {
        val key = transferObservationHistoryKey(scope, hash)
        val now = clock()
        pruneExpired(now)
        val before = readKey(key)
        check(before?.generation == expectedGeneration) { "History changed before the edit" }
        val next = when (edit) {
            Edit.ENABLE -> {
                check(before?.saveObservations != true && (before != null || prefs.all.size < MAX_HISTORIES)) { "History slots are full" }
                History(now, emptyList(), UUID.randomUUID().toString(), commands = before?.commands)
            }
            Edit.CLEAR -> {
                check(before != null && before.saveObservations) { "History is not enabled" }
                before.copy(enabledAfter = maxOf(now, before.enabledAfter), changes = emptyList(), generation = UUID.randomUUID().toString())
            }
            Edit.DISABLE -> before?.takeIf { it.commands != null }?.copy(saveObservations = false, changes = emptyList(),
                generation = UUID.randomUUID().toString())
        }
        commit(key, next)
        next
    }

    fun editCommands(scope: String, hash: String, expected: Commands?, enable: Boolean, authorized: () -> Boolean): Commands? =
        synchronized(lock) {
            val key = transferObservationHistoryKey(scope, hash)
            val now = clock()
            pruneExpired(now)
            val before = readKey(key)
            check(before?.commands == expected && authorized()) { "Command history changed before the edit" }
            if (before == null) check(enable && prefs.all.size < MAX_HISTORIES) { "History slots are full" }
            val next = if (enable) {
                (before ?: History(now, emptyList(), UUID.randomUUID().toString(), saveObservations = false))
                    .copy(commands = Commands(now, emptyList()))
            } else before?.takeIf { it.saveObservations }?.copy(commands = null)
            commit(key, next)
            commandUpdates.update { it + 1 }
            next?.commands
        }

    fun recordCommandRequest(scope: String, hash: String, kind: ProtocolOperationKind, authorized: () -> Boolean): String? =
        synchronized(lock) {
            val key = transferObservationHistoryKey(scope, hash)
            val now = clock()
            val history = readKey(key)?.takeUnless { it.expired(now) }?.recent(now) ?: return@synchronized null
            val commands = history.commands ?: return@synchronized null
            if (!authorized() || now < (commands.receipts.lastOrNull()?.requestedAt ?: commands.enabledAt)) return@synchronized null
            val event = CommandReceipt(UUID.randomUUID().toString(), kind, now)
            commit(key, history.copy(commands = commands.copy(receipts = (commands.receipts + event).takeLast(MAX_COMMANDS))))
            commandUpdates.update { it + 1 }
            event.id
        }

    fun recordCommandOutcome(scope: String, hash: String, id: String, outcome: CommandOutcome, authorized: () -> Boolean) =
        synchronized(lock) {
            val key = transferObservationHistoryKey(scope, hash)
            val now = clock()
            val history = readKey(key)?.takeUnless { it.expired(now) }?.recent(now) ?: return@synchronized
            val commands = history.commands ?: return@synchronized
            val event = commands.receipts.singleOrNull { it.id == id && it.outcome == null } ?: return@synchronized
            if (!authorized() || now < event.requestedAt) return@synchronized
            val settled = event.copy(outcome = outcome, settledAt = now)
            commit(key, history.copy(commands = commands.copy(receipts = commands.receipts.map { if (it.id == id) settled else it })))
            commandUpdates.update { it + 1 }
        }

    /** Read-only visibility check for text copied from an already displayed history. */
    fun confirmsReview(scope: String, hash: String, reviewed: History): Boolean = synchronized(lock) {
        val now = clock()
        val current = readKey(transferObservationHistoryKey(scope, hash)) ?: return@synchronized false
        !current.expired(now) && current.recent(now) == reviewed
    }

    fun confirmsCommandsReview(scope: String, hash: String, reviewed: Commands): Boolean = synchronized(lock) {
        readKey(transferObservationHistoryKey(scope, hash))?.recent(clock())?.commands == reviewed
    }

    /** Also expires histories belonging to transfers that are no longer reachable in Details. */
    fun pruneExpired() = synchronized(lock) { pruneExpired(clock()) }

    private fun pruneExpired(now: Long) {
        val existing = prefs.all
        check(existing.size <= MAX_HISTORIES) { "History store exceeds capacity" }
        existing.forEach { (key, value) ->
            if (key in unverified || !digestPattern.matches(key) || value !is String) return@forEach
            val current = try { decode(value) } catch (_: org.json.JSONException) { null }
                catch (_: IllegalStateException) { null } ?: return@forEach
            val next = if (current.expired(now)) null else current.recent(now)
            if (next != current) commit(key, next)
        }
    }

    private fun History.expired(now: Long): Boolean = !observationsActive(now) && activeCommands(now) == null

    private fun History.observationsActive(now: Long) = saveObservations &&
        (changes.lastOrNull()?.atEpochMillis ?: enabledAfter) >= now - RETENTION_MILLIS

    private fun History.activeCommands(now: Long) = commands?.takeIf {
        (it.receipts.lastOrNull()?.requestedAt ?: it.enabledAt) >= now - RETENTION_MILLIS
    }

    private fun History.recent(now: Long) = copy(saveObservations = observationsActive(now),
        changes = changes.filter { it.atEpochMillis >= now - RETENTION_MILLIS },
        commands = activeCommands(now)?.let { section ->
            section.copy(receipts = section.receipts.filter { it.requestedAt >= now - RETENTION_MILLIS })
        })

    private fun commit(key: String, history: History?) {
        unverified.add(key)
        val editor = prefs.edit()
        if (history == null) editor.remove(key)
        else editor.putString(key, JSONArray().put(history.enabledAfter).put(JSONArray().apply {
            history.changes.forEach { put(JSONArray().put(it.atEpochMillis).put(it.text)) }
        }).put(history.generation).apply {
            if (!history.saveObservations || history.commands != null) put(JSONObject().put("observations", history.saveObservations).apply {
                history.commands?.let { commands -> put("commands", JSONArray().put(commands.enabledAt).put(JSONArray().apply {
                    commands.receipts.forEach { item ->
                        put(JSONArray().put(item.id).put(item.kind.name).put(item.requestedAt).apply {
                            if (item.outcome != null) put(item.outcome.name).put(item.settledAt)
                        })
                    }
                })) }
            })
        }.toString())
        check(editor.commit() && decode(prefs.getString(key, null)) == history) { "History write could not be confirmed" }
        unverified.remove(key)
    }

    private fun readKey(key: String): History? {
        check(key !in unverified) { "A history write could not be confirmed" }
        return decode(prefs.getString(key, null))
    }

    private fun decode(packed: String?): History? {
        if (packed == null) return null
        check(packed.length <= MAX_PACKED)
        val root = JSONArray(packed)
        check(root.length() in 2..4)
        val enabledAfter = timestamp(root, 0)
        val generation = if (root.length() == 2) "legacy-$enabledAfter" else root.getString(2)
        check(generation == "legacy-$enabledAfter" || generationPattern.matches(generation))
        val rows = root.getJSONArray(1)
        check(rows.length() <= TransferChangeRecord.MAX_CHANGES)
        val changes = List(rows.length()) { i ->
            val row = rows.getJSONArray(i)
            check(row.length() == 2)
            val at = timestamp(row, 0)
            val text = row.get(1) as? String
            check(at > enabledAfter && text in TransferChangeRecord.changeLabels)
            ObservedChange(at, requireNotNull(text))
        }
        check(changes.zipWithNext().all { (before, after) -> before.atEpochMillis <= after.atEpochMillis } &&
            changes.distinct().size == changes.size)
        val extra = if (root.length() == 4) root.getJSONObject(3) else null
        val saveObservations = if (extra == null) true else requireNotNull(extra.get("observations") as? Boolean)
        check(saveObservations || changes.isEmpty())
        val commands = if (extra?.has("commands") == true) decodeCommands(extra.getJSONArray("commands")) else null
        check(extra == null || extra.length() == (if (commands == null) 1 else 2))
        check(saveObservations || commands != null)
        return History(enabledAfter, changes, generation, saveObservations, commands)
    }

    private fun decodeCommands(section: JSONArray): Commands {
        check(section.length() == 2)
        val enabled = timestamp(section, 0)
        val rows = section.getJSONArray(1)
        check(rows.length() <= MAX_COMMANDS)
        val ids = hashSetOf<String>()
        val receipts = List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            val id = row.getString(0)
            val kind = ProtocolOperationKind.valueOf(row.getString(1))
            val requested = timestamp(row, 2)
            check(generationPattern.matches(id) && ids.add(id) && requested >= enabled && row.length() in setOf(3, 5))
            if (row.length() == 3) CommandReceipt(id, kind, requested)
            else CommandReceipt(id, kind, requested, CommandOutcome.valueOf(row.getString(3)),
                timestamp(row, 4).also { check(it >= requested) })
        }
        check(receipts.zipWithNext().all { (before, after) -> before.requestedAt <= after.requestedAt })
        return Commands(enabled, receipts)
    }

    private fun timestamp(row: JSONArray, index: Int): Long = when (val value = row.get(index)) {
        is Int -> value.toLong().also { check(it >= 0) }
        is Long -> value.also { check(it in 0 until Long.MAX_VALUE) }
        else -> error("Invalid history timestamp")
    }

    companion object {
        const val MAX_HISTORIES = 32
        const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
        const val MAX_COMMANDS = 32
        private const val MAX_PACKED = 16_384
        private val commandUpdates = MutableStateFlow(0L)
        val commandsRevision = commandUpdates.asStateFlow()
        internal const val PREFS = "chunks_observed_transfer_history_v1"
        private val lock = Any()
        private val unverified = mutableSetOf<String>()
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val generationPattern = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}

private val historyHashPattern = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

internal fun transferObservationHistoryKey(scope: String, hash: String): String {
    require(scope.isNotBlank() && scope.length <= 8192 && historyHashPattern.matches(hash))
    val identity = (scope + '\u0000' + hash.uppercase(Locale.ROOT)).toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(identity).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
