package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.defaultNetworkCapabilities
import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.storage.ExactPreferenceRecord
import android.content.Context
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Keep legacy v1 keys unchanged. Neither alias of a hybrid can authorize a retry. */
private fun watchdogIdentity(key: String): TorrentIdentity? {
    if (key.length != 40 && key.length != 64 && key.length != 107) return null
    return try {
        val restored = UnifiedTransferKey.restore(EnvironmentSnapshots.LOCAL, key)
        restored.identity.takeIf { restored.storedIdentity() == key }
    } catch (_: IllegalArgumentException) { null }
}

private fun LocalTransferStatus.watchdogKey(): String? =
    if (identityUnresolved || !metadataKnown) null else try { localRecordIdentity() }
    catch (_: IllegalArgumentException) { null }

/**
 * F12.11: an opt-in, per-transfer watchdog for This device. When a watched transfer that Chunks saw running stops
 * with an engine or disk error, the engine service sends an ordinary Start (the same command as the Start button,
 * with all its path and collision checks) at most [MAX_ATTEMPTS] times, each wait double the last ([backoffMs]), and
 * only while the device is online. It never retries a safety refusal, a transfer the person or a rule paused, or a Start whose
 * outcome it could not confirm: an unconfirmed or refused Start ends the watch.
 */
internal object LocalWatchdogPolicy {
    const val MAX_ATTEMPTS = 3
    const val COOLDOWN_MS = 10 * 60_000L
    const val MAX_BACKOFF_MS = 60 * 60_000L
    const val MAX_HISTORY = 6

    /** 10, 20, then 40 minutes. */
    fun backoffMs(attempts: Int): Long = minOf(MAX_BACKOFF_MS, COOLDOWN_MS shl attempts.coerceIn(0, 10))

    /** One dispatched retry and what was confirmed about it. */
    data class Attempt(val at: Long, val outcome: LocalCommandOutcome)

    /** Running this long after a retry counts as recovered, and the attempts start again. */
    const val STABLE_MS = 60 * 60_000L

    enum class Ended { GAVE_UP, UNCERTAIN, REFUSED, REVIEW_REQUIRED }

    data class Watch(
        /** Seen running without an error since watching began (or since the last stop that was not a failure). */
        val armed: Boolean = false,
        val attempts: Int = 0,
        val failingSince: Long? = null,
        /** Whether the failure itself left the transfer stopped; a later stop was someone's Pause. */
        val failedStopped: Boolean = false,
        val lastAttemptAt: Long? = null,
        /** Written before a Start is sent; a pending mark is never sent again. */
        val pending: Boolean = false,
        val ended: Ended? = null,
        val unmeteredOnly: Boolean = false,
        val notifyWhenEnded: Boolean = false,
        /** The live native registration the person chose. A hash can be added again. */
        val nativeRegistration: String? = null,
        /** The engine's own words for the failure being retried, or the last one. */
        val cause: String? = null,
        val history: List<Attempt> = emptyList()
    ) {
        val waiting get() = ended == null && !pending && failingSince != null

        /** Earliest retry; the engine still has to be online and permitted then. */
        val nextAttemptAt: Long? get() = failingSince?.takeIf { waiting }
            ?.let { maxOf(it, lastAttemptAt ?: 0L) + backoffMs(attempts) }

        fun attempted(outcome: LocalCommandOutcome) = copy(pending = false,
            history = (history + Attempt(lastAttemptAt ?: 0L, outcome)).takeLast(MAX_HISTORY))

        fun forRegistration(observed: String?): Watch =
            if (!observed.isNullOrBlank() && observed == nativeRegistration) this
            else copy(armed = false, failingSince = null, ended = Ended.REVIEW_REQUIRED)
    }

    data class Retry(val hash: String, val target: LocalTransferStatus)
    data class Plan(val next: Map<String, Watch>, val start: List<Retry>)

    /** An engine or disk error, never a Chunks safety refusal; the engine either paused or went upload-only. */
    fun failed(t: LocalTransferStatus) = t.retryableError && (t.stopped || t.uploadOnly)
    fun running(t: LocalTransferStatus) = !t.stopped && t.error == null

