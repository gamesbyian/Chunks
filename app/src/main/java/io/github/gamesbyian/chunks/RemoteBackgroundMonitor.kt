package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * O097 / F14.10: opt-in background monitoring of saved Transmission, qBittorrent and Deluge clients.
 *
 * Each client is enabled separately. Android runs the check about every half hour when a network is available and
 * may delay or skip it (Doze, battery limits); it persists across a restart of the phone. A check reads the client's
 * transfer list only: it never adds, starts, stops or changes anything, and never runs feed intake or handoffs. A
 * private notification counts newly completed transfers and new errors, without names. The first check records
 * the client as it is. A client whose server or account changed, or that has a transfer lock, is skipped.
 */
/** One automatic intake and handoff pass at a time per saved client, whether started in the foreground or background. */
internal object AutomationGate {
    private val gates = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    fun forProfile(profileId: String): kotlinx.coroutines.sync.Mutex = gates.getOrPut(profileId) { kotlinx.coroutines.sync.Mutex() }
}

internal object RemoteBackgroundMonitor {
    const val JOB_ID = 4113
    const val CHANNEL_ID = "chunks_remote_monitor"
    private const val NOTIFICATION_ID = 4200
    const val INTERVAL_MS = 30L * 60_000

    data class Entry(
        val profileId: String,
        /** [CompletionHandoff.clientBinding] at opt-in: a different server or account is never read in the background. */
        val binding: String,
        val complete: List<String>? = null,
        val errors: List<String>? = null,
        val lastAttemptMillis: Long = 0,
        val lastSuccessMillis: Long = 0,
        val summary: String? = null,
        val problem: String? = null,
        /** Counts in the notification currently shown, so a later check adds to them. */
        val shownCompleted: Int = 0,
        val shownErrors: Int = 0,
        /** Separately consented: feed intake and completion handoffs for this client also run in the background. */
        val automation: Boolean = false,
        /** O080: separately chosen, each check also saves the client's own traffic counters. */
        val traffic: Boolean = false
    ) {
        override fun toString() = "Background monitor entry (redacted)"
    }

    /** One lock for every read-modify-write. An unreadable store reads as null and is never rewritten except by [reset]. */
    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_remote_background_monitor_v1", Context.MODE_PRIVATE)
        private val traffic = RemoteTrafficHistory.Store(context)

        fun entriesOrNull(): List<Entry>? = synchronized(LOCK) {
            try {
                val json = JSONArray(prefs.getString(K_ENTRIES, "[]") ?: "[]")
                (0 until json.length()).map { decode(json.getJSONObject(it)) }
            } catch (_: Exception) { null }
        }

        fun entries(): List<Entry> = entriesOrNull().orEmpty()

        /** Turning on starts again from the client as it is; turning off forgets what was seen. */
        fun set(profileId: String, binding: String?): Boolean = synchronized(LOCK) {
            val rest = entriesOrNull()?.filter { it.profileId != profileId } ?: return@synchronized false
            traffic.clear(profileId)
            write(if (binding == null) rest else rest + Entry(profileId, binding))
        }

        /** Saves a check's result only if its observations were not changed meanwhile; the automation choice is kept as stored. */
        fun update(expected: Entry, next: Entry): Boolean = synchronized(LOCK) {
            val all = entriesOrNull() ?: return@synchronized false
            val same: (Entry) -> Boolean = { it.copy(automation = expected.automation, traffic = expected.traffic) == expected }
            if (all.none(same)) return@synchronized false
            write(all.map { if (same(it)) next.copy(automation = it.automation, traffic = it.traffic) else it })
        }

        /** Saves a traffic sample only while this client's history is still on under the same binding. */
        fun addTraffic(profileId: String, binding: String, sample: RemoteTrafficHistory.Sample): Boolean = synchronized(LOCK) {
            val entry = entriesOrNull()?.firstOrNull { it.profileId == profileId } ?: return@synchronized false
            entry.traffic && entry.binding == binding && traffic.add(profileId, binding, sample)
        }

        /** Keep or stop a traffic history for a monitored client; its observations are kept. */
        fun setTraffic(profileId: String, on: Boolean): Boolean = synchronized(LOCK) {
            val all = entriesOrNull() ?: return@synchronized false
            if (all.none { it.profileId == profileId }) return@synchronized false
            // Turning the history off forgets it.
            if (!on && !traffic.clear(profileId)) return@synchronized false
            write(all.map { if (it.profileId == profileId) it.copy(traffic = on) else it })
        }

