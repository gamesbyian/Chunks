package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import io.github.gamesbyian.chunks.l10n.tr

/** One row: when, a private digest of the exact client and transfer, and fixed words for what happened. */
internal data class TransferAction(
    val id: Long, val at: Long, val transfer: String, val environment: String,
    val kind: TransferActionKind, val origin: TransferActionOrigin, val result: TransferActionResult
)

/**
 * F02.11 and F13.14: a bounded record on this device of the commands Chunks sent and what was confirmed. It keeps
 * no names, paths, addresses or hashes, and clearing it changes no client. Rows left as requested by a process that
 * ended say so; they are never sent again.
 */
internal class TransferActionStore(
    context: Context, private val clock: () -> Long = System::currentTimeMillis,
    private val writer: Executor = defaultWriter
) : TransferActionLog.Sink {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var rows: List<TransferAction>? = null
    private var writeTicket: Any? = null
    /** Never reused while this process runs: a command may settle after its row was cleared, dropped or trimmed. */
    private var lastId = 0L

    val enabled: Boolean get() = prefs.getBoolean(K_ENABLED, true)

    override fun requested(environment: String, identity: String, kind: TransferActionKind,
                           origin: TransferActionOrigin): Long? = synchronized(this) {
        if (!enabled) return null
        val now = clock()
        val current = load()
        val id = maxOf(lastId, current.lastOrNull()?.id ?: 0L) + 1
        lastId = id
        save((current + TransferAction(id, now, privateTransferRecordKey(environment, identity),
            environmentKey(environment), kind, origin, TransferActionResult.REQUESTED)).recent(now))
        id
    }

    override fun settled(id: Long, result: TransferActionResult) = synchronized(this) {
        val current = load()
        val row = current.firstOrNull { it.id == id && it.result != result } ?: return
        // A rule asks again on its own schedule; a held request that sent nothing would only crowd out real actions.
        save(if (result == TransferActionResult.REFUSED && row.origin != TransferActionOrigin.PERSON) current - row
            else current.map { if (it.id == id) it.copy(result = result) else it })
    }

    /** Oldest first. */
    fun read(): List<TransferAction> = synchronized(this) { load().recent(clock()) }

    data class Detail(val recording: Boolean, val actions: List<TransferAction>)

    /** The current recording policy and the exact transfer's history from one observation. */
    fun detail(key: UnifiedTransferKey): Detail = synchronized(this) {
        Detail(enabled, of(key.environment.value, key.actionIdentities()))
    }

    /** [identities]: every exact spelling a command for this one transfer may have used. */
    fun of(environment: String, identities: Set<String>): List<TransferAction> {
        if (identities.isEmpty()) return emptyList()
        val observed = read()
        if (observed.isEmpty()) return observed
        val digest = MessageDigest.getInstance("SHA-256")
        val keys = identities.mapNotNullTo(HashSet()) { historyKey(environment, it, digest) }
        return observed.filter { it.transfer in keys }
    }

    /** The records of many transfers in one pass, each oldest first. Transfers without any are left out. */
    fun of(keys: Collection<UnifiedTransferKey>): Map<UnifiedTransferKey, List<TransferAction>> {
        if (keys.isEmpty()) return emptyMap()
        val byTransfer = read().groupBy { it.transfer }
        if (byTransfer.isEmpty()) return emptyMap()
        val digest = MessageDigest.getInstance("SHA-256")
        return buildMap {
            for (key in keys) {
                var matches: MutableList<TransferAction>? = null
                for (identity in key.actionIdentities()) {
                    val stored = historyKey(key.environment.value, identity, digest) ?: continue
                    val history = byTransfer[stored] ?: continue
                    val records = matches ?: mutableListOf<TransferAction>().also { matches = it }
                    records.addAll(history)
                }
                matches?.let { records ->
                    records.sortBy { it.id }
                    put(key, records)
                }
            }
        }
    }

    private fun historyKey(environment: String, identity: String, digest: MessageDigest): String? =
        try { privateTransferRecordKey(environment, identity, digest) } catch (_: IllegalArgumentException) { null }

    /** False when Android did not confirm the change. */
    fun setEnabled(on: Boolean): Boolean = synchronized(this) {
        val saved = prefs.edit().putBoolean(K_ENABLED, on).commit()
        revision.update { it + 1 }
        saved
    }

    fun clear(): Boolean = synchronized(this) {
        // A write queued earlier must not restore cleared rows.
        writeTicket = null
        rows = emptyList()
        val saved = prefs.edit().remove(K_ROWS).commit()
        if (!saved) rows = null
        revision.update { it + 1 }
        saved
    }

    private fun List<TransferAction>.recent(now: Long): List<TransferAction> {
        val retained = (now - RETENTION_MS)..(now + CLOCK_SKEW_MS)
        if (size <= MAX_ROWS && all { it.at in retained }) return this
        return filter { it.at in retained }.takeLast(MAX_ROWS)
    }

    private fun load(): List<TransferAction> = rows ?: decode(prefs.getString(K_ROWS, null)).also { rows = it }

    /** The caller is about to send a command, so neither the encoding nor the disk write is awaited. */
    private fun save(next: List<TransferAction>) {
        rows = next
        if (writeTicket != null) return
        val ticket = Any()
        writeTicket = ticket
        writer.execute {
            synchronized(this) {
                if (writeTicket !== ticket) return@execute
                writeTicket = null
                prefs.edit().putString(K_ROWS, encode(requireNotNull(rows))).apply()
            }
            revision.update { it + 1 }
        }
    }

    companion object {
        const val MAX_ROWS = 500
        const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
        private const val CLOCK_SKEW_MS = 24L * 60 * 60 * 1000
        const val PREFS = "chunks_transfer_actions_v1"
        private const val K_ROWS = "rows"
        private const val K_ENABLED = "enabled"
        val revision = MutableStateFlow(0L)
        private val defaultWriter: Executor by lazy {
            Executors.newSingleThreadExecutor { Thread(it, "chunks-action-history").apply { isDaemon = true } }
        }
        @Volatile private var shared: TransferActionStore? = null

        /** One owner per process: the screens read the same rows the commands write. */
        fun shared(context: Context): TransferActionStore = shared ?: synchronized(this) {
            shared ?: TransferActionStore(context).also { shared = it }
        }

        fun environmentKey(environment: String): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(("chunks-action-environment\u0000$environment").toByteArray(Charsets.UTF_8))
            .toHexString()

        internal fun encode(rows: List<TransferAction>): String = JSONArray().apply {
            rows.forEach { put(JSONArray().put(it.id).put(it.at).put(it.transfer).put(it.environment)
                .put(it.kind.name).put(it.origin.name).put(it.result.name)) }
        }.toString()

        /** A row this version cannot read is dropped alone; the record is information, never authority. */
        internal fun decode(packed: String?): List<TransferAction> {
            val array = try { JSONArray(packed ?: return emptyList()) } catch (_: org.json.JSONException) { return emptyList() }
            return buildList {
                for (index in array.length() - 1 downTo 0) {
                    val action = runCatching {
                        val row = array.getJSONArray(index)
                        TransferAction(row.getLong(0), row.getLong(1), row.getString(2), row.getString(3),
                            TransferActionKind.valueOf(row.getString(4)), TransferActionOrigin.valueOf(row.getString(5)),
                            TransferActionResult.valueOf(row.getString(6)))
                    }.getOrNull() ?: continue
                    add(action)
                    if (size == MAX_ROWS) break
                }
            }.asReversed()
        }
    }
}

internal fun TransferAction.line(time: (Long) -> String = ::outcomeTime): String =
    tr("transfer_action_store.requested_by",
        "{time}: {kindLabel} · requested by {originLabel} · {resultLabel}.",
        time(at), kind.label, origin.label, result.label)