    fun plan(watches: Map<String, Watch>, observed: List<LocalTransferStatus>, now: Long, online: () -> Boolean): Plan {
        val locators = buildMap {
            for (hash in watches.keys) watchdogIdentity(hash)?.let { put(hash, it.legacyLocator()) }
        }
        if (locators.isEmpty()) return Plan(emptyMap(), emptyList())
        val wanted = locators.values.toHashSet()
        val byLocator = HashMap<String, LocalTransferStatus?>()
        for (row in observed) {
            val locator = row.infoHash
            if (locator in wanted) byLocator[locator] = if (byLocator.containsKey(locator)) null else row
        }
        val reachable by lazy(LazyThreadSafetyMode.NONE, online)
        val next = LinkedHashMap<String, Watch>()
        val start = ArrayList<Retry>()
        watches.forEach { (hash, saved) ->
            // The transfer was removed: its watch goes with it.
            val locator = locators[hash] ?: return@forEach
            if (locator !in byLocator) return@forEach
            val t = byLocator[locator]
            if (t == null || t.watchdogKey() != hash) {
                // Preserve uncertain receipts. A matching prefix or generation cannot settle them.
                next[hash] = if (saved.ended != null) saved else saved.forRegistration(null)
                return@forEach
            }
            val w = if (saved.ended == null) saved.forRegistration(t.nativeReviewToken) else saved
            next[hash] = when {
                w.ended != null -> w
                // A Start whose result was never recorded (the process ended): confirmed only by what is seen now.
                w.pending -> if (running(t)) w.attempted(LocalCommandOutcome.VERIFIED)
                    .copy(failingSince = null, armed = true)
                    else w.attempted(LocalCommandOutcome.UNCERTAIN).copy(ended = Ended.UNCERTAIN)
                running(t) -> {
                    val recovered = w.lastAttemptAt != null && now - w.lastAttemptAt >= STABLE_MS
                    when {
                        recovered -> w.copy(armed = true, failingSince = null, attempts = 0, lastAttemptAt = null)
                        w.armed && w.failingSince == null -> w
                        else -> w.copy(armed = true, failingSince = null)
                    }
                }
                failed(t) && w.armed -> when {
                    // Stopped after the failure: a Pause by the person or a rule, which the watchdog respects.
                    w.failingSince != null && t.stopped && !w.failedStopped -> w.copy(armed = false, failingSince = null)
                    w.attempts >= MAX_ATTEMPTS -> w.copy(ended = Ended.GAVE_UP)
                    w.failingSince == null -> w.copy(failingSince = now, failedStopped = t.stopped, cause = causeOf(t.error))
                    now >= (w.nextAttemptAt ?: Long.MAX_VALUE) && reachable -> { start += Retry(hash, t); w }
                    else -> w
                }
                // Stopped without an engine error, or a safety refusal: not the watchdog's to undo.
                w.armed || w.failingSince != null -> w.copy(armed = false, failingSince = null)
                else -> w
            }
        }
        return Plan(next, start)
    }

    private fun causeOf(error: String?): String? =
        error?.filterNot { it.isISOControl() }?.trim()?.take(160)?.takeIf { it.isNotEmpty() }
}

internal interface LocalWatchdogJournal {
    fun read(): Map<String, LocalWatchdogPolicy.Watch>
    /** Durable before returning true; false means nothing may be sent. */
    fun write(watches: Map<String, LocalWatchdogPolicy.Watch>): Boolean
}

internal class LocalWatchdogStore(context: Context) : LocalWatchdogJournal {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val journal = ExactPreferenceRecord(prefs, K_WATCHES, "{}") { source ->
        val json = JSONObject(source)
        json.keys().asSequence().mapNotNull { hash ->
            if (watchdogIdentity(hash) == null) return@mapNotNull null
            val o = json.getJSONObject(hash)
            hash to LocalWatchdogPolicy.Watch(
                armed = o.optBoolean("armed"), attempts = o.optInt("attempts").coerceIn(0, LocalWatchdogPolicy.MAX_ATTEMPTS),
                failingSince = o.optLong("failing", -1).takeIf { it >= 0 }, failedStopped = o.optBoolean("failed_stopped"),
                lastAttemptAt = o.optLong("last", -1).takeIf { it >= 0 }, pending = o.optBoolean("pending"),
                ended = o.optString("ended").takeIf { it.isNotEmpty() }?.let { runCatching { LocalWatchdogPolicy.Ended.valueOf(it) }
                    .getOrDefault(LocalWatchdogPolicy.Ended.UNCERTAIN) },
                unmeteredOnly = o.has("unmetered_only") && o.opt("unmetered_only") != false,
                notifyWhenEnded = o.opt("notify_when_ended") == true,
                nativeRegistration = (o.opt("native_registration") as? String)?.takeIf { it.length in 1..128 },
                cause = (o.opt("cause") as? String)?.take(160)?.takeIf { it.isNotBlank() },
                history = o.optJSONArray("history")?.let { rows ->
                    (0 until rows.length()).mapNotNull { index ->
                        val row = rows.optJSONObject(index) ?: return@mapNotNull null
                        val outcome = runCatching { LocalCommandOutcome.valueOf(row.optString("outcome")) }.getOrNull()
                        row.optLong("at", -1).takeIf { it >= 0 && outcome != null }?.let {
                            LocalWatchdogPolicy.Attempt(it, requireNotNull(outcome))
                        }
                    }.takeLast(LocalWatchdogPolicy.MAX_HISTORY)
                }.orEmpty())
        }.toMap()
    }