        /** Allow or stop background automation for a monitored client; its observations are kept. */
        fun setAutomation(profileId: String, on: Boolean): Boolean = synchronized(LOCK) {
            val all = entriesOrNull() ?: return@synchronized false
            if (all.none { it.profileId == profileId }) return@synchronized false
            write(all.map { if (it.profileId == profileId) it.copy(automation = on) else it })
        }

        /** Turns monitoring off for every client. */
        fun reset(): Boolean = synchronized(LOCK) { traffic.retain(emptySet()); write(emptyList()) }

        private fun write(all: List<Entry>) = try {
            prefs.edit().putString(K_ENTRIES, JSONArray().apply { all.forEach { put(encode(it)) } }.toString()).commit()
        } catch (_: RuntimeException) { false }

        private fun encode(e: Entry) = JSONObject().put("profile", e.profileId).put("binding", e.binding)
            .put("attempt", e.lastAttemptMillis).put("success", e.lastSuccessMillis)
            .put("shownCompleted", e.shownCompleted).put("shownErrors", e.shownErrors).put("automation", e.automation).put("traffic", e.traffic).apply {
                e.complete?.let { put("complete", JSONArray(it)) }
                e.errors?.let { put("errors", JSONArray(it)) }
                e.summary?.let { put("summary", it) }
                e.problem?.let { put("problem", it) }
            }

        private fun decode(o: JSONObject) = Entry(o.getString("profile"), o.getString("binding"),
            o.optJSONArray("complete")?.let { a -> (0 until a.length()).map { a.getString(it) } },
            o.optJSONArray("errors")?.let { a -> (0 until a.length()).map { a.getString(it) } },
            o.getLong("attempt"), o.getLong("success"),
            if (o.has("summary")) o.getString("summary") else null, if (o.has("problem")) o.getString("problem") else null,
            o.optInt("shownCompleted"), o.optInt("shownErrors"), o.optBoolean("automation"), o.optBoolean("traffic"))

