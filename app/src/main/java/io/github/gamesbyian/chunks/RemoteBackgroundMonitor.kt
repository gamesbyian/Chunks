package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O097 / F14.10: opt-in background monitoring of every saved remote client.
 *
 * Each client is enabled separately. Android runs the check about every half hour when a network is available and
 * may delay or skip it (Doze, battery limits); it persists across a restart of the phone. The monitoring read
 * reports inventory. Separately consented automation uses the same profile's exclusive lease. A
 * private notification counts newly completed transfers and new errors, without names. The first check records
 * the client as it is. rTorrent lists only one kind of error, a file check that could not finish. A client whose server or account changed, or that has a transfer lock, is skipped.
 */
internal object RemoteBackgroundMonitor {
    const val JOB_ID = 4113
    private const val NOTIFICATION_ID = 4200
    private const val UNREACHABLE_ID = 4201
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
        /** [automation] was allowed with feed intake named. rTorrent's older consent covered completion handoffs only. */
        val feeds: Boolean = false,
        /** O080: separately chosen, each check also saves the client's own traffic counters. */
        val traffic: Boolean = false,
        /** O040: this client's background automation also waits for this phone. Never assumed; off unless chosen. */
        val phoneUnmetered: Boolean = false,
        val phoneCharging: Boolean = false,
        /** What automation waited for at the last check, or null when it did not wait. */
        val waitingFor: String? = null,
        /** O165: which results of this client notify. What is not chosen is still recorded, so it never notifies later. */
        val alerts: Alerts = Alerts(),
        /** Checks in a row that could not reach the client, and whether that was already notified. */
        val failures: Int = 0,
        val unreachableNotified: Boolean = false
    ) {
        val phone get() = LocalTransferConditions(requireUnmetered = phoneUnmetered, requireCharging = phoneCharging)

        /** The person's own choices stay as stored when a check saves its result. */
        internal fun choicesOf(other: Entry) = copy(automation = other.automation, feeds = other.feeds, traffic = other.traffic,
            phoneUnmetered = other.phoneUnmetered, phoneCharging = other.phoneCharging, alerts = other.alerts)
        override fun toString() = "Background monitor entry (redacted)"
    }

    data class Alerts(val finished: Boolean = true, val errors: Boolean = true, val unreachable: Boolean = false)

    /** One missed check is common on a phone; a second in a row, about half an hour later, is worth telling. */
    const val UNREACHABLE_AFTER = 2

    /** One lock for every read-modify-write. An unreadable store reads as null and is never rewritten except by [reset]. */
    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_remote_background_monitor_v1", Context.MODE_PRIVATE)
        private val traffic = RemoteTrafficHistory.Store(context)
        private data class Observation(val encoded: String, val entries: List<Entry>?)
        private var previous: Observation? = null

        fun entriesOrNull(): List<Entry>? = synchronized(LOCK) {
            val encoded = try {
                prefs.getString(K_ENTRIES, "[]") ?: "[]"
            } catch (_: RuntimeException) {
                return@synchronized null
            }
            // Each write fence still observes the current value, including edits by a different Store.
            previous?.let { if (it.encoded == encoded) return@synchronized it.entries }
            val entries = try {
                val json = JSONArray(encoded)
                (0 until json.length()).map { decode(json.getJSONObject(it)) }
            } catch (_: Exception) { null }
            previous = Observation(encoded, entries)
            entries
        }

        fun entries(): List<Entry> = entriesOrNull().orEmpty()

        /** Turning on starts again from the client as it is; turning off forgets what was seen. */
        fun set(profileId: String, binding: String?): Boolean = synchronized(LOCK) {
            val rest = entriesOrNull()?.filter { it.profileId != profileId } ?: return@synchronized false
            traffic.clear(profileId)
            write(if (binding == null) rest else rest + Entry(profileId, binding))
        }

        fun update(expected: Entry, next: Entry): Boolean = update(expected, { next })

        /** Settle one observation and its notices while alert edits use the same lock. */
        fun update(
            expected: Entry,
            change: (Entry) -> Entry,
            afterSave: (Entry) -> Unit = {}
        ): Boolean = editEntry(expected.profileId, afterSave) { current ->
            if (current.choicesOf(expected).copy(waitingFor = expected.waitingFor) != expected) return@editEntry null
            change(current).choicesOf(current).let {
                // A wait only describes the phone conditions under which the check started.
                if (current.phone == expected.phone) it else it.copy(waitingFor = null)
            }
        }

        private fun editEntry(
            profileId: String, afterSave: (Entry) -> Unit = {}, change: (Entry) -> Entry?
        ): Boolean = synchronized(LOCK) {
            val all = entriesOrNull() ?: return@synchronized false
            val index = all.indexOfFirst { it.profileId == profileId }
            if (index < 0) return@synchronized false
            val next = change(all[index]) ?: return@synchronized false
            if (!write(all.toMutableList().apply { this[index] = next })) return@synchronized false
            afterSave(next)
            true
        }

        /** Saves a traffic sample only while this client's history is still on under the same binding. */
        fun addTraffic(profileId: String, binding: String, sample: RemoteTrafficHistory.Sample): Boolean = synchronized(LOCK) {
            val entry = entriesOrNull()?.firstOrNull { it.profileId == profileId } ?: return@synchronized false
            entry.traffic && entry.binding == binding && traffic.add(profileId, binding, sample)
        }

        /** The same for a client that counts only per job. */
        fun addJobTraffic(profileId: String, binding: String, atMillis: Long,
            read: io.github.gamesbyian.chunks.rpc.ClientJobTraffic): Boolean = synchronized(LOCK) {
            val entry = entriesOrNull()?.firstOrNull { it.profileId == profileId } ?: return@synchronized false
            entry.traffic && entry.binding == binding && traffic.addJobs(profileId, binding, atMillis, read)
        }

        /** Keep or stop a traffic history for a monitored client; its observations are kept. */
        fun setTraffic(profileId: String, on: Boolean): Boolean = editEntry(profileId) { entry ->
            // Turning the history off forgets it.
            if (!on && !traffic.clear(profileId)) null else entry.copy(traffic = on)
        }

        /** Allow or stop background automation for a monitored client; its observations are kept. */
        fun setAutomation(profileId: String, on: Boolean): Boolean = editEntry(profileId) { it.copy(automation = on, feeds = on) }

        /** What this phone must be before this client's background automation runs. Remote transfers themselves go on. */
        fun setPhone(profileId: String, unmetered: Boolean, charging: Boolean): Boolean = editEntry(profileId) {
            it.copy(phoneUnmetered = unmetered, phoneCharging = charging, waitingFor = null)
        }

        fun setAlerts(profileId: String, alerts: Alerts): Boolean = editEntry(profileId) { it.copy(alerts = alerts) }

        /** Turns monitoring off for every client. */
        fun reset(): Boolean = synchronized(LOCK) { traffic.retain(emptySet()); write(emptyList()) }

        private fun write(all: List<Entry>) = try {
            prefs.edit().putString(K_ENTRIES, JSONArray().apply { all.forEach { put(encode(it)) } }.toString()).commit()
        } catch (_: RuntimeException) { false }

        private fun encode(e: Entry) = JSONObject().put("profile", e.profileId).put("binding", e.binding)
            .put("attempt", e.lastAttemptMillis).put("success", e.lastSuccessMillis)
            .put("shownCompleted", e.shownCompleted).put("shownErrors", e.shownErrors).put("automation", e.automation).put("feeds", e.feeds).put("traffic", e.traffic)
            .put("phoneUnmetered", e.phoneUnmetered).put("phoneCharging", e.phoneCharging)
            .put("alertFinished", e.alerts.finished).put("alertErrors", e.alerts.errors).put("alertUnreachable", e.alerts.unreachable)
            .put("failures", e.failures).put("unreachableNotified", e.unreachableNotified).apply {
                e.waitingFor?.let { put("waitingFor", it) }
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
            o.optInt("shownCompleted"), o.optInt("shownErrors"), o.optBoolean("automation"), o.optBoolean("feeds"), o.optBoolean("traffic"),
            o.optBoolean("phoneUnmetered"), o.optBoolean("phoneCharging"), if (o.has("waitingFor")) o.getString("waitingFor") else null,
            Alerts(o.optBoolean("alertFinished", true), o.optBoolean("alertErrors", true), o.optBoolean("alertUnreachable")),
            o.optInt("failures"), o.optBoolean("unreachableNotified"))

        private companion object {
            val LOCK = Any()
            const val K_ENTRIES = "entries"
        }
    }

    /**
     * Both saved rosters in one shape. rTorrent keeps its own encrypted roster and ID. [unreadable] is called when a
     * roster could not be read, so a missing client is then unknown and not forgotten.
     */
    fun savedClients(context: Context, unreadable: () -> Unit = {}): List<RememberedRemoteProtocolProfiles.Profile> {
        val typed = RememberedRemoteProtocolProfiles(context)
        val rtorrent = RememberedRemoteProfileRoster(context)
        return (typed.list() + rtorrent.list().map {
            RememberedRemoteProtocolProfiles.Profile(it.id, RemoteBackendKind.RTORRENT, it.label, it.credentials, null,
                it.lastVerifiedAt ?: 0)
        }).also { if (typed.unreadable || rtorrent.unreadable) unreadable() }
    }

    /** The clients that can be monitored: saved and verified, with their exact identity intact. */
    fun eligible(p: RememberedRemoteProtocolProfiles.Profile) = p.lastVerifiedAtMillis > 0 &&
        (p.backend == RemoteBackendKind.DELUGE || p.delugeDaemonHostId == null) &&
        p.id == try {
            io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
                p.backend, p.credentials.endpoint, p.credentials.username, p.delugeDaemonHostId).value
        } catch (_: IllegalArgumentException) {
            // One unusable saved address must not hide or stop the other clients.
            null
        }

    /** A typed command client for every background command. The [reader] of aria2, rTorrent and BiglyBT cannot write. */
    fun automatable(p: RememberedRemoteProtocolProfiles.Profile) = when (p.backend) {
        RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT, RemoteBackendKind.DELUGE -> true
        else -> false
    }

    /** Clients that a feed rule can add to. */
    fun takesFeeds(p: RememberedRemoteProtocolProfiles.Profile) = automatable(p) || p.backend == RemoteBackendKind.RTORRENT ||
        AdditionalClientFeedIntake.serves(p)

    /** Completion handoffs exist for every client. */
    fun handsOff(p: RememberedRemoteProtocolProfiles.Profile) = automatable(p) || p.backend == RemoteBackendKind.ARIA2 ||
        p.backend == RemoteBackendKind.RTORRENT || p.backend == RemoteBackendKind.BIGLYBT

    /** Clients that report byte counters of their own. aria2 has them only per job. */
    fun tracksTraffic(p: RememberedRemoteProtocolProfiles.Profile) = automatable(p) || p.backend == RemoteBackendKind.ARIA2 ||
        p.backend == RemoteBackendKind.RTORRENT || p.backend == RemoteBackendKind.BIGLYBT

    /** The person's lock for this exact server and account; an unknown scope counts as locked. */
    fun privacyLocked(context: Context, p: RememberedRemoteProtocolProfiles.Profile): Boolean {
        val scope = if (p.backend == RemoteBackendKind.RTORRENT)
            io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope.fromAccount(p.credentials.endpoint, p.credentials.username)
            else CombinedReadOnlyProtocolAdmission.accountPrivacyScope(p.backend, p.id)
        return scope == null || TransferPrivacyPolicyStore(context).mode(scope) != TransferLockMode.NEVER
    }

    /** A read-only view of a client without typed background commands. Nothing here can write to it. */
    fun reader(p: RememberedRemoteProtocolProfiles.Profile): TorrentClient = when (p.backend) {
        RemoteBackendKind.RTORRENT -> {
            val remote = io.github.gamesbyian.chunks.rpc.RTorrentRemote(p.credentials)
            val adapter = io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote)
            fun signedIn() = remote.readAuthenticationEvidence() ==
                io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED
            io.github.gamesbyian.chunks.media.InventoryReadClient(io.github.gamesbyian.chunks.rpc.TorrentClientKind.RTORRENT,
                traffic = { remote.throttleCounters().takeIf { signedIn() } },
                exact = { hash -> adapter.torrent(hash).also { if (!signedIn()) throw java.io.IOException(tr("common.the_client_did_not_ask_for_this",
                    "The client did not ask for this login")) } },
                exactFiles = { hash -> adapter.files(hash).also { if (!signedIn()) throw java.io.IOException(tr("common.the_client_did_not_ask_for_this",
                    "The client did not ask for this login")) } },
                exactLabels = { hash -> adapter.labels(hash).also { if (!signedIn()) throw java.io.IOException(tr("common.the_client_did_not_ask_for_this",
                    "The client did not ask for this login")) } }) {
                val listed = remote.listCompleteSessionTransfers(withMetadata = true)
                // An open server cannot show that this saved account is the one that answered.
                if (!signedIn()) throw java.io.IOException(tr("common.the_client_did_not_ask_for_this",
                    "The client did not ask for this login"))
                val environment = io.github.gamesbyian.chunks.model.EnvironmentId(p.id)
                listed.map { io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromRTorrent(environment, it) }
            }
        }
        RemoteBackendKind.BIGLYBT -> BiglyMonitorClient(io.github.gamesbyian.chunks.rpc.BiglyBtRpc(p.credentials))
        else -> io.github.gamesbyian.chunks.media.InventoryReadClient(
            io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2,
            byJob = { io.github.gamesbyian.chunks.rpc.Aria2Rpc(p.credentials.endpoint, p.credentials.password).jobTraffic() }) { readAria2(p) }
    }

    /** aria2 through the same authenticated read-only inventory as Transfers, bound to the saved exact identity. */
    suspend fun readAria2(p: RememberedRemoteProtocolProfiles.Profile): List<io.github.gamesbyian.chunks.model.UnifiedTransferObservation> {
        val read = io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient().inspect(
            io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient.Configuration(p.backend, p.credentials, null))
        if (read.backend != p.backend || read.environment.value != p.id || !read.snapshot.canClaimCompleteLiveInventory)
            throw java.io.IOException(tr("remote_background_monitor.the_clients_answer_could_not_be_verified",
                "The client's answer could not be verified"))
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
        profiles: (unreadable: () -> Unit) -> List<RememberedRemoteProtocolProfiles.Profile> = { savedClients(context, it) },
        clientFor: (RememberedRemoteProtocolProfiles.Profile) -> TorrentClient = {
            if (automatable(it)) RemoteTorrentClients.create(it.backend, it.credentials, it.delugeDaemonHostId) else reader(it)
        },
        locked: (RememberedRemoteProtocolProfiles.Profile) -> Boolean = { privacyLocked(context, it) },
        shown: (String) -> Boolean = { id -> shown(context, id) },
        notify: (Found) -> Unit = { notify(context, it) },
        /** The label of a client that cannot be reached, or null once it answered again. */
        connection: (String, String?) -> Unit = { id, label ->
            if (label == null) clearUnreachable(context, id) else notifyUnreachable(context, id, label)
        },
        phone: (LocalTransferConditions) -> DeviceTransferConditions = { it.observeDevice(context) },
        copyBatch: RemoteFolderCopies.Batch? = null,
        automate: suspend (RememberedRemoteProtocolProfiles.Profile, TorrentClient, () -> Boolean) -> Unit = { p, c, owner ->
            automate(context, p, c, owner, copyBatch)
        }
    ): List<Found> {
        val store = Store(context)
        if (store.entriesOrNull().isNullOrEmpty() || cancelled()) return emptyList()
        val found = mutableListOf<Found>()
        val generation = RemoteCredentialLock.capture()
        fun active() = !cancelled() && RemoteCredentialLock.current(generation)
        var unreadable = false
        val saved = profiles { unreadable = true }
        for (entry in store.entriesOrNull() ?: return found) {
            currentCoroutineContext().ensureActive()
            if (!active()) break
            val profile = saved.firstOrNull { it.id == entry.profileId }
            if (profile == null && unreadable) {
                // The phone's key store can be briefly unavailable. Nothing the person chose or collected is dropped.
                store.update(entry, entry.copy(lastAttemptMillis = now(), problem = tr("remote_background_monitor.the_saved_login_could_not_be_read",
                    "The saved login could not be read.")))
                continue
            }
            if (profile == null) {
                // A forgotten client is never read again; its choice goes with it.
                store.set(entry.profileId, null)
                if (entry.unreachableNotified) connection(entry.profileId, null)
                continue
            }
            val attempt = entry.copy(lastAttemptMillis = now(), waitingFor = null)
            val problem = when {
                !eligible(profile) -> tr("remote_background_monitor.this_client_is_no_longer_verified",
                    "This client is no longer verified.")
                CompletionHandoff.clientBinding(profile) != entry.binding ->
                    tr("remote_background_monitor.this_client_now_points_at_a_different",
                        "This client now points at a different address or account. Turn monitoring off and on again.")
                locked(profile) -> tr("remote_background_monitor.this_client_has_a_transfer_lock_so",
                    "This client has a transfer lock, so it is not read in the background.")
                else -> null
            }
            if (problem != null) { store.update(entry, attempt.copy(problem = problem)); continue }
            fun observationCurrent() = active() && !locked(profile)
            val client = try {
                clientFor(profile)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_CHECK, failure)
                if (observationCurrent()) store.update(entry, attempt.copy(problem = tr("remote_background_monitor.this_client_cannot_be_read_in_the",
                    "This client cannot be read in the background.")))
                continue
            }
            fun missed() {
                // A check Android stopped says nothing about the client.
                if (!observationCurrent()) return
                val failures = entry.failures + 1
                store.update(entry, change = { current ->
                    val tell = entry.alerts.unreachable && current.alerts.unreachable && failures >= UNREACHABLE_AFTER
                    attempt.copy(problem = tr("remote_background_monitor.the_last_background_check_could_not_reach",
                        "The last background check could not reach this client."),
                        failures = failures, unreachableNotified = entry.unreachableNotified || tell)
                }, afterSave = { result ->
                    if (!entry.unreachableNotified && result.unreachableNotified) connection(profile.id, profile.label)
                })
            }
            if (!observationCurrent()) continue
            val listed = try {
                client.torrents()
            } catch (slow: kotlinx.coroutines.TimeoutCancellationException) {
                // A client's own read deadline is an unreachable client, not a stop of the whole check.
                currentCoroutineContext().ensureActive()
                missed()
                continue
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_CHECK, failure)
                missed()
                continue
            }
            if (!active()) break
            if (locked(profile)) continue
            val completeHashes = linkedSetOf<String>()
            val errorHashes = linkedSetOf<String>()
            for (transfer in listed) {
                if (CompletionHandoff.finished(transfer, client.kind)) completeHashes.add(transfer.hash)
                if (transfer.runState == ClientRunState.ERROR) errorHashes.add(transfer.hash)
            }
            val (complete, newComplete) = completeHashes.observeAgainst(entry.complete)
            val (errors, newErrors) = errorHashes.observeAgainst(entry.errors)
            val summary = tr("remote_background_monitor.transfers_complete",
                "{listedCount} transfers, {completeCount} complete{detail}",
                listed.size, complete.size, if (profile.backend != RemoteBackendKind.RTORRENT) tr("remote_background_monitor.with_errors",
                    ", {errorsCount} with errors",
                    errors.size) else tr("remote_background_monitor.with_a_failed_file_check",
                    ", {errorsCount} with a failed file check",
                    errors.size))
            // Add to a notification the person has not dismissed yet, rather than replacing its count.
            val unread = shown(profile.id)
            fun willNotify(alerts: Alerts) =
                newComplete > 0 && entry.alerts.finished && alerts.finished ||
                    newErrors > 0 && entry.alerts.errors && alerts.errors
            fun unmet(e: Entry): List<String> {
                val conditions = e.phone
                return if (conditions.enabled) conditions.unmet(phone(conditions)) else emptyList()
            }
            val waiting = if (entry.automation && handsOff(profile)) unmet(entry) else emptyList()
            if (!observationCurrent()) continue
            val updated = store.update(entry, change = { current ->
                val notifying = willNotify(current.alerts)
                val previousCompleted = if (unread) current.shownCompleted else 0
                val previousErrors = if (unread) current.shownErrors else 0
                attempt.copy(waitingFor = waiting.takeIf { it.isNotEmpty() }?.joinToString(" and "),
                    complete = complete, errors = errors, lastSuccessMillis = attempt.lastAttemptMillis,
                    summary = summary, problem = null, failures = 0, unreachableNotified = false,
                    shownCompleted = when {
                        !notifying -> previousCompleted
                        !current.alerts.finished -> 0
                        entry.alerts.finished -> previousCompleted + newComplete
                        else -> previousCompleted
                    },
                    shownErrors = when {
                        !notifying -> previousErrors
                        !current.alerts.errors -> 0
                        entry.alerts.errors -> previousErrors + newErrors
                        else -> previousErrors
                    })
            }, afterSave = { result ->
                if (entry.unreachableNotified) connection(profile.id, null)
                if (willNotify(result.alerts)) {
                    Found(profile.id, profile.label, result.shownCompleted, result.shownErrors).also { found += it; notify(it) }
                }
            })
            if (updated && entry.traffic && tracksTraffic(profile) && observationCurrent())
                recordTraffic(store, profile, entry.binding, client, now, ::observationCurrent)
            if (entry.automation && handsOff(profile) && waiting.isEmpty() && observationCurrent()) {
                // The same exact saved client, login generation, unlocked state and consent must hold through every write.
                val owner: () -> Boolean = {
                    observationCurrent() &&
                        store.entriesOrNull()?.firstOrNull { it.profileId == profile.id }?.let {
                            it.automation && it.binding == entry.binding && unmet(it).isEmpty()
                        } == true
                }
                // Never alongside the foreground's own intake and handoff for this client.
                val unchanged = try {
                    profiles {}.firstOrNull { it.id == profile.id }?.let { it == profile && eligible(it) } == true
                } catch (_: Exception) { false }
                if (!unchanged || !owner()) continue
                val lease = AutomationGate.tryAcquire(profile.id) ?: continue
                try {
                    kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence(owner)) {
                        automate(profile, client, owner)
                    }
                } catch (cancel: CancellationException) {
                    if (!owner() && !cancelled()) continue
                    throw cancel
                } catch (failure: Exception) {
                    BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_CHECK, failure)
                    // Each runner keeps its own records; an unavailable feed or manager waits for the next check.
                } finally {
                    lease.close()
                }
            }
        }
        sync(context)
        return found
    }

    /** Idle checks preserve the exact stored order and do not need an index of the previous roster. */
    private fun LinkedHashSet<String>.observeAgainst(previous: List<String>?): Pair<List<String>, Int> {
        if (previous == null || isEmpty()) return toList() to 0
        if (previous.size == size) {
            val current = iterator()
            if (previous.all { it == current.next() }) return previous to 0
        }
        val known = previous.toHashSet()
        return toList() to count { it !in known }
    }

    /** One read of the client's own counters into its traffic history. A failed read leaves a gap, nothing else. */
    private suspend fun recordTraffic(store: Store, profile: RememberedRemoteProtocolProfiles.Profile, binding: String,
                                      client: TorrentClient, now: () -> Long, owner: () -> Boolean) {
        var byJob: io.github.gamesbyian.chunks.rpc.ClientJobTraffic? = null
        val totals = try {
            client.trafficTotals().also { if (it == null && owner()) byJob = client.jobTraffic() }
        } catch (slow: kotlinx.coroutines.TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
        if (!owner()) return
        byJob?.let { store.addJobTraffic(profile.id, binding, now(), it) }
        if (totals == null) return
        // Rechecked under the store's lock: turning the history or monitoring off meanwhile keeps this sample out.
        store.addTraffic(profile.id, binding,
            RemoteTrafficHistory.Sample(now(), totals.downloadedBytes, totals.uploadedBytes, totals.scope))
    }

    /** The person's own choice for this client; a check still verifies the rest before it acts. */
    fun automationOn(context: Context, profileId: String) =
        Store(context).entriesOrNull()?.any { it.profileId == profileId && it.automation } == true

    private fun feedsAllowedConsent(context: Context, profile: RememberedRemoteProtocolProfiles.Profile) =
        Store(context).entriesOrNull()?.any { it.profileId == profile.id && it.automation && it.feeds } == true

    /** True only when background automation was allowed with feed intake named, and there is a rule to run. */
    private fun feedsAllowed(context: Context, profile: RememberedRemoteProtocolProfiles.Profile) =
        feedsAllowedConsent(context, profile) &&
            io.github.gamesbyian.chunks.discovery.FeedAutoIntake.Store(context).rules().values.any { it.profileId == profile.id && !it.paused }

    /** Feed intake, then completion handoff, for one client with its own records, exactly as in the foreground. */
    private suspend fun automate(context: Context, profile: RememberedRemoteProtocolProfiles.Profile, client: TorrentClient,
                                 owner: () -> Boolean, copyBatch: RemoteFolderCopies.Batch?) {
        if (automatable(profile) || profile.backend == RemoteBackendKind.RTORRENT && feedsAllowed(context, profile)) try {
            val ops = if (automatable(profile)) io.github.gamesbyian.chunks.rpc.ClientOperations(client)
                else RTorrentFeedIntake.background(profile)
            io.github.gamesbyian.chunks.discovery.FeedAutoIntake.runner(context).tick(profile.id, owner) { ops }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_FEEDS, failure)
            // The handoff still runs.
        }
        if (AdditionalClientFeedIntake.serves(profile) && feedsAllowed(context, profile)) try {
            AdditionalClientFeedIntake.tick(context, profile, owner)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_FEEDS, failure)
            // The handoff still runs.
        }
        // O043: the end of a timed limit on a saved rTorrent client. The other clients have their own Android job.
        if (profile.backend == RemoteBackendKind.RTORRENT && TimedLimits.rTorrentDue(context, profile.id)) try {
            rTorrentCopyTarget(profile, owner)?.let { TimedLimits.tickRTorrent(context, profile.id, owner, it.createOperations().client) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_LIMITS, failure)
            // The limit stays for a later try.
        }
        // O035/O044: a stall watch that was also allowed here.
        if (RemoteStallStore(context).read().orEmpty().any { it.profileId == profile.id && it.background && !it.finished }) try {
            stallWatches(context, profile, client, owner)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_STALL, failure)
            // Nothing was judged, so the watch keeps waiting.
        }
        // O153: only while this device's own engine is already running and its transfers have no lock.
        val copies = when {
            !StandingRoutes.pending(context, profile.id) -> null
            automatable(profile) -> ProtocolMoveTarget(profile.id, profile.label, ProtocolAliasScope.of(profile.id),
                ownerCurrent = owner) { io.github.gamesbyian.chunks.rpc.ClientOperations(client) } to CompletionHandoff.clientBinding(profile)
            // An rTorrent ID already names its address and account, and the permission was saved with it.
            profile.backend == RemoteBackendKind.RTORRENT -> rTorrentCopyTarget(profile, owner)?.to(profile.id)
            // The consent that names feed intake also names these copies.
            feedsAllowedConsent(context, profile) -> AdditionalClientFeedIntake.copyTarget(profile, owner)?.to(CompletionHandoff.clientBinding(profile))
            else -> null
        }
        if (copies != null) try {
            val privacy = TransferPrivacyPolicyStore(context)
            LateRouteGrants.tick(context, copies.first, copies.second,
                localAllowed = { privacy.mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER }, ownerCurrent = owner)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_ROUTES, failure)
            // The handoff still runs.
        }
        try {
            CompletionHandoff.runner(context).tick(profile.id, CompletionHandoff.clientBinding(profile), owner) { client }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_HANDOFF, failure)
            // The copies still run.
        }
        // O116: copies of finished transfers to a folder here, only for a rule that also allows background checks.
        if (takesFeeds(profile)) RemoteStandingCopies.tick(context, profile.id, CompletionHandoff.clientBinding(profile), owner,
            metainfo = if (profile.backend != RemoteBackendKind.RTORRENT) null
                else { hash -> io.github.gamesbyian.chunks.rpc.RTorrentRemote(profile.credentials).readOriginalMetainfo(hash) },
            background = true, batch = copyBatch) { client }
    }

    private suspend fun stallWatches(context: Context, profile: RememberedRemoteProtocolProfiles.Profile, client: TorrentClient,
                                     owner: () -> Boolean) {
        if (profile.backend == RemoteBackendKind.RTORRENT) {
            val remote = signedInRTorrent(profile, owner) ?: return
            RemoteStallRecovery.tick(context, profile.id, profile.id, owner, reserve = { AutoCloseable { } }, background = true) {
                io.github.gamesbyian.chunks.rpc.ClientOperations(RTorrentStallClient(remote))
            }
            return
        }
        RemoteStallRecovery.tick(context, profile.id, CompletionHandoff.clientBinding(profile), owner, background = true) {
            io.github.gamesbyian.chunks.rpc.ClientOperations(when (profile.backend) {
                RemoteBackendKind.ARIA2 -> AriaStallClient {
                    io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient().inspect(
                        io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient.Configuration(profile.backend, profile.credentials, null))
                        .also { if (it.environment.value != profile.id) throw java.io.IOException(tr("remote_background_monitor.another_client_answered",
                            "Another client answered")) }.registration
                }
                RemoteBackendKind.BIGLYBT -> BiglyStallClient(io.github.gamesbyian.chunks.rpc.BiglyBtRpc(profile.credentials))
                else -> client
            })
        }
    }

    /**
     * Where a saved permission may copy a job on a saved rTorrent client. Null unless the server asked for this exact
     * login just now, since an open server cannot show which account answered.
     */
    suspend fun rTorrentCopyTarget(p: RememberedRemoteProtocolProfiles.Profile, owner: () -> Boolean): ProtocolMoveTarget? {
        val remote = signedInRTorrent(p, owner) ?: return null
        return ProtocolMoveTarget(p.id, p.label, remote.addAccountScope(), connectionWitness = remote, ownerCurrent = owner) {
            io.github.gamesbyian.chunks.rpc.ClientOperations(io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(remote))
        }
    }

    private suspend fun signedInRTorrent(p: RememberedRemoteProtocolProfiles.Profile, owner: () -> Boolean): io.github.gamesbyian.chunks.rpc.RTorrentRemote? {
        val remote = io.github.gamesbyian.chunks.rpc.RTorrentRemote(p.credentials)
        try {
            remote.listCompleteSessionTransfers(withMetadata = false)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return null
        }
        if (remote.readAuthenticationEvidence() != io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED ||
            RTorrentStallClient.idOf(remote) != p.id || !owner()) return null
        return remote
    }

    fun notice(found: Found): String = listOfNotNull(
        found.completed.takeIf { it > 0 }?.let { if (it == 1) tr("remote_background_monitor.1_transfer_finished", "1 transfer finished") else tr("remote_background_monitor.transfers_finished",
            "{value} transfers finished",
            it) },
        found.errors.takeIf { it > 0 }?.let { if (it == 1) tr("remote_background_monitor.1_new_error", "1 new error") else tr("remote_background_monitor.new_errors",
            "{value} new errors",
            it) }
    ).joinToString(", ") + " on ${found.label}."

    /** Whether Android can show these notifications at all. */
    fun notificationsAllowed(context: Context): Boolean = AppNoticeChannel.REMOTE.mayPost(context)

    private fun shown(context: Context, profileId: String): Boolean = try {
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .any { it.id == NOTIFICATION_ID && it.tag == profileId }
    } catch (_: RuntimeException) { false }

    private fun notify(context: Context, found: Found) =
        post(context, found.profileId, NOTIFICATION_ID, android.R.drawable.stat_sys_download_done, notice(found))

    private fun notifyUnreachable(context: Context, profileId: String, label: String) =
        post(context, profileId, UNREACHABLE_ID, android.R.drawable.stat_notify_error, unreachableNotice(label))

    fun unreachableNotice(label: String) = tr("remote_background_monitor.could_not_be_reached_from_this_device",
        "{label} could not be reached from this device in the last {unreachableAFTER} background checks.",
        label, UNREACHABLE_AFTER)

    fun clearUnreachable(context: Context, profileId: String) {
        try {
            context.getSystemService(NotificationManager::class.java).cancel(profileId, UNREACHABLE_ID)
        } catch (_: RuntimeException) {
            // The person can still dismiss it.
        }
    }

    private fun post(context: Context, profileId: String, id: Int, icon: Int, text: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            AppNoticeChannel.REMOTE.register(manager)
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // One notification per client, keyed by its stable ID rather than its editable name.
            manager.notify(profileId, id, Notification.Builder(context, AppNoticeChannel.REMOTE.id)
                .setSmallIcon(icon)
                .setContentTitle(tr("common.remote_clients", "Remote clients"))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
        } catch (_: RuntimeException) {
            // Without notification permission the result still shows in Connections.
        }
    }
}