    // An unreadable journal must never cause a Start: nothing is watched.
    override fun read(): Map<String, LocalWatchdogPolicy.Watch> = journal.read().orEmpty()

    override fun write(watches: Map<String, LocalWatchdogPolicy.Watch>): Boolean {
        val json = JSONObject()
        watches.forEach { (hash, w) ->
            json.put(hash, JSONObject().put("armed", w.armed).put("attempts", w.attempts).put("failing", w.failingSince ?: -1)
                .put("failed_stopped", w.failedStopped).put("last", w.lastAttemptAt ?: -1).put("pending", w.pending)
                .put("ended", w.ended?.name ?: "").put("unmetered_only", w.unmeteredOnly)
                .put("notify_when_ended", w.notifyWhenEnded).put("native_registration", w.nativeRegistration).put("cause", w.cause)
                .put("history", org.json.JSONArray(w.history.map {
                    JSONObject().put("at", it.at).put("outcome", it.outcome.name)
                })))
        }
        return prefs.edit().putString(K_WATCHES, json.toString()).commit()
    }

    companion object {
        const val PREFS = "chunks_local_watchdog_v1"
        const val MAX = 50
        private const val K_WATCHES = "watches"
    }
}

internal object LocalWatchdog {
    fun interface Port {
        /** Null means current conditions deferred the attempt before native dispatch. */
        fun start(reviewed: LocalTransferStatus, networkPermits: () -> Boolean): LocalCommandOutcome?
    }

    /** [waiting]: watched transfers with a retry still due, which keep the engine service running. */
    data class TickResult(val started: Int, val waiting: Int, val endedWithNotice: Int = 0)

    private enum class DispatchResult { NOT_STARTED, STARTED, ENDED_WITH_NOTICE }