        private companion object {
            val LOCK = Any()
            const val K_ENTRIES = "entries"
        }
    }

    /** The clients that can be monitored: saved, verified, typed or aria2, with their exact identity intact. */
    fun eligible(p: RememberedRemoteProtocolProfiles.Profile) = p.lastVerifiedAtMillis > 0 &&
        (automatable(p) || p.backend == RemoteBackendKind.ARIA2 && p.delugeDaemonHostId == null) &&
        p.id == io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
            p.backend, p.credentials.endpoint, p.credentials.username, p.delugeDaemonHostId).value

    /** Feed intake needs a typed command client. Completion handoffs also work for aria2, which is only read. */
    fun automatable(p: RememberedRemoteProtocolProfiles.Profile) = p.backend in setOf(
        RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT, RemoteBackendKind.DELUGE)

    /** aria2 through the same authenticated read-only inventory as Transfers, bound to the saved exact identity. */
    suspend fun readAria2(p: RememberedRemoteProtocolProfiles.Profile): List<io.github.gamesbyian.chunks.model.UnifiedTransferObservation> {
        val read = io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient().inspect(
            io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient.Configuration(p.backend, p.credentials, null))
        if (read.backend != p.backend || read.environment.value != p.id || !read.snapshot.canClaimCompleteLiveInventory)
            throw java.io.IOException("The client's answer could not be verified")
        return read.snapshot.transfers
    }

    /** Schedule or cancel the job to match the saved choices. False when the schedule could not be made to match. */
    fun sync(context: Context): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        return try {
            if (Store(context).entriesOrNull()?.isEmpty() == true) { scheduler.cancel(JOB_ID); return true }
            if (scheduler.getPendingJob(JOB_ID)?.intervalMillis == INTERVAL_MS) return true
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, RemoteBackgroundMonitorJobService::class.java))
                .setPeriodic(INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()) == JobScheduler.RESULT_SUCCESS
        } catch (_: RuntimeException) { false }
    }

    /** What one check found, for the notification: totals still unread in the shade. */
    data class Found(val profileId: String, val label: String, val completed: Int, val errors: Int)

    /** One pass over every enabled client. Read-only. */
    suspend fun runOnce(
        context: Context,
        cancelled: () -> Boolean = { false },
        now: () -> Long = System::currentTimeMillis,
        profiles: () -> List<RememberedRemoteProtocolProfiles.Profile> = { RememberedRemoteProtocolProfiles(context).list() },
        clientFor: (RememberedRemoteProtocolProfiles.Profile) -> TorrentClient = {
            RemoteTorrentClients.create(it.backend, it.credentials, it.delugeDaemonHostId)
        },
        readOther: suspend (RememberedRemoteProtocolProfiles.Profile) -> List<io.github.gamesbyian.chunks.model.UnifiedTransferObservation> = { readAria2(it) },
        locked: (RememberedRemoteProtocolProfiles.Profile) -> Boolean = { p ->
            val scope = CombinedReadOnlyProtocolAdmission.accountPrivacyScope(p.backend, p.id)
            scope == null || TransferPrivacyPolicyStore(context).mode(scope) != TransferLockMode.NEVER
        },
        shown: (String) -> Boolean = { id -> shown(context, id) },
        notify: (Found) -> Unit = { notify(context, it) },
        automate: suspend (RememberedRemoteProtocolProfiles.Profile, TorrentClient, () -> Boolean) -> Unit = { p, c, owner ->
            automate(context, p, c, owner)
        }
    ): List<Found> {
        val store = Store(context)
        val found = mutableListOf<Found>()
        // Automation acts only under the login generation in force before any saved client was read.
        val generation = RemoteCredentialLock.capture()
        val saved = profiles()
        for (entry in store.entriesOrNull() ?: return found) {
            if (cancelled()) break
            val profile = saved.firstOrNull { it.id == entry.profileId }
            if (profile == null) {
                // A forgotten client is never read again; its choice goes with it.
                store.set(entry.profileId, null)
                continue
            }
            val attempt = entry.copy(lastAttemptMillis = now())
            val problem = when {
                !eligible(profile) -> "This client is no longer verified."
                CompletionHandoff.clientBinding(profile) != entry.binding ->
                    "This client now points at a different server or account. Turn monitoring off and on again."
                locked(profile) -> "This client has a transfer lock, so it is not read in the background."
                else -> null
            }
            if (problem != null) { store.update(entry, attempt.copy(problem = problem)); continue }
            val client = if (!automatable(profile)) io.github.gamesbyian.chunks.media.InventoryReadClient(
                io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2) { readOther(profile) }
            else try { clientFor(profile) } catch (_: Exception) {
                store.update(entry, attempt.copy(problem = "This client cannot be read in the background."))
                continue
            }
            val listed = try {
                client.torrents()
            } catch (slow: kotlinx.coroutines.TimeoutCancellationException) {
                // A client's own read deadline is an unreachable client, not a stop of the whole check.
                store.update(entry, attempt.copy(problem = "The last background check could not reach this client."))
                continue
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                store.update(entry, attempt.copy(problem = "The last background check could not reach this client."))
                continue
            }
            if (cancelled()) break
            val complete = listed.filter { CompletionHandoff.finished(it, client.kind) }.map { it.hash }.distinct()
            val errors = listed.filter { it.runState == ClientRunState.ERROR }.map { it.hash }.distinct()
            val newComplete = entry.complete?.toHashSet()?.let { seen -> complete.count { it !in seen } } ?: 0
            val newErrors = entry.errors?.toHashSet()?.let { seen -> errors.count { it !in seen } } ?: 0
            val summary = "${listed.size} transfers, ${complete.size} complete, ${errors.size} with errors"
            // Add to a notification the person has not dismissed yet, rather than replacing its count.
            val unread = shown(profile.id)
            val totalCompleted = newComplete + if (unread) entry.shownCompleted else 0
            val totalErrors = newErrors + if (unread) entry.shownErrors else 0
            val notifying = newComplete > 0 || newErrors > 0
            val next = attempt.copy(complete = complete, errors = errors, lastSuccessMillis = attempt.lastAttemptMillis,
                summary = summary, problem = null,
                shownCompleted = if (notifying) totalCompleted else if (unread) entry.shownCompleted else 0,
                shownErrors = if (notifying) totalErrors else if (unread) entry.shownErrors else 0)
            val updated = store.update(entry, next)
            if (updated && notifying) {
                Found(profile.id, profile.label, totalCompleted, totalErrors).also { found += it; notify(it) }
            }
            if (updated && entry.traffic && !cancelled() && !locked(profile)) recordTraffic(store, profile, entry.binding, client, now)
            if (entry.automation && !cancelled()) {
                // The same exact saved client, login generation, unlocked state and consent must hold through every write.
                val owner: () -> Boolean = {
                    !cancelled() && RemoteCredentialLock.current(generation) && !locked(profile) &&
                        store.entriesOrNull()?.firstOrNull { it.profileId == profile.id }?.let {
                            it.automation && it.binding == entry.binding
                        } == true
                }
                // Never alongside the foreground's own intake and handoff for this client.
                val gate = AutomationGate.forProfile(profile.id)
                val unchanged = try {
                    profiles().firstOrNull { it.id == profile.id }?.let { it == profile && eligible(it) } == true
                } catch (_: Exception) { false }
                if (!unchanged || !owner() || !gate.tryLock()) continue
                try {
                    kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence(owner)) {
                        automate(profile, client, owner)
                    }
                } catch (cancel: CancellationException) {
                    if (!owner() && !cancelled()) continue
                    throw cancel
                } catch (_: Exception) {
                    // Each runner keeps its own records; an unavailable feed or manager waits for the next check.
                } finally {
                    gate.unlock()
                }
            }
        }
        sync(context)
        return found
    }

    /** One read of the client's own counters into its traffic history. A failed read leaves a gap, nothing else. */
    private suspend fun recordTraffic(store: Store, profile: RememberedRemoteProtocolProfiles.Profile, binding: String,
                                      client: TorrentClient, now: () -> Long) {
        val totals = try {
            client.trafficTotals()
        } catch (slow: kotlinx.coroutines.TimeoutCancellationException) {
            null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null } ?: return
        // Rechecked under the store's lock: turning the history or monitoring off meanwhile keeps this sample out.
        store.addTraffic(profile.id, binding,
            RemoteTrafficHistory.Sample(now(), totals.downloadedBytes, totals.uploadedBytes, totals.scope))
    }

    /** Feed intake, then completion handoff, for one client with its own records, exactly as in the foreground. */
    private suspend fun automate(context: Context, profile: RememberedRemoteProtocolProfiles.Profile, client: TorrentClient,
                                 owner: () -> Boolean) {
        if (automatable(profile)) try {
            val ops = io.github.gamesbyian.chunks.rpc.ClientOperations(client)
            io.github.gamesbyian.chunks.discovery.FeedAutoIntake.runner(context).tick(profile.id, owner) { ops }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // The handoff still runs.
        }
        CompletionHandoff.runner(context).tick(profile.id, CompletionHandoff.clientBinding(profile), owner) { client }
    }

    fun notice(found: Found): String = listOfNotNull(
        found.completed.takeIf { it > 0 }?.let { if (it == 1) "1 transfer finished" else "$it transfers finished" },
        found.errors.takeIf { it > 0 }?.let { if (it == 1) "1 new error" else "$it new errors" }
    ).joinToString(", ") + " on ${found.label}."

    /** Whether Android can show these notifications at all. */
    fun notificationsAllowed(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    } catch (_: RuntimeException) { false }

    private fun shown(context: Context, profileId: String): Boolean = try {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .any { it.id == NOTIFICATION_ID && it.tag == profileId }
    } catch (_: RuntimeException) { false }

    private fun notify(context: Context, found: Found) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Remote client monitoring",
                NotificationManager.IMPORTANCE_DEFAULT).apply { description = "Finished transfers and errors on clients you chose to monitor" })
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // One notification per client, keyed by its stable ID rather than its editable name.
            manager.notify(found.profileId, NOTIFICATION_ID, Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Remote clients")
                .setContentText(notice(found))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
        } catch (_: RuntimeException) {
            // Without notification permission the result still shows in Connections.
        }
    }
}

/** Android-scheduled background check of the clients the person chose to monitor. Read-only. */
class RemoteBackgroundMonitorJobService : JobService() {
    @Volatile private var current: kotlinx.coroutines.Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val main = Handler(Looper.getMainLooper())
        // A stop from Android cancels the read in flight, not only the next client.
        lateinit var run: kotlinx.coroutines.Job
        run = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                RemoteBackgroundMonitor.runOnce(applicationContext, cancelled = { current !== run })
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // An unavailable client must not terminate the app process.
            } finally {
                main.post {
                    if (current === run) {
                        current = null
                        jobFinished(params, false)
                    }
                }
            }
        }
        current = run
        run.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        current?.cancel()
        current = null
        return false
    }
}
