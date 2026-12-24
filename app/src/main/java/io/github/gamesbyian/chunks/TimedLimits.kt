package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionRule
import io.github.gamesbyian.chunks.rpc.BandwidthEditOutcome
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * O043: a saved remote client's normal download or upload limit, set for a chosen time. At the end a fresh read must
 * still show the limit Chunks set; only then does the earlier one go back. Shares the pass of [TemporarySpeedMode]. An
 * rTorrent ID already names its server and account, so there the binding is the ID, and its own loops settle it.
 */
internal object TimedLimits {
    data class Timed(
        val profileId: String, val binding: String, val field: BandwidthField,
        /** What Chunks set, and what was there before. */
        val set: BandwidthTarget, val earlier: BandwidthTarget,
        val endsAtMillis: Long, val nextTryMillis: Long = endsAtMillis,
        /** The change back was sent and not confirmed: only a read may settle it. */
        val sent: Boolean = false,
        /** Held by a [PhoneSpeedRules] rule, which moves the end while the phone's state lasts. */
        val lease: Boolean = false
    ) {
        init { require(field == BandwidthField.DOWNLOAD || field == BandwidthField.UPLOAD) }
        val rTorrent get() = binding == profileId
    }

    data class Result(val profileId: String, val field: BandwidthField, val atMillis: Long, val text: String)

    fun limitOf(value: NativeBandwidth, field: BandwidthField) =
        if (field == BandwidthField.DOWNLOAD) value.download else value.upload

    /** What to go back to. A limit that is off goes back to off; any separate saved rate is not kept. */
    fun targetOf(limit: NativeBandwidth.Limit): BandwidthTarget =
        if (limit.enabled) BandwidthTarget.Limit(limit.bytesPerSecond) else BandwidthTarget.Unlimited

    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_timed_limits_v1", Context.MODE_PRIVATE)

        /** Null when the saved list cannot be read: nothing is changed back until it is reset. */
        fun limitsOrNull(): List<Timed>? = synchronized(LOCK) {
            try {
                val all = JSONArray(prefs.getString(K_LIMITS, "[]"))
                (0 until all.length()).map { decode(all.getJSONObject(it)) }
            } catch (_: Exception) { null }
        }

        fun results(): List<Result> = synchronized(LOCK) {
            try {
                val all = JSONArray(prefs.getString(K_RESULTS, "[]"))
                (0 until all.length()).map { i -> all.getJSONObject(i).let { o ->
                    Result(o.getString("p"), BandwidthField.valueOf(o.getString("f")), o.getLong("t"), o.getString("x")) } }
            } catch (_: Exception) { emptyList() }
        }

        /** One per client and direction. */
        fun put(limit: Timed): Boolean = synchronized(LOCK) {
            val rest = limitsOrNull()?.filterNot { it.profileId == limit.profileId && it.field == limit.field } ?: return@synchronized false
            write(rest + limit, null)
        }

        fun replace(expected: Timed, next: Timed): Boolean = synchronized(LOCK) {
            val all = limitsOrNull() ?: return@synchronized false
            expected in all && write(all.map { if (it == expected) next else it }, null)
        }

        fun finish(expected: Timed, at: Long, text: String): Boolean = synchronized(LOCK) {
            val all = limitsOrNull() ?: return@synchronized false
            expected in all && write(all - expected, Result(expected.profileId, expected.field, at, text))
        }

        /** The person took over: this limit stays. */
        fun forget(profileId: String, field: BandwidthField): Boolean = synchronized(LOCK) {
            val all = limitsOrNull() ?: return@synchronized false
            val rest = all.filterNot { it.profileId == profileId && it.field == field }
            rest.size == all.size || write(rest, null)
        }

        fun reset(): Boolean = synchronized(LOCK) {
            try { prefs.edit().clear().commit() } catch (_: RuntimeException) { false }
        }

        private fun write(all: List<Timed>, result: Result?): Boolean = try {
            val edit = prefs.edit().putString(K_LIMITS, JSONArray().apply { all.forEach { put(encode(it)) } }.toString())
            if (result != null) {
                val kept = (results().filterNot { it.profileId == result.profileId && it.field == result.field } + result).takeLast(MAX_RESULTS)
                edit.putString(K_RESULTS, JSONArray().apply { kept.forEach {
                    put(JSONObject().put("p", it.profileId).put("f", it.field.name).put("t", it.atMillis).put("x", it.text))
                } }.toString())
            }
            edit.commit()
        } catch (_: RuntimeException) { false }