    fun validated(context: Context): Boolean = context.defaultNetworkCapabilities()?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } == true

    fun online(context: Context): Boolean =
        context.defaultNetworkCapabilities()?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    fun unmetered(context: Context): Boolean = context.defaultNetworkCapabilities()?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    } == true

    // UI and foreground polling share the same journal. Serialize a single planned
    // dispatch with edits, including the durable reservation and final readback.
    private val journalLock = Any()

    /** One step from the engine service's poll lane, after a complete inventory read. */
    fun tick(
        store: LocalWatchdogJournal, port: Port, observed: List<LocalTransferStatus>, now: Long,
        online: () -> Boolean, unmetered: () -> Boolean = { false }
    ): TickResult {
        val (plan, endedBeforeDispatch) = synchronized(journalLock) {
            val watches = store.read()
            if (watches.isEmpty()) return TickResult(0, 0)
            val plan = LocalWatchdogPolicy.plan(watches, observed, now, online)
            if (plan.next != watches && !store.write(plan.next)) return TickResult(0, 0)
            plan to plan.next.count { (hash, next) ->
                next.notifyWhenEnded && next.ended != null && next.ended != LocalWatchdogPolicy.Ended.REVIEW_REQUIRED &&
                    watches[hash]?.ended == null
            }
        }
        if (plan.start.isEmpty()) return TickResult(0, plan.next.values.count { it.waiting }, endedBeforeDispatch)
        var started = 0
        var endedWithNotice = endedBeforeDispatch
        for (retry in plan.start) {
            val reviewed = plan.next.getValue(retry.hash)
            when (dispatch(store, port, retry, reviewed, now, unmetered)) {
                DispatchResult.STARTED -> started++
                DispatchResult.ENDED_WITH_NOTICE -> endedWithNotice++
                DispatchResult.NOT_STARTED -> Unit
            }
        }
        val waiting = synchronized(journalLock) { store.read().values.count { it.waiting } }
        return TickResult(started, waiting, endedWithNotice)
    }

    private fun dispatch(
        store: LocalWatchdogJournal, port: Port, retry: LocalWatchdogPolicy.Retry,
        reviewed: LocalWatchdogPolicy.Watch, now: Long, unmetered: () -> Boolean
    ): DispatchResult = synchronized(journalLock) {
        val (hash, target) = retry
        val current = store.read()
        if (current[hash] != reviewed || target.nativeReviewToken != reviewed.nativeRegistration)
            return DispatchResult.NOT_STARTED
        if (reviewed.unmeteredOnly && !unmetered()) return DispatchResult.NOT_STARTED
        val pending = reviewed.copy(pending = true, attempts = reviewed.attempts + 1, lastAttemptAt = now)
        if (!store.write(current + (hash to pending))) return DispatchResult.NOT_STARTED
        val networkPermits = { !reviewed.unmeteredOnly || unmetered() }
        val outcome = try {
            if (networkPermits()) port.start(target, networkPermits) else null
        } catch (_: Exception) { LocalCommandOutcome.UNCERTAIN }
        val latest = store.read()
        if (outcome == null) {
            if (latest[hash] == pending) store.write(latest + (hash to reviewed))
            return DispatchResult.NOT_STARTED
        }
        if (latest[hash] == pending) {
            val completed = when (outcome) {
                LocalCommandOutcome.VERIFIED -> pending.attempted(outcome).copy(failingSince = null)
                LocalCommandOutcome.REFUSED -> pending.attempted(outcome).copy(ended = LocalWatchdogPolicy.Ended.REFUSED)
                LocalCommandOutcome.NOT_FOUND -> null
                LocalCommandOutcome.UNCERTAIN -> pending.attempted(outcome).copy(ended = LocalWatchdogPolicy.Ended.UNCERTAIN)
            }
            val saved = store.write(if (completed == null) latest - hash else latest + (hash to completed))
            if (saved && completed?.ended != null && completed.notifyWhenEnded) return DispatchResult.ENDED_WITH_NOTICE
        }
        if (outcome == LocalCommandOutcome.VERIFIED) DispatchResult.STARTED else DispatchResult.NOT_STARTED
    }

    fun watch(store: LocalWatchdogJournal, infoHash: String, registration: String): Boolean = synchronized(journalLock) {
        if (registration.isBlank() || registration.length > 128) return false
        val current = store.read()
        val existing = current[infoHash]
        if (existing != null && existing.ended == null && existing.nativeRegistration == registration) return true
        if (existing == null && current.size >= LocalWatchdogStore.MAX) return false
        // Starting again after an ended watch gives a fresh count.
        store.write(current + (infoHash to LocalWatchdogPolicy.Watch(
            unmeteredOnly = existing?.unmeteredOnly == true, notifyWhenEnded = existing?.notifyWhenEnded == true,
            nativeRegistration = registration)))
    }

    fun setUnmeteredOnly(store: LocalWatchdogJournal, infoHash: String, registration: String, checked: Boolean): Boolean =
        synchronized(journalLock) {
            val current = store.read()
            val watch = current[infoHash]?.takeIf { it.ended == null && it.nativeRegistration == registration } ?: return false
            store.write(current + (infoHash to watch.copy(unmeteredOnly = checked)))
        }

    fun setNotifyWhenEnded(store: LocalWatchdogJournal, infoHash: String, registration: String, checked: Boolean): Boolean =
        synchronized(journalLock) {
            val current = store.read()
            val watch = current[infoHash]?.takeIf { it.ended == null && it.nativeRegistration == registration } ?: return false
            store.write(current + (infoHash to watch.copy(notifyWhenEnded = checked)))
        }

    fun unwatch(store: LocalWatchdogJournal, infoHash: String, registration: String): Boolean = synchronized(journalLock) {
        val current = store.read()
        if (current[infoHash]?.nativeRegistration != registration) return false
        store.write(current - infoHash)
    }

    fun describe(w: LocalWatchdogPolicy.Watch): String {
        fun time(at: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))
        val last = (w.lastAttemptAt?.let { tr("local_watchdog.last_retry", " Last retry {time}.", time(it)) } ?: "") +
            (w.cause?.let { tr("local_watchdog.error_reported", " Error reported: {value}.", it) } ?: "")
        return when (w.ended) {
            LocalWatchdogPolicy.Ended.GAVE_UP -> tr("local_watchdog.stopped_watching_after_retries_did_not_keep",
                "Stopped watching after {maxATTEMPTS} retries did not keep it running.{last}",
                LocalWatchdogPolicy.MAX_ATTEMPTS, last)
            LocalWatchdogPolicy.Ended.UNCERTAIN -> tr("local_watchdog.stopped_watching_chunks_could_not_confirm_its",
                "Stopped watching: Chunks could not confirm its last retry, so it will not send another.{last}",
                last)
            LocalWatchdogPolicy.Ended.REFUSED -> tr("local_watchdog.stopped_watching_the_last_retry_was_refused",
                "Stopped watching: the last retry was refused by a safety check. Open the transfer to see why.{last}",
                last)
            LocalWatchdogPolicy.Ended.REVIEW_REQUIRED ->
                (if (w.pending) tr("local_watchdog.the_previous_retry_could_not_be_confirmed",
                    "The previous retry could not be confirmed. ") else "") +
                    tr("local_watchdog.review_the_current_native_transfer_before_watching",
                        "Review the current native transfer before watching it again.{last}",
                        last)
            null -> when {
                w.pending -> tr("local_watchdog.a_retry_was_sent_and_is_being", "A retry was sent and is being confirmed.")
                w.failingSince != null -> tr("local_watchdog.it_stopped_with_an_error_retry_of",
                    "It stopped with an error. Retry {attempts} of {maxATTEMPTS} is due {nextAttemptAt}, while online.{last}",
                    w.attempts + 1, LocalWatchdogPolicy.MAX_ATTEMPTS, (w.nextAttemptAt?.let { tr("local_watchdog.after", "after {time}", time(it)) } ?: tr("local_watchdog.later", "later")), last)
                w.armed -> tr("local_watchdog.watching_retries_used_of",
                    "Watching. Retries used: {attempts} of {maxATTEMPTS}.{last}",
                    w.attempts, LocalWatchdogPolicy.MAX_ATTEMPTS, last)
                else -> tr("local_watchdog.watching_starts_the_next_time_this_transfer",
                    "Watching starts the next time this transfer is running.")
            }
        }
    }
}