/** BiglyBT's whole job list with error states, private jobs included. Every command is refused. */
internal class BiglyMonitorClient(private val rpc: io.github.gamesbyian.chunks.rpc.BiglyBtRpc) : TorrentClient by
    io.github.gamesbyian.chunks.media.InventoryReadClient(io.github.gamesbyian.chunks.rpc.TorrentClientKind.BIGLYBT,
        traffic = rpc::trafficTotals, read = { emptyList() }) {
    override suspend fun torrents(): List<io.github.gamesbyian.chunks.rpc.ClientTorrent> = rpc.monitor().jobs
        .filter { it.metadataKnown }.map { job ->
            // Selected bytes stand for the payload only when every file is wanted.
            val done = job.selectedCompletedBytes.takeIf { job.selectedBytes == job.totalBytes }
            val complete = done != null && done > 0 && done == job.totalBytes
            io.github.gamesbyian.chunks.rpc.ClientTorrent(job.reportedHash.lowercase(), job.name, when {
                job.hasError == true -> ClientRunState.ERROR
                job.reportedStatus in 1..2 -> ClientRunState.CHECKING
                complete -> if (job.reportedStatus == 0) ClientRunState.STOPPED else ClientRunState.SEEDING
                job.reportedStatus == 0 -> ClientRunState.STOPPED
                else -> ClientRunState.DOWNLOADING
            }, job.totalBytes, done, job.downloadBytesPerSecond, job.uploadBytesPerSecond, job.reportedDirectory)
        }
}

/** Android-scheduled check of the clients the person chose to monitor. */
class RemoteBackgroundMonitorJobService : JobService() {
    private val job = ScheduledJobRun(this)

    override fun onStartJob(params: JobParameters): Boolean = job.start(params) { active, _ ->
        val copies = RemoteFolderCopies.Batch()
        RemoteBackgroundMonitor.runOnce(applicationContext, cancelled = { !active() }, copyBatch = copies)
        copies.awaitSettled()
    }

    override fun onStopJob(params: JobParameters): Boolean = job.stop(params)

    override fun onDestroy() {
        job.close()
        super.onDestroy()
    }
}