        private companion object {
            val LOCK = Any()
            const val K_LIMITS = "limits"
            const val K_RESULTS = "results"
            const val MAX_RESULTS = 20

            /** Zero is unlimited here; a limit is always positive. */
            fun wire(target: BandwidthTarget) = if (target is BandwidthTarget.Limit) target.bytesPerSecond else 0L
            fun target(bytes: Long) = if (bytes == 0L) BandwidthTarget.Unlimited else BandwidthTarget.Limit(bytes.also { require(it > 0) })
            fun encode(t: Timed) = JSONObject().put("p", t.profileId).put("b", t.binding).put("f", t.field.name)
                .put("s", wire(t.set)).put("e", wire(t.earlier)).put("at", t.endsAtMillis).put("next", t.nextTryMillis).put("sent", t.sent).put("lease", t.lease)
            fun decode(o: JSONObject) = Timed(o.getString("p"), o.getString("b"), BandwidthField.valueOf(o.getString("f")),
                target(o.getLong("s")), target(o.getLong("e")), o.getLong("at"), o.getLong("next"), o.getBoolean("sent"), o.optBoolean("lease"))
        }
    }

    /**
     * After a manual change of one normal limit: saves its end if a time was chosen and the change was confirmed. Any
     * other confirmed change of it ends an earlier timed one, because the person took over. Returns text to add, or null.
     */
    suspend fun record(context: Context, target: TimedSwitchTarget, field: BandwidthField, reviewed: NativeBandwidth, set: BandwidthTarget,
                       durationMillis: Long?, outcome: BandwidthEditOutcome, now: Long = System.currentTimeMillis()): String? =
        withContext(Dispatchers.IO) {
            if (field != BandwidthField.DOWNLOAD && field != BandwidthField.UPLOAD) return@withContext null
            val store = Store(context)
            if (outcome is BandwidthEditOutcome.Verified || outcome is BandwidthEditOutcome.Pending || outcome is BandwidthEditOutcome.Uncertain)
                PhoneSpeedRules.Store(context).overridden(target.profileId, field)
            if (outcome !is BandwidthEditOutcome.Verified) return@withContext if (durationMillis != null) "No end was set." else null
            val pending = store.limitsOrNull()?.singleOrNull { it.profileId == target.profileId && it.field == field }
            if (durationMillis == null) {
                if (pending != null && !(store.forget(target.profileId, field) && TemporarySpeedMode.sync(context)))
                    return@withContext "The earlier end could not be cancelled."
                return@withContext null
            }
            // A second timed change still goes back to the limit from before the first one.
            val before = limitOf(reviewed, field)
            val earlier = pending?.takeIf { it.binding == target.binding && !it.sent && targetOf(before) == it.set }?.earlier ?: targetOf(before)
            if (ClientBandwidthEditor.representable(reviewed, field, earlier) != null) {
                store.forget(target.profileId, field)
                return@withContext "The earlier limit cannot be set again exactly, so no end was set."
            }
            val timed = Timed(target.profileId, target.binding, field, set, earlier, now + durationMillis)
            when {
                !store.put(timed) -> "Its end could not be saved, so it stays."
                !TemporarySpeedMode.sync(context) -> "It goes back only while Chunks is open."
                else -> null
            }
        }

    /** [record] for a client whose editor has its own settings type: [bytes] is zero for no limit, [observed] null unless verified. */
    suspend fun recordOverall(context: Context, target: TimedSwitchTarget, field: BandwidthField, reviewed: NativeBandwidth, bytes: Long,
                              durationMillis: Long?, observed: NativeBandwidth?): String? = record(context, target, field, reviewed,
        if (bytes > 0) BandwidthTarget.Limit(bytes) else BandwidthTarget.Unlimited, durationMillis,
        observed?.let { BandwidthEditOutcome.Verified(it) } ?: BandwidthEditOutcome.Uncertain("Not verified"))

    /** Settles one due limit: reads first, sends at most once. True when a change was sent. */
    suspend fun end(context: Context, saved: Timed, now: Long, owner: () -> Boolean, client: TorrentClient): Boolean {
        val store = Store(context)
        val later = saved.copy(nextTryMillis = now + TemporarySpeedMode.RETRY_MS)
        if (!owner()) { store.replace(saved, later); return false }
        val current = try {
            client.nativeBandwidth()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
        if (current == null) { store.replace(saved, later); return false }
        val shown = targetOf(limitOf(current, saved.field))
        if (saved.sent || shown != saved.set) {
            store.finish(saved, now, when {
                shown == saved.earlier -> "The earlier limit is back."
                saved.sent -> "Chunks could not confirm that the earlier limit is back. Check the client."
                else -> "The limit changed since, so it was left as it is."
            })
            return false
        }
        val sent = later.copy(sent = true)
        var dispatched = false
        // The last moment before the request, so a stop before it leaves nothing marked sent.
        val boundary = ClientOperationWriteBoundary {
            if (!store.replace(saved, sent)) throw CancellationException("The end of the limit could not be recorded")
            dispatched = true
        }
        val outcome = try {
            withContext(RemoteWriteOwnerFence(owner) + boundary) { ClientBandwidthEditor(client).apply(current, saved.field, saved.earlier) }
        } catch (cancel: CancellationException) {
            if (!dispatched) store.replace(saved, later)
            throw cancel
        } catch (_: Exception) {
            BandwidthEditOutcome.Uncertain("No confirmed reply")
        }
        val row = if (dispatched) sent else saved
        when (outcome) {
            is BandwidthEditOutcome.Verified -> {
                store.finish(row, now, "The earlier limit is back.")
                TemporarySpeedMode.Store(context).adopt(saved.profileId, saved.binding, current, outcome.observed)
            }
            is BandwidthEditOutcome.Unchanged -> store.finish(row, now, "The earlier limit is back.")
            is BandwidthEditOutcome.ChangedSinceReview -> if (dispatched || outcome.observed != null)
                store.finish(row, now, "Limits changed since, so they were left as they are.") else store.replace(saved, later)
            // Refused before sending, although the limit can be set: the client was busy. Try again later.
            is BandwidthEditOutcome.Refused -> if (!dispatched && ClientBandwidthEditor.representable(current, saved.field, saved.earlier) == null)
                store.replace(saved, later) else store.finish(row, now, "The client refused the earlier limit: ${outcome.reason}")
            // The next read settles it.
            is BandwidthEditOutcome.Pending, is BandwidthEditOutcome.Uncertain -> if (!dispatched) store.replace(saved, later)
        }
        return dispatched
    }

    class Change(private val context: Context, private val saved: Timed) : TimedClientChange {
        override val profileId get() = saved.profileId
        override val binding get() = saved.binding
        override val nextTryMillis get() = saved.nextTryMillis
        override fun later(now: Long) { Store(context).replace(saved, saved.copy(nextTryMillis = now + TemporarySpeedMode.RETRY_MS)) }
        override fun gone(now: Long) {
            Store(context).finish(saved, now, "This client changed or is no longer saved, so its earlier limit was not set.")
        }
        override suspend fun settle(now: Long, owner: () -> Boolean, client: TorrentClient) { end(context, saved, now, owner, client) }
    }

    private fun due(context: Context, id: String, now: Long) =
        Store(context).limitsOrNull().orEmpty().filter { it.rTorrent && it.profileId == id && now >= it.nextTryMillis }

    fun rTorrentDue(context: Context, id: String, now: Long = System.currentTimeMillis()): Boolean = due(context, id, now).isNotEmpty()

    /** One pass for an exact saved rTorrent client. True when a change was, or may have been, sent. */
    suspend fun tickRTorrent(context: Context, id: String, owner: () -> Boolean, client: TorrentClient,
                             now: Long = System.currentTimeMillis()): Boolean =
        withContext(TransferActionRule(TransferActionOrigin.TIMER)) {
            due(context, id, now).fold(false) { sent, timed -> end(context, timed, now, owner, client) || sent }
        }
}