internal interface LocalWatchdogPort {
    fun watch(infoHash: String): LocalWatchdogPolicy.Watch?
    fun currentRegistration(infoHash: String): String?
    fun setWatched(infoHash: String, registration: String, watched: Boolean): Boolean
    fun setUnmeteredOnly(infoHash: String, registration: String, checked: Boolean): Boolean
    fun setNotifyWhenEnded(infoHash: String, registration: String, checked: Boolean): Boolean
}

/** Polling must not silently adopt a replacement registration or a relocated folder. */
internal fun LocalTorrentEngine.watchdogRegistration(hash: String, expected: LocalFolderOwner?): String? {
    val identity = watchdogIdentity(hash) ?: return null
    if (expected != null && expected.identity != identity) return null
    val row = status(identity.legacyLocator()) ?: return null
    if (expected != null && (expected.token != row.nativeReviewToken || expected.place != row.savePath)) return null
    return row.nativeReviewToken.takeIf { it.isNotBlank() && row.watchdogKey() == hash && registrationCurrent(row) }
}

internal class StoreLocalWatchdogPort(private val context: Context,
    private val expected: LocalFolderOwner? = null, private val permitted: () -> Boolean = { true }
) : LocalWatchdogPort {
    private val store by lazy { LocalWatchdogStore(context) }
    override fun watch(infoHash: String) = if (permitted()) store.read()[infoHash] else null
    override fun currentRegistration(infoHash: String): String? {
        if (!permitted()) return null
        val engine = LocalEngineHolder.current() ?: return null
        return engine.watchdogRegistration(infoHash, expected)?.takeIf { engine === LocalEngineHolder.current() && permitted() }
    }
    override fun setWatched(infoHash: String, registration: String, watched: Boolean): Boolean {
        if (currentRegistration(infoHash) != registration) return false
        return if (watched) LocalWatchdog.watch(store, infoHash, registration)
            else LocalWatchdog.unwatch(store, infoHash, registration)
    }
    override fun setUnmeteredOnly(infoHash: String, registration: String, checked: Boolean) =
        currentRegistration(infoHash) == registration && LocalWatchdog.setUnmeteredOnly(store, infoHash, registration, checked)
    override fun setNotifyWhenEnded(infoHash: String, registration: String, checked: Boolean) =
        currentRegistration(infoHash) == registration && LocalWatchdog.setNotifyWhenEnded(store, infoHash, registration, checked)
}

@Composable
internal fun ReviewedLocalWatchdog(row: UnifiedTransferObservation, access: DetailCopyOwner?) {
    if (row.key.environment != EnvironmentSnapshots.LOCAL || row.localIdentityUnresolved ||
        row.metadataPending != false || access == null) return
    val token = row.localRegistration?.takeIf { it.isNotBlank() } ?: return
    val place = row.reportedSaveFolder?.takeIf { it.isNotBlank() } ?: return
    val owner = LocalFolderOwner(row.key.identity, token, place)
    androidx.compose.runtime.key(owner) {
        val latest by androidx.compose.runtime.rememberUpdatedState(access)
        StallRecoveryControl(owner, row.started == true, access)
        LocalDetailsWatchdog(row.key.storedIdentity(), portFactory = { context ->
            StoreLocalWatchdogPort(context, owner) { latest.current() && !LocalMutationFence.revision.blocksMutations() }
        }, copyOwner = access)
    }
}

/** Local Details: turn the watchdog on or off for this exact transfer, and see what it is doing. */
@Composable
internal fun LocalDetailsWatchdog(
    infoHash: String,
    portFactory: (Context) -> LocalWatchdogPort = { StoreLocalWatchdogPort(it) },
    copyOwner: DetailCopyOwner? = null
) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var loaded by remember(infoHash) { mutableStateOf(false) }
    var watch by remember(infoHash) { mutableStateOf<LocalWatchdogPolicy.Watch?>(null) }
    var registration by remember(infoHash) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var copying by remember(infoHash) { mutableStateOf(false) }
    var message by remember(infoHash) { mutableStateOf<String?>(null) }
    suspend fun read() {
        val (observed, saved) = withContext(Dispatchers.IO) {
            try { port.currentRegistration(infoHash) to port.watch(infoHash) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null to null }
        }
        registration = observed
        watch = saved?.forRegistration(observed)
    }
    LaunchedEffect(infoHash) {
        // The service changes the watch as it observes; reread while Details is open.
        while (true) { read(); loaded = true; delay(5_000) }
    }
    fun change(success: String, save: () -> Boolean) {
        busy = true
        message = null
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { save() }
                read()
                message = if (saved) success else tr("common.the_change_could_not_be_saved", "The change could not be saved.")
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = tr("common.the_change_could_not_be_saved", "The change could not be saved.")
            } finally {
                busy = false
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("local_watchdog.retry_after_errors", "Retry after errors"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Text(tr("local_watchdog.optional_after_an_engine_or_disk_error",
            "Optional. After an engine or disk error, Chunks starts it again up to {maxATTEMPTS} times, waiting {value} minutes, " +
            "while online and while its engine service runs. Never used after you or a rule paused it, a safety check refused it, or " +
            "a retry was not confirmed.",
            LocalWatchdogPolicy.MAX_ATTEMPTS, (0 until LocalWatchdogPolicy.MAX_ATTEMPTS).joinToString(", ") {
                (LocalWatchdogPolicy.backoffMs(it) / 60_000).toString() }), style = MaterialTheme.typography.bodySmall)
        val w = watch
        val target = registration
        if (loaded) {
            if (w != null) {
                val state = LocalWatchdog.describe(w)
                val display: @Composable () -> Unit = {
                    Text(state, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$WATCHDOG_TAG.state"))
                }
                if (copyOwner == null || target.isNullOrBlank() || w.nativeRegistration != target) display() else {
                    val current = { !busy && watch == w && registration == target && copyOwner.current() }
                    val clipboard = rememberInformationClipboard(copyOwner.generation to w, sensitive = true, authorized = current)
                    SelectableInformation(clipboard, display)
                    OutlinedButton(onClick = {
                        if (!copying && current()) {
                            copying = true
                            scope.launch {
                                try {
                                    read()
                                    if (current()) clipboard.copy(watchdogReceipt(w, state))
                                } finally {
                                    copying = false
                                }
                            }
                        }
                    }, enabled = !busy && !copying, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("local_watchdog.copy_reviewed_retry_status", "Copy reviewed retry status"))
                    }
                }
            }
            val again = w?.ended != null
            if (w != null && !again && target != null) {
                FilterChip(
                    selected = w.unmeteredOnly,
                    enabled = !busy,
                    onClick = {
                        val checked = !w.unmeteredOnly
                        change(if (checked) tr("local_watchdog.retries_wait_for_an_unmetered_connection",
                            "Retries wait for an unmetered connection.")
                            else tr("local_watchdog.retries_can_use_any_online_connection", "Retries can use any online connection.")) { port.setUnmeteredOnly(infoHash, target, checked) }
                    },
                    label = { Text(tr("local_watchdog.retry_only_on_unmetered_networks", "Retry only on unmetered networks")) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
                FilterChip(
                    selected = w.notifyWhenEnded,
                    enabled = !busy,
                    onClick = {
                        val checked = !w.notifyWhenEnded
                        change(if (checked) tr("local_watchdog.watch_end_notice_enabled", "Watch end notice enabled.") else tr("local_watchdog.watch_end_notice_disabled",
                            "Watch end notice disabled.")) {
                            port.setNotifyWhenEnded(infoHash, target, checked)
                        }
                    },
                    label = { Text(tr("local_watchdog.notify_when_retries_end_after_a_failure", "Notify when retries end after a failure")) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
                if (w.notifyWhenEnded) Text(tr("local_watchdog.requires_android_notifications_and_the_this_device",
                    "Requires Android notifications and the This device transfer privacy lock off. The notice leaves out transfer " +
                    "details."), style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onClick = {
                if (target == null) return@OutlinedButton
                val on = w == null || again
                change(if (on) tr("local_watchdog.chunks_watches_this_transfer_for_errors", "Chunks watches this transfer for errors.")
                    else tr("local_watchdog.chunks_no_longer_watches_this_transfer", "Chunks no longer watches this transfer.")) { port.setWatched(infoHash, target, on) }
            }, enabled = !busy && target != null,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(WATCHDOG_TAG)) {
                Text(when {
                    w == null -> tr("local_watchdog.watch_this_transfer_for_errors", "Watch this transfer for errors")
                    again -> tr("local_watchdog.watch_again", "Watch again")
                    else -> tr("common.stop_watching", "Stop watching")
                })
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$WATCHDOG_TAG.message")) }
    }
}

internal fun watchdogReceipt(watch: LocalWatchdogPolicy.Watch, displayedState: String): String = buildList {
    add(displayedState)
    add(tr("local_watchdog.retries_used_of", "Retries used · {attempts} of {maxATTEMPTS}", watch.attempts, LocalWatchdogPolicy.MAX_ATTEMPTS))
    add(tr("local_watchdog.network_requirement_unmetered_connection",
        "Network requirement · {unmeteredOnly, select, yes {Unmetered connection} other {Online connection}}",
        watch.unmeteredOnly))
    add(tr("local_watchdog.end_notice_preference_on",
        "End notice preference · {notifyWhenEnded, select, yes {On} other {Off}}",
        watch.notifyWhenEnded))
    watch.lastAttemptAt?.let { add(tr("local_watchdog.last_retry_2", "Last retry · {value}", Instant.ofEpochMilli(it))) }
    watch.cause?.let { add(tr("local_watchdog.reported_error", "Reported error · {value}", it)) }
    watch.nextAttemptAt?.let { add(tr("local_watchdog.earliest_retry_assessment",
        "Earliest retry assessment · {value}",
        Instant.ofEpochMilli(it))) }
    watch.history.forEach { add(tr("local_watchdog.retry",
        "Retry {at} · {attemptLabel}",
        Instant.ofEpochMilli(it.at), attemptLabel(it.outcome))) }
}.joinToString("\n")

private fun attemptLabel(outcome: LocalCommandOutcome) = when (outcome) {
    LocalCommandOutcome.VERIFIED -> tr("local_watchdog.start_confirmed", "start confirmed")
    LocalCommandOutcome.REFUSED -> tr("common.refused", "refused")
    LocalCommandOutcome.UNCERTAIN -> tr("local_watchdog.not_confirmed", "not confirmed")
    LocalCommandOutcome.NOT_FOUND -> tr("local_watchdog.transfer_not_found", "transfer not found")
}

internal const val WATCHDOG_TAG = "chunks.details.local.watchdog"