/** Pending ends of this client's timed limits, each with a way to keep the limit, and the last results. */
@Composable
internal fun TimedLimitStatus(target: TimedSwitchTarget, refresh: Int, rate: (Long) -> String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var local by remember { mutableIntStateOf(0) }
    var state by remember(target) { mutableStateOf<Pair<List<TimedLimits.Timed>?, List<TimedLimits.Result>>?>(null) }
    LaunchedEffect(target, refresh, local) {
        state = withContext(Dispatchers.IO) {
            val store = TimedLimits.Store(context)
            store.limitsOrNull()?.filter { it.profileId == target.profileId && it.binding == target.binding } to
                store.results().filter { it.profileId == target.profileId }
        }
    }
    val (limits, results) = state ?: return
    val format = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    fun name(field: BandwidthField) = if (field == BandwidthField.DOWNLOAD) "download limit" else "upload limit"
    fun change(block: (TimedLimits.Store) -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) { block(TimedLimits.Store(context)); TemporarySpeedMode.sync(context) }
            local++
        }
    }
    if (limits == null) {
        Text("Saved timed limits could not be read, so none will end. Clearing them changes no client.")
        OutlinedButton({ change { it.reset() } }, Modifier.heightIn(min = 48.dp)) { Text("Clear timed limits") }
        return
    }
    // A phone rule shows and ends its own limit.
    limits.filter { !it.lease || it.sent }.forEach { timed ->
        val earlier = (timed.earlier as? BandwidthTarget.Limit)?.let { rate(it.bytesPerSecond) } ?: "no limit"
        Text(if (timed.sent) "Setting the earlier ${name(timed.field)}; waiting to confirm it."
            else "The ${name(timed.field)} goes back to $earlier after ${format.format(Date(timed.endsAtMillis))} if it is unchanged then.")
        if (!timed.sent) OutlinedButton({ change { it.forget(timed.profileId, timed.field) } }, Modifier.heightIn(min = 48.dp)) {
            Text("Keep this ${name(timed.field)}")
        }
    }
    results.filter { r -> limits.none { it.field == r.field } }.forEach {
        Text("Timed ${name(it.field)}, ${format.format(Date(it.atMillis))}: ${it.text}", style = MaterialTheme.typography.bodySmall)
    }
}
