package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteTrackerStatus
import io.github.gamesbyian.chunks.model.TrackerFacts
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Version-qualified XMWebUI inspection and explicitly reviewed stopped-queue operations. */
internal class BiglyBtRpc(
    private val credentials: RemoteCredentials,
    private val wire: TransmissionReadOnlyRpc.Wire = TransmissionReadOnlyRpc.HttpWire(credentials.username)
) {
    private val endpoint = TransmissionReadOnlyRpc.validateEndpoint(credentials.endpoint)
    val queueScope: String by lazy {
        val exactEndpoint = listOf(endpoint.scheme.lowercase(Locale.ROOT), endpoint.host.lowercase(Locale.ROOT),
            (if (endpoint.port != -1) endpoint.port else if (endpoint.scheme.equals("https", true)) 443 else 80).toString(),
            endpoint.rawPath, credentials.username)
        val digest = MessageDigest.getInstance("SHA-256").digest(JSONArray(exactEndpoint).toString().toByteArray())
        "biglybt-queue:" + digest.toHexString()
    }

    data class Snapshot(val engineVersion: String, val webUiVersion: String, val jobs: List<Job>,
        internal val instance: String? = null,
        // Volatile observations are not registration or command witnesses.
        val swarms: Map<Long, SwarmHealthFacts> = emptyMap(),
        val uploadedBytes: Map<Long, Long> = emptyMap()
    ) {
        override fun toString() = "BiglyBT snapshot (redacted)"
    }

    data class Job(
        /** Exact displayed WebUI value. XMWebUI does not identify this as a complete v1 or v2 identity. */
        val reportedHash: String,
        /** An ephemeral inventory identifier, never a portable job key. */
        val nativeId: Long,
        val name: String,
        val reportedDirectory: String?,
        val reportedStatus: Int,
        val metadataKnown: Boolean,
        val totalBytes: Long?,
        val selectedBytes: Long?,
        val selectedCompletedBytes: Long?,
        val downloadBytesPerSecond: Long?,
        val uploadBytesPerSecond: Long?,
        /** Present only when the projected native list has one contiguous rank per job. */
        val queuePosition: Int? = null,
        val catalogIdentity: TorrentIdentity? = null,
        val registeredAt: Long? = null,
        val hasError: Boolean? = null,
        val nativeState: Int? = null,
        val forced: Boolean? = null,
        val ruleHosts: List<String>? = null,
        val sequential: Boolean? = null,
        val bothRateLimitsOff: Boolean = false,
        /** Group-relative rank only. Never a global order, Add or removal witness. */
        val splitPosition: Int? = null
    ) {
        override fun toString() = "BiglyBT job (redacted)"
    }

    data class PeerActivity(val connected: Int, val incoming: Int, val sending: Int, val receiving: Int, val utp: Int)

    data class FileFact(val path: String, val sizeBytes: Long, val completedBytes: Long, val wanted: Boolean,
        val priority: ClientFilePriority? = null) {
        override fun toString() = "BiglyBT file (redacted)"
    }

    /** File identities and priorities must agree. Completed counters can advance while both reads are current. */
    private fun List<FileFact>.sameFileSelection(other: List<FileFact>): Boolean =
        size == other.size && indices.all { index ->
            val file = this[index]
            val compared = other[index]
            file.path == compared.path && file.sizeBytes == compared.sizeBytes &&
                file.wanted == compared.wanted && file.priority == compared.priority
        }

    private class Session(val authorization: String, val csrf: String) {
        val instance = MessageDigest.getInstance("SHA-256").digest(csrf.toByteArray()).toHexString()
    }

    class QueueReview internal constructor(
        internal val binding: Any, internal val instance: String, val roster: BiglyBtQueueRoster
    )
    private val queueBinding = Any()

    private suspend fun authenticate(): Session {
        if (credentials.password.isEmpty()) throw SignInProblem(tr("rpc.bigly_bt_rpc.biglybt_needs_an_authenticated_webui_account",
            "BiglyBT needs an authenticated WebUI account"))
        val sessionRequest = accessor("session-get", SESSION_FIELDS, tag = SESSION_TAG)
        val anonymous = exchange(sessionRequest)
        if (anonymous.status != 401) throw SignInProblem(tr("rpc.bigly_bt_rpc.biglybt_webui_did_not_require_authentication",
            "BiglyBT WebUI did not require authentication"))
        val authorization = HttpRpcAuthorization.fromChallenge(
            anonymous.header("WWW-Authenticate"), credentials, "POST", endpoint.rawPath
        )
        val challenge = exchange(sessionRequest, authorization)
        if (challenge.status == 401) throw RpcHttpStatusException(401)
        if (challenge.status != 409) throw IOException(tr("rpc.bigly_bt_rpc.biglybt_webui_did_not_issue_a_session",
            "BiglyBT WebUI did not issue a session challenge"))
        val csrf = challenge.header("X-Transmission-Session-Id").singleOrNull()
            ?.takeIf { token -> token.length in 1..256 && token.all { it.code in 33..126 && it !in ":\\" } }
            ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_webui_session_challenge", "Invalid BiglyBT WebUI session challenge"))

        val session = arguments(exchange(sessionRequest, authorization, csrf), SESSION_TAG)
        val engineVersion = session.opt("biglybt-version")
        val webUiVersion = session.opt("version")
        if (engineVersion != ENGINE_VERSION || webUiVersion != WEBUI_VERSION ||
            session.exactFileInteger("rpc-version") != 17L || session.exactFileInteger("az-rpc-version") != 8L) {
            throw IOException(tr("rpc.bigly_bt_rpc.unqualified_biglybt_or_xmwebui_version", "Unqualified BiglyBT or XMWebUI version"))
        }
        return Session(authorization, csrf)
    }

    suspend fun inspect(): Snapshot = withContext(Dispatchers.IO) {
        inventory(authenticate(), INVENTORY_TAG, false)
    }

    /** Every job with its error state, private and unfinished-metadata ones included. No magnet link is requested. */
    suspend fun monitor(): Snapshot = withContext(Dispatchers.IO) {
        inventory(authenticate(), INVENTORY_TAG, false, errors = true)
    }

    /** BiglyBT's own payload counters, which it keeps across restarts. Null when it does not report both. */
    suspend fun trafficTotals(): ClientTrafficTotals? = withContext(Dispatchers.IO) {
        val session = authenticate()
        val stats = arguments(exchange(accessor("session-stats", listOf("cumulative-stats"), TRAFFIC_TAG),
            session.authorization, session.csrf), TRAFFIC_TAG).optJSONObject("cumulative-stats")
        val down = stats?.nonnegative("downloadedBytes")
        val up = stats?.nonnegative("uploadedBytes")
        if (down == null || up == null) null else ClientTrafficTotals(down, up, ClientTrafficTotals.Scope.ALL_TIME)
    }

    /**
     * O209: which of [hashes] BiglyBT's own magnet shows to be a job's only identity. Private jobs count too, since only the
     * hash is kept; the magnets, which carry trackers, are not.
     */
    suspend fun provenV1(hashes: List<String>): Set<String> = withContext(Dispatchers.IO) {
        val session = authenticate()
        val rows = arguments(exchange(accessor("torrent-get", listOf("hashString", "metadataPercentComplete", "magnetLink"), IDENTITY_TAG),
            session.authorization, session.csrf), IDENTITY_TAG).opt("torrents") as? JSONArray
            ?: throw IOException(tr("rpc.bigly_bt_rpc.incomplete_biglybt_inventory", "Incomplete BiglyBT inventory"))
        if (rows.length() > MAX_ROWS) throw IOException(tr("rpc.bigly_bt_rpc.biglybt_inventory_exceeds_the_inspection_limit",
            "BiglyBT inventory exceeds the inspection limit"))
        (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_inventory_row",
                "Invalid BiglyBT inventory row"))
            val hash = (row.opt("hashString") as? String)?.takeIf(REPORTED_HASH::matches) ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_reported_hash",
                "Invalid BiglyBT reported hash"))
            if (exactWireDecimal(row.opt("metadataPercentComplete"))?.compareTo(java.math.BigDecimal.ONE) != 0) null
            else try { publicV1(hash, row.opt("magnetLink")).v1 } catch (_: IOException) { null }
        }.toSet().intersect(hashes.toSet())
    }

    /** An inspection alone does not authorize even a read-only catalog. Do not retain magnet links. */
    suspend fun transfers(): Snapshot = withContext(Dispatchers.IO) {
        transfers(authenticate())
    }

    private suspend fun transfers(session: Session): Snapshot {
        val first = inventory(session, 21L, true)
        val last = inventory(session, 22L, true)
        fun keys(snapshot: Snapshot) = snapshot.jobs.associateBy { it.nativeId }.mapValues { (_, job) ->
            job.copy(downloadBytesPerSecond = null, uploadBytesPerSecond = null, selectedCompletedBytes = null)
        }
        if (keys(first) != keys(last)) throw IOException(tr("rpc.bigly_bt_rpc.biglybt_registrations_changed_during_review",
            "BiglyBT registrations changed during review"))
        return last.copy(instance = session.instance)
    }

    private suspend fun inventory(session: Session, tag: Long, catalog: Boolean, errors: Boolean = catalog): Snapshot {
        val fields = if (catalog) INVENTORY_FIELDS + listOf("magnetLink", "addedDate", "error", "isPrivate", "isForced", "sequential",
            "speedLimitDownload", "speedLimitUpload", "peersConnected", "seeders", "leechers", "uploadedEver")
            else if (errors) INVENTORY_FIELDS + "error" else INVENTORY_FIELDS
        val inventory = arguments(exchange(accessor("torrent-get", fields, tag = tag),
            session.authorization, session.csrf), tag)
        val rows = inventory.opt("torrents") as? JSONArray ?: throw IOException(tr("rpc.bigly_bt_rpc.incomplete_biglybt_inventory",
            "Incomplete BiglyBT inventory"))
        if (rows.length() > MAX_ROWS) throw IOException(tr("rpc.bigly_bt_rpc.biglybt_inventory_exceeds_the_inspection_limit",
            "BiglyBT inventory exceeds the inspection limit"))
        val hashes = HashSet<String>()
        val ids = HashSet<Long>()
        val jobs = List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_inventory_row",
                "Invalid BiglyBT inventory row"))
            val hash = (row.opt("hashString") as? String)?.takeIf(REPORTED_HASH::matches)
                ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_reported_hash", "Invalid BiglyBT reported hash"))
            val id = row.exactFileInteger("id")?.takeIf { it > 0 }
                ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_inventory_identifier", "Invalid BiglyBT inventory identifier"))
            if (!hashes.add(hash.lowercase()) || !ids.add(id))
                throw IOException(tr("rpc.bigly_bt_rpc.ambiguous_biglybt_inventory_identity", "Ambiguous BiglyBT inventory identity"))
            val metadata = exactWireDecimal(row.opt("metadataPercentComplete"))
                ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_metadata_status_was_unavailable",
                    "BiglyBT metadata status was unavailable"))
            if (metadata.signum() < 0 || metadata > java.math.BigDecimal.ONE)
                throw IOException(tr("common.invalid_biglybt_metadata_state", "Invalid BiglyBT metadata state"))
            val known = metadata.compareTo(java.math.BigDecimal.ONE) == 0
            val total = row.nonnegative("totalSize").takeIf { known }
            val selected = row.nonnegative("sizeWhenDone").takeIf { known }
            val remaining = row.nonnegative("leftUntilDone").takeIf { known }
            if (known && (total == null || selected == null || remaining == null ||
                    selected > total || remaining > selected))
                throw IOException(tr("rpc.bigly_bt_rpc.inconsistent_biglybt_byte_counts", "Inconsistent BiglyBT byte counts"))
            val identity = if (catalog) {
                if (!known || row.opt("isPrivate") != false || total == null || total <= 0L)
                    throw IOException(tr("rpc.bigly_bt_rpc.biglybt_needs_public_complete_metadata",
                        "BiglyBT needs public, complete metadata"))
                publicV1(hash, row.opt("magnetLink"))
            } else null
            Job(
                catalogIdentity = identity,
                ruleHosts = identity?.let { ReportedRuleHosts.bigly(row.getString("magnetLink")) },
                nativeState = if (catalog) row.exactFileInteger("status.biglybt")?.takeIf { it in 0..255 }?.toInt() else null,
                // XMWebUI 1.3.3 clears BOTH rates during unrelated torrent-set edits.
                // Read native bytes/s, since the Transmission-compatible fields round.
                bothRateLimitsOff = catalog && row.exactFileInteger("speedLimitDownload") == 0L &&
                    row.exactFileInteger("speedLimitUpload") == 0L,
                sequential = if (catalog) row.opt("sequential") as? Boolean else null,
                forced = if (catalog) row.opt("isForced") as? Boolean else null,
                registeredAt = if (catalog) row.exactFileInteger("addedDate")?.takeIf { it in 1..Long.MAX_VALUE / 1000 }
                    ?: throw IOException(tr("rpc.bigly_bt_rpc.no_biglybt_registration_time", "No BiglyBT registration time")) else null,
                hasError = if (errors) row.exactFileInteger("error")?.takeIf { it in 0..3 }?.let { it != 0L }
                    ?: throw IOException(tr("rpc.bigly_bt_rpc.unknown_biglybt_error_status", "Unknown BiglyBT error status")) else null,
                reportedHash = hash,
                nativeId = id,
                name = row.text("name", 2048) ?: throw IOException(tr("rpc.bigly_bt_rpc.missing_biglybt_job_name",
                    "Missing BiglyBT job name")),
                reportedDirectory = if (known) row.text("downloadDir", 4096) else null,
                reportedStatus = row.exactFileInteger("status")?.takeIf { it in 0..6 }?.toInt()
                    ?: throw IOException(tr("rpc.bigly_bt_rpc.unrecognized_biglybt_status", "Unrecognized BiglyBT status")),
                metadataKnown = known,
                totalBytes = total,
                selectedBytes = selected,
                selectedCompletedBytes = if (selected != null && remaining != null) selected - remaining else null,
                downloadBytesPerSecond = row.nonnegative("rateDownload"),
                uploadBytesPerSecond = row.nonnegative("rateUpload"),
                queuePosition = row.exactFileInteger("queuePosition")?.takeIf { it in 1..rows.length().toLong() }?.toInt()
            )
        }
        val swarms = buildMap {
            jobs.forEachIndexed { index, job ->
                if (job.reportedStatus == 4 && job.nativeState == 50) {
                    connectedPeers(rows.getJSONObject(index))?.let { put(job.nativeId, it) }
                }
            }
        }
        val uploaded = buildMap {
            if (catalog) jobs.forEachIndexed { index, job ->
                rows.getJSONObject(index).nonnegative("uploadedEver")?.let { put(job.nativeId, it) }
            }
        }
        val completeQueue = jobs.mapNotNull(Job::queuePosition).sorted() == (1..jobs.size).toList()
        if (completeQueue) return Snapshot(ENGINE_VERSION, WEBUI_VERSION, jobs, swarms = swarms, uploadedBytes = uploaded)
        val split = catalog && hasSeparateBiglyQueues(jobs)
        return Snapshot(ENGINE_VERSION, WEBUI_VERSION, jobs.map {
            it.copy(queuePosition = null, splitPosition = if (split) it.queuePosition else null)
        }, swarms = swarms, uploadedBytes = uploaded)
    }

    // XMWebUI 1.3.3 exposes connected counts here. Without a peer manager
    // it reports peersConnected=0 and seeders=-1, which is not evidence of zero.
    private fun connectedPeers(row: JSONObject): SwarmHealthFacts? {
        val total = SwarmHealthFacts.count(row.opt("peersConnected")) ?: return null
        val seeds = SwarmHealthFacts.count(row.opt("seeders")) ?: return null
        val others = SwarmHealthFacts.count(row.opt("leechers")) ?: return null
        if (total != seeds + others) return null
        return SwarmHealthFacts.remote("BiglyBT", total, seeds, null, null, null)
    }

    private suspend fun limits(session: Session, splitStart: Snapshot? = null): BiglyBtLimits {
        val fields = BiglyLimit.entries.map { it.key } + listOf("download-queue-enabled",
            "speed-limit-down-enabled", "speed-limit-up-enabled",
            "peer-limit-global", "peer-limit-per-torrent") + BiglyBtLimits.detailKeys
        val instance = session.instance
        suspend fun observe(tag: Long): BiglyBtLimits {
            val values = arguments(exchange(accessor("session-get", fields, tag), session.authorization, session.csrf), tag)
            val queue = BiglyBtQueueRoster.read(queueRows(session, tag + 1), splitStart)
            return BiglyBtLimits.from(queueBinding, instance, queue, values)
        }
        val first = observe(12L)
        if (first != observe(14L)) throw IOException(tr("rpc.bigly_bt_rpc.the_biglybt_queue_or_limits_changed",
            "The BiglyBT queue or limits changed"))
        return first
    }

    suspend fun limits(): BiglyBtLimits = withContext(Dispatchers.IO) { limits(authenticate()) }

    fun limitEditor(current: () -> Boolean) = ClientSettingEdit(limitFamily(current),
        record = ClientSettingRecord(TransferActionKind.CLIENT_SPEED) { queueScope })

    fun limitFamily(current: () -> Boolean): ClientSettingFamily<BiglyBtLimits, BiglyLimit, Long> =
        object : ClientSettingFamily<BiglyBtLimits, BiglyLimit, Long> {
            override val marksWrite get() = true
            override suspend fun read() = if (current()) limits() else null

            override fun representable(reviewed: BiglyBtLimits, field: BiglyLimit, target: Long) = when {
                !current() || !reviewed.belongsTo(queueBinding) -> tr("rpc.bigly_bt_rpc.reconnect_to_biglybt", "Reconnect to BiglyBT")
                target !in reviewed.available(field) -> if (field.needsStoppedQueue)
                    tr("rpc.bigly_bt_rpc.review_stopped_jobs_and_both_limits_first", "Review stopped jobs and both limits first") else tr("rpc.bigly_bt_rpc.choose_a_value_this_biglybt_can_store",
                        "Choose a value this BiglyBT can store")
                else -> null
            }

            override fun satisfies(observed: BiglyBtLimits, field: BiglyLimit, target: Long) =
                field in observed.reported && observed[field] == target

            override fun unchangedExcept(reviewed: BiglyBtLimits, observed: BiglyBtLimits, field: BiglyLimit) =
                reviewed.unchangedExcept(observed, field)

            override suspend fun write(reviewed: BiglyBtLimits, field: BiglyLimit, target: Long) =
                setOne(reviewed, field.key, field.wireValue(target), current)
        }

    /** The default folder for later additions. BiglyBT keeps its unfinished files in the same place. */
    fun folderEditor(current: () -> Boolean) = ClientSettingEdit(
        record = ClientSettingRecord(TransferActionKind.CLIENT_FILES) { queueScope }, family =
        object : ClientSettingFamily<BiglyBtLimits, Unit, String> {
            override val marksWrite get() = true
            override suspend fun read() = if (current()) limits() else null

            override fun representable(reviewed: BiglyBtLimits, field: Unit, target: String) = when {
                !current() || !reviewed.belongsTo(queueBinding) || reviewed.folder == null -> tr("rpc.bigly_bt_rpc.reconnect_to_biglybt",
                    "Reconnect to BiglyBT")
                !validFolder(target) -> tr("common.enter_an_absolute_folder_such_as_data",
                    "Enter an absolute folder such as /data/downloads")
                else -> null
            }

            override fun satisfies(observed: BiglyBtLimits, field: Unit, target: String) = observed.folder == target
            override fun unchangedExcept(reviewed: BiglyBtLimits, observed: BiglyBtLimits, field: Unit) =
                reviewed.unchangedExceptFolder(observed)

            override suspend fun write(reviewed: BiglyBtLimits, field: Unit, target: String) =
                setOne(reviewed, "download-dir", target, current)
        })

    /** Null when this version does not report all three values. */
    suspend fun peerFilter(): ClientPeerFilter? = withContext(Dispatchers.IO) {
        val session = authenticate()
        val values = arguments(exchange(accessor("session-get", listOf("blocklist-enabled", "blocklist-url", "blocklist-size"), 45L),
            session.authorization, session.csrf), 45L)
        val on = values.opt("blocklist-enabled") as? Boolean ?: return@withContext null
        val source = values.opt("blocklist-url") as? String ?: return@withContext null
        ClientPeerFilter(on, source, sourceIsFile = false, loadsAtOnce = true)
            .loaded(values.exactFileInteger("blocklist-size")?.takeIf { it >= 0 })
    }

    suspend fun setPeerFilter(key: String, value: Any, current: () -> Boolean) = withContext(Dispatchers.IO) {
        val session = authenticate()
        if (!current()) throw ClientRefusedException(tr("rpc.bigly_bt_rpc.reconnect_to_biglybt", "Reconnect to BiglyBT"))
        val request = JSONObject().put("method", "session-set").put("tag", 44L)
            .put("arguments", JSONObject().put(key, value)).toString().toByteArray(Charsets.UTF_8)
        currentCoroutineContext()[RemoteWriteOwnerFence]?.ensureCurrent()
        arguments(exchange(request, session.authorization, session.csrf), 44L)
        Unit
    }

    private suspend fun setOne(reviewed: BiglyBtLimits, key: String, value: Any, current: () -> Boolean) =
        withContext(Dispatchers.IO) {
            val session = authenticate()
            if (limits(session) != reviewed || !current()) throw ClientRefusedException(tr("rpc.bigly_bt_rpc.refresh_the_biglybt_settings",
                "Refresh the BiglyBT settings"))
            val request = JSONObject().put("method", "session-set").put("tag", 16L)
                .put("arguments", JSONObject().put(key, value)).toString().toByteArray(Charsets.UTF_8)
            RemoteWriteOwnerFence.check()
            // Only now: a job that moved during the reads above must not count as a sent change.
            currentCoroutineContext()[ClientOperationWriteBoundary]?.beforeWrite()
            arguments(exchange(request, session.authorization, session.csrf), 16L)
            Unit
        }

    suspend fun reviewQueue(): QueueReview = withContext(Dispatchers.IO) {
        val session = authenticate()
        QueueReview(queueBinding, session.instance, readQueue(session, QUEUE_TAG))
    }

    suspend fun moveInQueue(review: QueueReview, row: BiglyBtQueueRoster.Row,
        move: BiglyBtQueueMove): ClientOperationOutcome = withContext(Dispatchers.IO) {
        val hash = row.hash.lowercase(Locale.ROOT)
        if (review.binding !== queueBinding)
            return@withContext ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.review_this_authenticated_biglybt_queue_again",
                "Review this authenticated BiglyBT queue again"))
        val reviewed = review.roster
        val expected = reviewed.move(row, move)
            ?: return@withContext ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.review_a_complete_biglybt_queue_first",
                "Review a complete BiglyBT queue first"))
        val boundary = currentCoroutineContext()[ClientOperationWriteBoundary]
            ?: return@withContext ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.a_queue_move_needs_an_authorized_receipt",
                "A queue move needs an authorized receipt"))
        var dispatched = false
        try {
            val session = authenticate()
            if (session.instance != review.instance || readQueue(session, QUEUE_TAG) != reviewed)
                return@withContext ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.the_biglybt_queue_changed_review_it_again",
                    "The BiglyBT queue changed. Review it again."))
            val selected = queueRows(session, QUEUE_SELECTED_TAG, row.id)
            if (selected.length() != 1 || !reviewed.selectedMatches(selected.getJSONObject(0), row) ||
                readQueue(session, QUEUE_PREWRITE_TAG) != reviewed)
                return@withContext ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.the_selected_biglybt_registration_changed",
                    "The selected BiglyBT registration changed."))
            val request = JSONObject().put("method", move.method).put("tag", QUEUE_WRITE_TAG)
                .put("arguments", JSONObject().put("ids", JSONArray().put(row.id))).toString().toByteArray(Charsets.UTF_8)
            currentCoroutineContext().ensureActive()
            boundary.beforeWrite()
            dispatched = true
            arguments(exchange(request, session.authorization, session.csrf), QUEUE_WRITE_TAG)
            if (readQueue(session, QUEUE_READBACK_TAG) == expected) ClientOperationOutcome.Verified(hash, null)
            else ClientOperationOutcome.Pending(hash, null, tr("rpc.bigly_bt_rpc.the_biglybt_queue_did_not_match_the",
                "The BiglyBT queue did not match the requested order."))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched) ClientOperationOutcome.Uncertain(hash, tr("rpc.bigly_bt_rpc.the_biglybt_queue_order_could_not_be",
                "The BiglyBT queue order could not be verified."))
            else ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.could_not_confirm_the_reviewed_biglybt_queue",
                "Could not confirm the reviewed BiglyBT queue."))
        }
    }

    private suspend fun readQueue(session: Session, tag: Long): BiglyBtQueueRoster =
        BiglyBtQueueRoster.read(queueRows(session, tag))

    private suspend fun queueRows(session: Session, tag: Long, id: Long? = null): JSONArray {
        return arguments(exchange(accessor("torrent-get", BiglyBtQueueRoster.fields, tag, id),
            session.authorization, session.csrf), tag).optJSONArray("torrents")
            ?: throw IOException(tr("rpc.bigly_bt_rpc.could_not_read_the_complete_biglybt_queue",
                "Could not read the complete BiglyBT queue"))
    }

    /** Ephemeral row authority. No path, credentials or mutable command client leave this reader. */
    private class AddedJob(val hash: String, val id: Long, val plan: BiglyBtAddPlan, val prior: List<Job>,
        /** Every other job was stopped, so none of them may differ in anything. */
        val settled: Boolean) {
        var observed: Job? = null
        /** From then on this job runs too, so only registrations are compared. */
        @Volatile var startRequested = false
        /** A piece check changes states and progress from then on. */
        @Volatile var checkRequested = false
    }

    /** Only this ticket's acknowledged registration may satisfy later observation. */
    /** Bound to one BiglyBT session: the [reviewed] one, or without it the one that the first read here finds. */
    inner class AddClient(reviewed: String?, private val authorized: () -> Boolean) : TorrentClient {
        @Volatile private var instance: String? = reviewed

        private suspend fun authorizedSession(): Session {
            if (!authorized()) throw ClientRefusedException(tr("rpc.bigly_bt_rpc.reopen_this_biglybt_account",
                "Reopen this BiglyBT account"))
            return authenticate()
        }

        override val kind = TorrentClientKind.BIGLYBT
        @Volatile private var added: AddedJob? = null
        private val dispatched = java.util.concurrent.atomic.AtomicBoolean()

        fun ownsAttempt(hash: String) = added?.hash == hash

        private suspend fun inventoryForAdd(session: Session): Snapshot {
            val roster = transfers(session)
            if (instance == null) instance = roster.instance
            if (instance == null || instance != roster.instance) throw IOException(tr("rpc.bigly_bt_rpc.reopen_biglybt_add",
                "Reopen BiglyBT Add"))
            // Each job's folder is needed to see an overlap with the new one. Running jobs keep running.
            if (roster.jobs.any { it.reportedDirectory == null })
                throw IOException(tr("rpc.bigly_bt_rpc.biglybt_did_not_report_where_every_job", "BiglyBT did not report where every job is"))
            return roster
        }

        override suspend fun session() = withContext(Dispatchers.IO) {
            val session = authorizedSession()
            inventoryForAdd(session)
            val folder = defaultFolder(session)
            ClientSessionInfo(kind, ENGINE_VERSION, folder, setOf(ClientCapability.ADD_TORRENT_FILE,
                ClientCapability.ADD_STOPPED, ClientCapability.ADD_TO_DIRECTORY, ClientCapability.RECHECK,
                ClientCapability.START_STOP), emptySet())
        }

        /** Only a suggestion: this Add always names its folder, so a failed read must not block it. */
        private suspend fun defaultFolder(session: Session): String? = try {
            arguments(exchange(accessor("session-get", listOf("download-dir"), DEFAULT_FOLDER_TAG),
                session.authorization, session.csrf), DEFAULT_FOLDER_TAG)
                .text("download-dir", 1024)?.takeIf(BiglyBtAddPlan::usableFolder)
        } catch (cancel: CancellationException) { throw cancel }
        catch (refused: RpcHttpStatusException) { throw refused }
        catch (_: IOException) { null }

        /**
         * The folders jobs were added to. A multi-file job reports its own root inside that folder, so the
         * outer one is given only when the root carries the job's exact name. Anything unclear is left out:
         * a job's own root must never be offered as a destination.
         */
        override suspend fun transferFolders(): List<String?> = withContext(Dispatchers.IO) {
            val session = authorizedSession()
            val jobs = inventoryForAdd(session).jobs
            val rows = arguments(exchange(accessor("torrent-get", listOf("id", "wanted"), FOLDERS_TAG),
                session.authorization, session.csrf), FOLDERS_TAG).optJSONArray("torrents")
                ?: throw IOException(tr("rpc.bigly_bt_rpc.incomplete_biglybt_inventory", "Incomplete BiglyBT inventory"))
            val files = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.mapNotNull { row ->
                row.exactFileInteger("id")?.let { id -> row.optJSONArray("wanted")?.let { id to it.length() } }
            }.toMap()
            jobs.mapNotNull { job ->
                val reported = job.reportedDirectory ?: return@mapNotNull null
                val ownRoot = reported.endsWith("/" + job.name)
                val count = files[job.nativeId] ?: 0
                when {
                    count == 1 && !ownRoot -> reported
                    count > 1 && ownRoot -> reported.removeSuffix("/" + job.name)
                    else -> null
                }?.takeIf(BiglyBtAddPlan::usableFolder)
            }
        }

        private fun unchanged(rows: List<Job>) = rows.sortedBy { it.nativeId }.map {
            it.copy(downloadBytesPerSecond = null, uploadBytesPerSecond = null)
        }

        /** The new job itself. Only its place can move, and only while other jobs run. */
        private fun placed(row: Job, settled: Boolean) = unchanged(listOf(row)).single().let {
            if (settled) it else it.copy(queuePosition = null, splitPosition = null)
        }

        /**
         * What the other jobs must still be after the Add. While one of them runs, BiglyBT moves states, places and
         * progress by itself, so then only what names each registration, its files and its folder is compared.
         */
        private fun others(rows: List<Job>, settled: Boolean) = if (settled) unchanged(rows) else unchanged(rows).map {
            it.copy(reportedStatus = 0, nativeState = null, hasError = null, forced = null, queuePosition = null,
                splitPosition = null, selectedCompletedBytes = null, ruleHosts = null)
        }

        override suspend fun torrent(hash: String): ClientTorrent? = withContext(Dispatchers.IO) {
            val session = authorizedSession()
            val roster = inventoryForAdd(session)
            val row = roster.jobs.singleOrNull { it.catalogIdentity?.v1 == hash }
            val sent = added
            if (dispatched.get() && sent == null) throw IOException(tr("rpc.bigly_bt_rpc.no_biglybt_registration_receipt",
                "No BiglyBT registration receipt"))
            if (row == null) return@withContext null
            if (sent != null) {
                val plan = sent.plan
                if (hash != sent.hash || row.nativeId != sent.id ||
                    row.name != plan.name || row.reportedDirectory != plan.reportedFolder ||
                    row.totalBytes != plan.size || row.selectedBytes != plan.size ||
                    sent.settled && !sent.startRequested && !sent.checkRequested && unchanged(roster.jobs.filterNot { it === row }) != unchanged(sent.prior) ||
                    others(roster.jobs.filterNot { it === row }, false) != others(sent.prior, false))
                    throw IOException(tr("rpc.bigly_bt_rpc.biglybt_registration_or_queue_changed", "BiglyBT registration or queue changed"))
                // The files and the stopped state were confirmed before the check or Start; from then on progress moves.
                if (sent.startRequested || sent.checkRequested) return@withContext row.reported(hash, plan.parent)
                synchronized(sent) {
                    if (sent.observed == null) sent.observed = row
                    if (placed(requireNotNull(sent.observed), sent.settled) != placed(row, sent.settled))
                        throw IOException(tr("rpc.bigly_bt_rpc.biglybt_registration_changed", "BiglyBT registration changed"))
                }
                val files = fileFacts(session, row, FILES_TAG, priorities = true)
                if (files.size != plan.files.size || files.indices.any { index ->
                        val expected = plan.files[index]
                        val actual = files[index]
                        actual.path != expected.path || actual.sizeBytes != expected.sizeBytes ||
                            !actual.wanted || actual.priority != ClientFilePriority.NORMAL
                    } || inventoryForAdd(session).jobs.let { now ->
                        others(now, sent.settled) != others(roster.jobs, sent.settled) ||
                            now.singleOrNull { it.nativeId == row.nativeId }?.let { placed(it, sent.settled) } != placed(row, sent.settled) })
                    throw IOException(tr("rpc.bigly_bt_rpc.biglybt_did_not_confirm_the_reviewed_files",
                        "BiglyBT did not confirm the reviewed files"))
            }
            // Multi-file XMWebUI downloadDir includes the exact root name. Return the
            // reviewed parent only after the plugin's full path and file list match.
            row.reported(hash, sent?.plan?.parent)
        }

        private fun Job.reported(hash: String, parent: String?) = ClientTorrent(hash, name, lifecycleState, totalBytes,
            selectedCompletedBytes, downloadBytesPerSecond, uploadBytesPerSecond, parent ?: reportedDirectory)

        override suspend fun add(request: ClientAddRequest) = withContext(Dispatchers.IO) {
            val file = request.source as? ClientAddSource.TorrentFile ?: unsupported()
            if (request.startNow || request.hasFileChoices) unsupported()
            val plan = BiglyBtAddPlan.review(file, request.directory) ?: unsupported()
            val session = authorizedSession()
            val prior = inventoryForAdd(session).jobs
            if (prior.size >= MAX_ROWS || prior.any { it.catalogIdentity?.v1 == file.infoHash ||
                    it.name.equals(plan.name, true) || plan.overlaps(requireNotNull(it.reportedDirectory)) })
                throw ClientRefusedException(tr("rpc.bigly_bt_rpc.biglybt_already_has_this_name_destination_or",
                    "BiglyBT already has this name, destination or transfer, or the queue is full"))
            val args = JSONObject().put("paused", true).put("download-dir", plan.parent)
                .put("metainfo", Base64.getEncoder().encodeToString(file.bytes))
            val body = JSONObject().put("method", "torrent-add").put("tag", 31L)
                .put("arguments", args).toString().toByteArray(Charsets.UTF_8)
            currentCoroutineContext().ensureActive()
            RemoteWriteOwnerFence.check()
            if (!authorized() || !dispatched.compareAndSet(false, true)) unsupported()
            val result = arguments(exchange(body, session.authorization, session.csrf), 31L)
            val receipt = result.optJSONObject("torrent-added") ?: throw IOException(tr("rpc.bigly_bt_rpc.missing_biglybt_add_receipt",
                "Missing BiglyBT Add receipt"))
            val id = receipt.exactFileInteger("id") ?: throw IOException(tr("rpc.bigly_bt_rpc.missing_biglybt_registration",
                "Missing BiglyBT registration"))
            if (result.has("torrent-duplicate") || id <= 0 || prior.any { it.nativeId == id } ||
                receipt.opt("name") != plan.name || receipt.text("hashString", 40)?.lowercase() != file.infoHash)
                throw IOException(tr("rpc.bigly_bt_rpc.ambiguous_biglybt_registration", "Ambiguous BiglyBT registration"))
            val settled = prior.all { it.lifecycleState == ClientRunState.STOPPED && it.forced == false && it.queuePosition != null }
            added = AddedJob(file.infoHash, id, plan, prior, settled)
        }

        private fun unsupported(): Nothing = throw ClientRefusedException(tr("rpc.bigly_bt_rpc.review_a_new_stopped_biglybt_document_and",
            "Review a new stopped BiglyBT document and folder"))
        override suspend fun torrents(): List<ClientTorrent> = unsupported()
        override suspend fun files(hash: String): List<ClientFile> = unsupported()
        override fun startsAfterStoppedAdd(source: ClientAddSource) = true

        /** Starts only the job this Add registered and confirmed. BiglyBT runs it, or lets it wait behind its own limits. */
        override suspend fun setStarted(hash: String, started: Boolean) {
            val sent = added?.takeIf { it.hash == hash && it.observed != null && !it.startRequested }
            if (!started || sent == null || !authorized()) unsupported()
            val fresh = this@BiglyBtRpc.transfers()
            val row = fresh.jobs.singleOrNull { it.nativeId == sent.id && it.catalogIdentity?.v1 == hash }
            if (fresh.instance != instance || row?.lifecycleState != ClientRunState.STOPPED || !fresh.permitsRunControl(row)) unsupported()
            sent.startRequested = true
            // The shared workflow already crossed the write boundary for this one request.
            withContext(ClientOperationWriteBoundary {}) { Reports(fresh).change(row, start = true) }
        }
        override suspend fun remove(hash: String, deleteData: Boolean): Unit = unsupported()
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = unsupported()
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = unsupported()

        /** The inventory this Add works from holds public torrents only. */
        override suspend fun privateTorrent(hash: String): Boolean? = if (torrent(hash) != null) false else null
        override suspend fun peerPort(): Long? = Reports(this@BiglyBtRpc.transfers()).peerPort()

        /** Checks files that were already in the folder of the job this Add registered. */
        override suspend fun recheck(hash: String) {
            val sent = added?.takeIf { it.hash == hash && it.observed != null && !it.startRequested && !it.checkRequested }
            if (sent == null || !authorized()) unsupported()
            val fresh = this@BiglyBtRpc.transfers()
            val row = fresh.jobs.singleOrNull { it.nativeId == sent.id && it.catalogIdentity?.v1 == hash }
            if (fresh.instance != instance || row?.notRunning != true) unsupported()
            sent.checkRequested = true
            withContext(ClientOperationWriteBoundary {}) { Reports(fresh).recheck(row) }
        }
    }

    inner class Reports(val snapshot: Snapshot) {
        /** The same registration in a later read of the same client session, or null when anything identifying it changed. */
        fun sameJobIn(later: Reports, hash: String): Job? {
            if (snapshot.instance == null || later.snapshot.instance != snapshot.instance) return null
            val before = snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash } ?: return null
            return later.snapshot.jobs.singleOrNull { it.nativeId == before.nativeId }?.takeIf {
                it.catalogIdentity == before.catalogIdentity && it.registeredAt == before.registeredAt &&
                    it.name == before.name && it.reportedDirectory == before.reportedDirectory
            }
        }

        val queueScope get() = this@BiglyBtRpc.queueScope
        suspend fun reviewQueue(): QueueReview = this@BiglyBtRpc.reviewQueue()
        suspend fun moveInQueue(review: QueueReview, row: BiglyBtQueueRoster.Row, move: BiglyBtQueueMove) =
            this@BiglyBtRpc.moveInQueue(review, row, move)

        private fun exact(row: Job): Job {
            require(row.catalogIdentity != null && snapshot.jobs.any { it === row })
            return row
        }
        suspend fun peers(row: Job): PeerActivity = withContext(Dispatchers.IO) {
            val session = authenticate()
            fun active(job: Job?) = job?.lifecycleState in setOf(ClientRunState.DOWNLOADING, ClientRunState.SEEDING)
            require(active(exact(row)) && active(confirm(session, row)))
            val response = selectedRow(session, row, 39L,
                SELECTED_FIELDS + listOf("peers", "peersConnected", "seeders", "leechers"))
            val peers = requireNotNull(response.optJSONArray("peers"))
            require(peers.length() <= 4096 && connectedPeers(response) != null &&
                response.exactFileInteger("peersConnected") == peers.length().toLong())
            val totals = IntArray(PEER_FLAGS.size)
            for (i in 0 until peers.length()) {
                val peer = peers.getJSONObject(i)
                require(peer.length() == PEER_FLAGS.size)
                PEER_FLAGS.forEachIndexed { index, flag ->
                    val value = peer.opt(flag)
                    require(value is Boolean)
                    if (value) totals[index]++
                }
            }
            require(active(confirm(session, row)))
            PeerActivity(peers.length(), totals[0], totals[1], totals[2], totals[3])
        }

        suspend fun files(row: Job) = inspectFiles(exact(row))
        suspend fun pieces(row: Job) = inspectPieces(exact(row))
        private suspend fun confirm(session: Session, reviewed: Job, allowRemoval: Boolean = false,
            selectionMayChange: Boolean = false): Job? {
            exact(reviewed)
            if (!snapshot.settled(reviewed)) {
                // Other jobs run, so their states and places move by themselves. This registration must be the same one.
                val now = sameRegistration(session, reviewed)
                if (now == null && allowRemoval && snapshot.permitsRemoval(reviewed)) return null
                if (now == null || now.forced != reviewed.forced || now.bothRateLimitsOff != reviewed.bothRateLimitsOff ||
                    now.sequential != reviewed.sequential || !selectionMayChange && now.selectedBytes != reviewed.selectedBytes)
                    throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_registration", "Changed BiglyBT registration"))
                return now.copy(queuePosition = reviewed.queuePosition, splitPosition = reviewed.splitPosition)
            }
            val fresh = transfers(session)
            val rows = fresh.jobs.associateBy(Job::nativeId)
            if (fresh.instance == null || fresh.instance != snapshot.instance)
                throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_session", "Changed BiglyBT session"))
            if (allowRemoval && reviewed.nativeId !in rows && snapshot.permitsRemoval(reviewed)) {
                // Both inventory reads must have agreed. Only the approved absence can compact ranks.
                val survivors = snapshot.jobs.filterNot { it === reviewed }
                if (rows.size == survivors.size && survivors.all { old ->
                        // Two queues have no one order. The groups can also become one queue without the removed job.
                        if (old.queuePosition == null || reviewed.queuePosition == null) return@all rows[old.nativeId]
                            ?.copy(queuePosition = null, splitPosition = null) == old.copy(queuePosition = null, splitPosition = null)
                        val position = requireNotNull(old.queuePosition)
                        val rank = if (position > requireNotNull(reviewed.queuePosition)) position - 1 else position
                        rows[old.nativeId] == old.copy(queuePosition = rank)
                    }) return null
                throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_bystanders", "Changed BiglyBT bystanders"))
            }
            if (rows.size != snapshot.jobs.size) throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_roster", "Changed BiglyBT roster"))
            for (before in snapshot.jobs) {
                val now = rows[before.nativeId] ?: throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_roster", "Changed BiglyBT roster"))
                val expected = if (before === reviewed) before.copy(
                    reportedStatus = now.reportedStatus, nativeState = now.nativeState,
                    hasError = if (snapshot.permitsRestart(before)) now.hasError else before.hasError,
                    selectedCompletedBytes = now.selectedCompletedBytes,
                    selectedBytes = if (selectionMayChange) now.selectedBytes else before.selectedBytes) else before
                if (now != expected.copy(downloadBytesPerSecond = now.downloadBytesPerSecond,
                        uploadBytesPerSecond = now.uploadBytesPerSecond))
                    throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_registration", "Changed BiglyBT registration"))
            }
            return rows.getValue(reviewed.nativeId)
        }

        /** Selected public snapshot only. Do not retain tracker URLs in the inventory or copy adapter. */
        suspend fun snapshotMagnet(row: Job): ClientAddSource.Magnet = withContext(Dispatchers.IO) {
            val hash = requireNotNull(exact(row).catalogIdentity?.v1)
            val session = authenticate()
            require(confirm(session, row) != null)
            val link = selectedRow(session, row, 26L, SELECTED_FIELDS).getString("magnetLink")
            require(selectedRow(session, row, 27L, SELECTED_FIELDS).getString("magnetLink") == link)
            require(confirm(session, row) != null)
            ClientAddSource.Magnet(link).also { require(it.infoHash == hash) }
        }

        suspend fun refresh(row: Job) = requireNotNull(refreshOrAbsent(row))

        /**
         * The same registration, whatever it and the other jobs are doing now, or null when it is gone. Enough for requests
         * that change no queue place. Its place, state, sizes left and tracker hosts can differ from the snapshot.
         */
        private suspend fun sameRegistration(session: Session, row: Job): Job? {
            exact(row)
            val fresh = transfers(session)
            if (fresh.instance == null || fresh.instance != snapshot.instance) throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_session",
                "Changed BiglyBT session"))
            val now = fresh.jobs.singleOrNull { it.nativeId == row.nativeId } ?: return null
            if (now.catalogIdentity != row.catalogIdentity || now.registeredAt != row.registeredAt || now.name != row.name ||
                now.reportedDirectory != row.reportedDirectory || now.totalBytes != row.totalBytes)
                throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_registration", "Changed BiglyBT registration"))
            return now
        }

        suspend fun observe(row: Job): Job? = withContext(Dispatchers.IO) { sameRegistration(authenticate(), row) }

        /** One request for this registration alone, after a fresh read that [ready] accepts. */
        private suspend fun ask(row: Job, method: String, tag: Long, more: JSONObject = JSONObject(), ready: (Job) -> Boolean) =
            withContext(Dispatchers.IO) {
                val session = try {
                    authenticate().also { if (sameRegistration(it, row)?.let(ready) != true) throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_job",
                        "Changed BiglyBT job")) }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { throw ClientRefusedException(tr("rpc.bigly_bt_rpc.refresh_the_biglybt_transfer",
                    "Refresh the BiglyBT transfer")) }
                val request = JSONObject().put("method", method).put("tag", tag)
                    .put("arguments", more.put("ids", JSONArray().put(row.nativeId))).toString().toByteArray(Charsets.UTF_8)
                currentCoroutineContext().ensureActive()
                currentCoroutineContext()[RemoteWriteOwnerFence]?.ensureCurrent()
                arguments(exchange(request, session.authorization, session.csrf), tag)
                Unit
            }

        /** BiglyBT keeps its own shortest time between two announces, so it can wait before it asks. */
        suspend fun reannounce(row: Job) = ask(row, "torrent-reannounce", 40L) { it.lifecycleState.started == true }

        /** Checking a running job would stop it and leave it stopped, so only a job that is not running is checked. */
        suspend fun recheck(row: Job) = ask(row, "torrent-verify", 41L) { it.notRunning }

        suspend fun addTracker(row: Job, address: String) =
            ask(row, "torrent-set", 42L, JSONObject().put("trackerAdd", JSONArray().put(address))) { it.bothRateLimitsOff }

        /** Reports DHT, local discovery and web seeds as trackers too. Only real tracker addresses are kept. */
        suspend fun sources(row: Job, kind: ClientSourceKind): List<ClientSource> = withContext(Dispatchers.IO) {
            val session = authenticate()
            requireNotNull(sameRegistration(session, row))
            val reply = selectedRow(session, row, 43L, SELECTED_FIELDS + listOf("trackers", "webseeds"))
            val seeds = ClientSourceText.rows(requireNotNull(reply.optJSONArray("webseeds"))) { (it as String).takeIf(String::isNotBlank) }
            if (kind == ClientSourceKind.WEB_SEED) return@withContext seeds.map { ClientSource(it) }
            ClientSourceText.rows(requireNotNull(reply.optJSONArray("trackers"))) { entry ->
                (entry as JSONObject).getString("announce").takeIf { TRACKER_ADDRESS.containsMatchIn(it) && it !in seeds }
            }.distinct().map { ClientSource(it) }
        }

        /**
         * The plugin always says it has announced and has no field for a failure, so a tracker counts as failing only when
         * BiglyBT asked it for a running job and it neither works nor gave a peer count.
         */
        suspend fun trackerStatus(row: Job): TrackerFacts = withContext(Dispatchers.IO) {
            val session = authenticate()
            val running = requireNotNull(sameRegistration(session, row)).lifecycleState.started == true
            val reply = selectedRow(session, row, 44L, SELECTED_FIELDS + listOf("trackerStats", "webseeds"))
            val seeds = ClientSourceText.rows(requireNotNull(reply.optJSONArray("webseeds"))) { it as String }
            val builder = RemoteTrackerStatus.Builder()
            ClientSourceText.rows(requireNotNull(reply.optJSONArray("trackerStats"))) { it as JSONObject }
                .filter { entry -> entry.getString("announce").let { TRACKER_ADDRESS.containsMatchIn(it) && it !in seeds } }
                .distinctBy { it.getString("announce") }.forEach { entry ->
                    val state = requireNotNull(entry.exactFileInteger("announceState"))
                    val peers = requireNotNull(entry.exactFileInteger("lastAnnouncePeerCount"))
                    val asked = requireNotNull(entry.exactFileInteger("lastAnnounceTime")) > 0
                    builder.tracker(when {
                        state == 3L -> RemoteTrackerStatus.Outcome.UPDATING
                        peers >= 0 || state == 1L -> RemoteTrackerStatus.Outcome.WORKING
                        running && asked && state == 0L -> RemoteTrackerStatus.Outcome.FAILING
                        else -> RemoteTrackerStatus.Outcome.NOT_CONTACTED
                    })
                }
            builder.build()
        }

        suspend fun connectedPeers(row: Job): Int = withContext(Dispatchers.IO) {
            val session = authenticate()
            requireNotNull(sameRegistration(session, row))
            val count = selectedRow(session, row, 45L, SELECTED_FIELDS + "peersConnected").exactFileInteger("peersConnected")
            requireNotNull(count?.takeIf { it in 0..Int.MAX_VALUE }).toInt()
        }

        suspend fun peerOrigins(row: Job): io.github.gamesbyian.chunks.model.PeerOrigins = withContext(Dispatchers.IO) {
            val session = authenticate()
            requireNotNull(sameRegistration(session, row))
            transmissionPeerOrigins(selectedRow(session, row, 47L, SELECTED_FIELDS + listOf("peersFrom", "haveValid", "haveUnchecked")))
        }

        /** The files of a job in any state. Nothing here permits a change. */
        suspend fun reportedFiles(row: Job): List<ClientFile> = withContext(Dispatchers.IO) {
            val session = authenticate()
            requireNotNull(sameRegistration(session, row))
            val first = fileFacts(session, row, FILES_TAG, priorities = true)
            val latest = fileFacts(session, row, FILES_READBACK_TAG, priorities = true)
            require(first.sameFileSelection(latest))
            latest.mapIndexed { index, fact ->
                ClientFile(index, fact.path, fact.sizeBytes, fact.completedBytes,
                    if (fact.wanted) requireNotNull(fact.priority) else ClientFilePriority.SKIP)
            }
        }

        /** The same registration under whatever name and folder it has now, in a fresh inventory, or null when it is gone. */
        suspend fun current(row: Job): Pair<Reports, Job>? = withContext(Dispatchers.IO) {
            exact(row)
            val fresh = transfers(authenticate())
            if (fresh.instance == null || fresh.instance != snapshot.instance) throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_session",
                "Changed BiglyBT session"))
            val now = fresh.jobs.singleOrNull { it.nativeId == row.nativeId } ?: return@withContext null
            if (now.catalogIdentity != row.catalogIdentity || now.registeredAt != row.registeredAt || now.totalBytes != row.totalBytes)
                throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_registration", "Changed BiglyBT registration"))
            Reports(fresh) to now
        }

        /** The files of another job, read once, to compare its paths with a job that is about to be renamed. */
        suspend fun paths(row: Job): List<ClientFile> = withContext(Dispatchers.IO) {
            fileFacts(authenticate(), exact(row), FILES_TAG).mapIndexed { index, fact ->
                ClientFile(index, fact.path, fact.sizeBytes, fact.completedBytes,
                    if (fact.wanted) ClientFilePriority.NORMAL else ClientFilePriority.SKIP)
            }
        }

        /** BiglyBT answers "success" even when it refused, for example because a file already has [name]. */
        suspend fun renameFile(row: Job, index: Int, name: String) = ask(row, "torrent-set", 49L, JSONObject()
            // XMWebUI clears both limits of a transfer in the same edit.
            .put("files", JSONArray().put(JSONObject().put("index", index).put("name", name)))) { it.bothRateLimitsOff }

        /** Renames the job and its folder. Never for a job of one file: BiglyBT would drop its bytes for a file with that name. */
        suspend fun renameFolder(row: Job, name: String) =
            ask(row, "torrent-rename-path", 50L, JSONObject().put("path", row.name).put("name", name)) { true }

        /** [folder] holds the files directly, except for a job of one file. The same exception applies to moving. */
        suspend fun setFolder(row: Job, folder: String, move: Boolean) =
            ask(row, "torrent-set-location", 51L, JSONObject().put("location", folder).put("move", move)) { move || it.notRunning }

        /** The fixed port peers reach BiglyBT on, or null when it picks another one at each start. */
        suspend fun peerPort(): Long? = withContext(Dispatchers.IO) {
            val session = authenticate()
            val values = arguments(exchange(accessor("session-get", listOf("peer-port", "peer-port-random-on-start"), 48L),
                session.authorization, session.csrf), 48L)
            if (session.instance != snapshot.instance || values.opt("peer-port-random-on-start") != false) null
            else values.exactFileInteger("peer-port")?.takeIf { it in 1L..65_535L }
        }

        /** Free bytes on the disk that holds this job's folder. */
        suspend fun freeSpace(row: Job): Long? = withContext(Dispatchers.IO) {
            val folder = row.reportedDirectory ?: return@withContext null
            val session = authenticate()
            requireNotNull(sameRegistration(session, row))
            val request = JSONObject().put("method", "free-space").put("tag", 46L)
                .put("arguments", JSONObject().put("path", folder)).toString().toByteArray(Charsets.UTF_8)
            val reply = arguments(exchange(request, session.authorization, session.csrf), 46L)
            if (reply.opt("path") != folder) null else reply.exactFileInteger("size-bytes")?.takeIf { it >= 0 }
        }

        suspend fun refreshOrAbsent(row: Job) = withContext(Dispatchers.IO) {
            confirm(authenticate(), row, allowRemoval = true)
        }

        suspend fun containsTransfer(hash: String): Boolean = withContext(Dispatchers.IO) {
            val exact = ClientHashes.requireHash(hash)
            val fresh = transfers(authenticate())
            require(fresh.instance != null && fresh.instance == snapshot.instance)
            fresh.jobs.any { it.catalogIdentity?.v1 == exact }
        }

        suspend fun changeSequential(row: Job, desired: Boolean): ClientOperationOutcome = withContext(Dispatchers.IO) {
            val hash = requireNotNull(exact(row).catalogIdentity?.v1)
            val context = currentCoroutineContext()
            val boundary = context[ClientOperationWriteBoundary]
            val refused = ClientOperationOutcome.Refused(hash, tr("rpc.bigly_bt_rpc.refresh_the_stopped_biglybt_queue_before_editing",
                "Refresh the stopped BiglyBT queue before editing"))
            if (boundary == null || context[RemoteWriteOwnerFence] == null ||
                !snapshot.permitsSequential(row) ||
                row.sequential != !desired) return@withContext refused

            fun matches(fresh: Snapshot, expected: Job): Boolean = if (!snapshot.settled(row))
                fresh.instance == snapshot.instance && fresh.jobs.singleOrNull { it.nativeId == row.nativeId }
                    ?.copy(queuePosition = row.queuePosition, splitPosition = row.splitPosition) == expected
            else fresh.instance == snapshot.instance && fresh.jobs.size == snapshot.jobs.size &&
                    fresh.jobs.associateBy(Job::nativeId) == snapshot.jobs.associate {
                        it.nativeId to if (it === row) expected else it
                    }

            val session = try {
                val current = authenticate()
                if (!matches(transfers(current), row)) return@withContext refused
                RemoteWriteOwnerFence.check()
                boundary.beforeWrite()
                current
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { return@withContext refused }

            try {
                val request = JSONObject().put("method", "torrent-set").put("tag", 28L)
                    .put("arguments", JSONObject().put("ids", JSONArray().put(row.nativeId))
                        .put("sequential", desired)).toString().toByteArray(Charsets.UTF_8)
                RemoteWriteOwnerFence.check()
                arguments(exchange(request, session.authorization, session.csrf), 28L)
                if (matches(transfers(authenticate()), row.copy(sequential = desired)))
                    ClientOperationOutcome.Verified(hash, null)
                else ClientOperationOutcome.Pending(hash, null, tr("rpc.bigly_bt_rpc.sequential_setting_or_stopped_queue_did_not",
                    "Sequential setting or stopped queue did not match"))
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { ClientOperationOutcome.Uncertain(hash, tr("rpc.bigly_bt_rpc.check_the_biglybt_sequential_setting",
                "Check the BiglyBT sequential setting")) }
        }

        /** Every job as it is now, for comparing files before a deletion. Nothing here can be changed. */
        fun payloadInventory(): TorrentClient = object : TorrentClient by io.github.gamesbyian.chunks.media.InventoryReadClient(
            TorrentClientKind.BIGLYBT, read = { emptyList() }) {
            private var latest: Reports? = null

            override suspend fun torrents(): List<ClientTorrent> = withContext(Dispatchers.IO) {
                val fresh = this@BiglyBtRpc.transfers(authenticate())
                if (fresh.instance == null || fresh.instance != snapshot.instance) throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_session",
                    "Changed BiglyBT session"))
                latest = Reports(fresh)
                fresh.jobs.map { ClientTorrent(requireNotNull(it.catalogIdentity?.v1), it.name, it.lifecycleState, it.totalBytes,
                    null, null, null, it.reportedDirectory) }
            }

            override suspend fun files(hash: String): List<ClientFile> = own(hash).let { (reports, job) -> reports.paths(job) }
            override suspend fun freeSpaceFor(hash: String): Long? = own(hash).let { (reports, job) -> reports.freeSpace(job) }

            private fun own(hash: String): Pair<Reports, Job> {
                val reports = latest ?: throw IOException(tr("rpc.bigly_bt_rpc.read_the_biglybt_jobs_first", "Read the BiglyBT jobs first"))
                return reports to (reports.snapshot.jobs.singleOrNull { it.catalogIdentity?.v1 == hash }
                    ?: throw IOException(tr("rpc.bigly_bt_rpc.changed_biglybt_roster", "Changed BiglyBT roster")))
            }
        }

        suspend fun removeStopped(row: Job, deleteData: Boolean = false) = withContext(Dispatchers.IO) {
            fun refuse(): Nothing = throw ClientRefusedException(tr("rpc.bigly_bt_rpc.refresh_the_stopped_biglybt_queue_before_removing",
                "Refresh the stopped BiglyBT queue before removing"))
            val context = currentCoroutineContext()
            if (context[ClientOperationWriteBoundary] == null || context[RemoteWriteOwnerFence] == null ||
                !snapshot.permitsRemoval(row)) refuse()
            val session = try {
                val fresh = authenticate()
                if (confirm(fresh, row) != row) refuse()
                fresh
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { refuse() }
            val request = JSONObject().put("method", "torrent-remove").put("tag", 27L)
                .put("arguments", JSONObject().put("ids", JSONArray().put(row.nativeId))
                    .put("delete-local-data", deleteData)).toString().toByteArray(Charsets.UTF_8)
            context.ensureActive()
            RemoteWriteOwnerFence.check()
            arguments(exchange(request, session.authorization, session.csrf), 27L)
            Unit
        }

        suspend fun change(row: Job, start: Boolean) = withContext(Dispatchers.IO) {
            fun refuse(): Nothing = throw ClientRefusedException(tr("rpc.bigly_bt_rpc.refresh_the_biglybt_transfer_and_queue",
                "Refresh the BiglyBT transfer and queue"))
            if (currentCoroutineContext()[ClientOperationWriteBoundary] == null ||
                currentCoroutineContext()[RemoteWriteOwnerFence] == null) refuse()
            val restart = snapshot.permitsRestart(row)
            // Beside running jobs BiglyBT itself decides whether a started one runs or waits.
            val beside = !snapshot.settled(row)
            if (!restart && !snapshot.permitsRunControl(row)) refuse()
            if (restart) {
                if (!start) refuse()
            } else if (row.readySeed) {
                if (start) refuse()
            } else if (row.lifecycleState.started != !start) refuse()
            val session = try {
                val fresh = authenticate()
                if (start && !beside && !limits(fresh, snapshot.takeIf { row.splitPosition != null })
                        .let { if (restart) it.admitsOne else it.permitsStart(snapshot) }) refuse()
                val now = requireNotNull(confirm(fresh, row))
                if ((if (beside) now.lifecycleState.started != row.lifecycleState.started
                        else now.lifecycleState != row.lifecycleState) ||
                    (now.selectedCompletedBytes == now.selectedBytes) != row.wholeSeed) refuse()
                fresh
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { refuse() }
            val request = JSONObject().put("method", if (start) "torrent-start" else "torrent-stop")
                .put("tag", 24L).put("arguments", JSONObject().put("ids", JSONArray().put(row.nativeId)))
                .toString().toByteArray(Charsets.UTF_8)
            currentCoroutineContext().ensureActive()
            RemoteWriteOwnerFence.check()
            arguments(exchange(request, session.authorization, session.csrf), 24L)
            Unit
        }
        /**
         * Only the reviewed stopped job's selected size may differ from the snapshot,
         * so a verified Skip can be read back. Its wanted files must account for it.
         */
        private suspend fun priorityRoster(session: Session, row: Job): List<ClientFile> {
            require(snapshot.permitsPriorities(row))
            val mixed = row.splitPosition != null
            fun same(now: Job?) = if (mixed) now == row else now != null &&
                now.copy(selectedBytes = row.selectedBytes, selectedCompletedBytes = row.selectedCompletedBytes) == row
            require(same(confirm(session, row, selectionMayChange = true)))
            val first = fileFacts(session, row, FILES_TAG, priorities = true)
            // Selected byte counts cannot reveal a skipped zero-length file.
            if (mixed) require(first.all { it.wanted })
            require(first == fileFacts(session, row, FILES_READBACK_TAG, priorities = true))
            val now = confirm(session, row, selectionMayChange = true)
            require(same(now) && requireNotNull(now).selectedBytes == first.filter { it.wanted }.sumOf { it.sizeBytes })
            return first.mapIndexed { index, fact ->
                ClientFile(index, fact.path, fact.sizeBytes, fact.completedBytes, requireNotNull(fact.priority))
            }
        }

        suspend fun priorities(row: Job) = withContext(Dispatchers.IO) { priorityRoster(authenticate(), row) }

        suspend fun prioritize(row: Job, changes: Map<Int, ClientFilePriority>, validate: (List<ClientFile>) -> Boolean) =
            withContext(Dispatchers.IO) {
                fun refuse(): Nothing = throw ClientRefusedException(tr("rpc.bigly_bt_rpc.review_the_stopped_biglybt_files_again",
                    "Review the stopped BiglyBT files again"))
                if (currentCoroutineContext()[ClientOperationWriteBoundary] == null ||
                    currentCoroutineContext()[RemoteWriteOwnerFence] == null) refuse()
                lateinit var files: List<ClientFile>
                val session = try {
                    val fresh = authenticate()
                    files = priorityRoster(fresh, row)
                    if (changes.isEmpty() || changes.keys.any { it !in files.indices } ||
                        (row.splitPosition != null && ClientFilePriority.SKIP in changes.values) ||
                        files.all { (changes[it.index] ?: it.priority) == ClientFilePriority.SKIP } ||
                        // BiglyBT can move or rename skipped files (DND subfolder or prefix).
                        // Only files without reported bytes may become skipped.
                        files.any { changes[it.index] == ClientFilePriority.SKIP &&
                            it.priority != ClientFilePriority.SKIP && it.completedBytes != 0L } ||
                        !validate(files)) refuse()
                    fresh
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { refuse() }
                // Never send files-unwanted. XMWebUI can interpret that as deleting data.
                // The Vuze files-dnd key only marks a file skipped and keeps its bytes.
                val args = JSONObject().put("ids", JSONArray().put(row.nativeId))
                val skipped = changes.filterValues { it == ClientFilePriority.SKIP }.keys.sorted()
                val included = changes.filter { (index, band) ->
                    band != ClientFilePriority.SKIP && files[index].priority == ClientFilePriority.SKIP
                }.keys.sorted()
                if (skipped.isNotEmpty()) args.put("files-dnd", JSONArray(skipped))
                if (included.isNotEmpty()) args.put("files-wanted", JSONArray(included))
                for ((band, field) in priorityFields) {
                    val indices = changes.filterValues { it == band }.keys.sorted()
                    if (indices.isNotEmpty()) args.put(field, JSONArray(indices))
                }
                val request = JSONObject().put("method", "torrent-set").put("tag", 25L)
                    .put("arguments", args).toString().toByteArray(Charsets.UTF_8)
                currentCoroutineContext().ensureActive()
                RemoteWriteOwnerFence.check()
                arguments(exchange(request, session.authorization, session.csrf), 25L)
                Unit
            }

        override fun toString() = "BiglyBT reports (redacted)"
    }

    /** A selected report can authorize only the exact complete WebUI row in this session. */
    suspend fun inspectFiles(reviewed: Job): List<FileFact> = withContext(Dispatchers.IO) {
        if (!reviewed.metadataKnown || reviewed.totalBytes == null || reviewed.reportedDirectory == null)
            throw IOException(tr("rpc.bigly_bt_rpc.biglybt_file_metadata_is_unavailable", "BiglyBT file metadata is unavailable"))
        val session = authenticate()
        val first = fileFacts(session, reviewed, FILES_TAG)
        val latest = fileFacts(session, reviewed, FILES_READBACK_TAG)
        if (!first.sameFileSelection(latest))
            throw IOException(tr("rpc.bigly_bt_rpc.the_biglybt_file_selection_changed_during_inspection",
                "The BiglyBT file selection changed during inspection"))
        latest
    }

    /** XMWebUI supplies the active disk manager's have bits. An empty value means unavailable. */
    suspend fun inspectPieces(reviewed: Job): ReportedPieceLayout = withContext(Dispatchers.IO) {
        if (!reviewed.metadataKnown || reviewed.totalBytes == null || reviewed.reportedDirectory == null)
            throw IOException(tr("rpc.bigly_bt_rpc.biglybt_piece_metadata_is_unavailable", "BiglyBT piece metadata is unavailable"))
        val session = authenticate()
        val first = pieceFacts(session, reviewed, PIECES_TAG)
        val latest = pieceFacts(session, reviewed, PIECES_READBACK_TAG)
        if (first.total != latest.total || first.nominalPieceBytes != latest.nominalPieceBytes)
            throw IOException(tr("rpc.bigly_bt_rpc.the_biglybt_piece_layout_changed_during_inspection",
                "The BiglyBT piece layout changed during inspection"))
        latest
    }

    private suspend fun pieceFacts(session: Session, reviewed: Job, tag: Long): ReportedPieceLayout {
        val row = selectedRow(session, reviewed, tag, PIECES_FIELDS)
        val count = row.exactFileInteger("pieceCount")?.takeIf { it in 1..MAX_PIECES }?.toInt()
            ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_piece_count_is_unavailable_or_exceeds",
                "BiglyBT piece count is unavailable or exceeds the inspection limit"))
        val size = row.exactFileInteger("pieceSize")?.takeIf { it > 0 }
            ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_piece_length_is_unavailable", "BiglyBT piece length is unavailable"))
        val totalBytes = reviewed.totalBytes ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_payload_length_is_unavailable",
            "BiglyBT payload length is unavailable"))
        if (totalBytes <= 0 || (totalBytes - 1) / size + 1 != count.toLong())
            throw IOException(tr("rpc.bigly_bt_rpc.the_biglybt_piece_layout_is_inconsistent", "The BiglyBT piece layout is inconsistent"))
        val encoded = row.opt("pieces") as? String ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_returned_no_piece_field",
            "BiglyBT returned no piece field"))
        if (encoded.isEmpty()) return ReportedPieceLayout.unavailable(count, size)
        val length = (count + 7) / 8
        if (encoded.length != ((length + 2) / 3) * 4) throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_piece_field_length",
            "Invalid BiglyBT piece field length"))
        val bits = try { Base64.getDecoder().decode(encoded) }
        catch (invalid: IllegalArgumentException) { throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_piece_field",
            "Invalid BiglyBT piece field"), invalid) }
        if (bits.size != length || Base64.getEncoder().encodeToString(bits) != encoded ||
            (count % 8 != 0 && (bits.last().toInt() and 255) ushr (count % 8) != 0))
            throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_piece_field_padding", "Invalid BiglyBT piece field padding"))
        // XMWebUI 1.3.3 packs piece zero in the least significant bit.
        return ReportedPieceLayout.fromLowBits(count, size, bits)
    }

    private suspend fun fileFacts(session: Session, reviewed: Job, tag: Long, priorities: Boolean = false): List<FileFact> {
        val fields = if (priorities) FILES_FIELDS + listOf("priorities", "wanted") else FILES_FIELDS
        val row = selectedRow(session, reviewed, tag, fields)
        val totalBytes = reviewed.totalBytes ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_file_length_is_unavailable",
            "BiglyBT file length is unavailable"))

        val files = row.optJSONArray("files") ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_returned_no_files",
            "BiglyBT returned no files"))
        val stats = row.optJSONArray("fileStats") ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_returned_no_file_selection",
            "BiglyBT returned no file selection"))
        if (files.length() !in 1..MAX_FILES || files.length() != stats.length())
            throw IOException(tr("rpc.bigly_bt_rpc.incomplete_biglybt_file_roster", "Incomplete BiglyBT file roster"))
        if (priorities && (row.optJSONArray("priorities")?.length() != files.length() ||
                row.optJSONArray("wanted")?.length() != files.length()))
            throw IOException(tr("rpc.bigly_bt_rpc.need_a_complete_biglybt_priority_list", "Need a complete BiglyBT priority list"))
        val filesByIndex = exactIndexedFiles(files).sortedBy { it.first }
        val statsByIndex = exactIndexedFiles(stats).sortedBy { it.first }
        val paths = HashSet<String>()
        var unaccounted = totalBytes
        val facts = filesByIndex.zip(statsByIndex) { (index, file), (_, selection) ->
            val path = file.text("name", 4096)?.takeIf { value ->
                value.none(Char::isISOControl) && paths.add(value)
            } ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_or_ambiguous_biglybt_file_path", "Invalid or ambiguous BiglyBT file path"))
            val size = file.nonnegative("length")?.takeIf { it <= unaccounted }
                ?: throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_file_length", "Invalid BiglyBT file length"))
            val completed = file.nonnegative("bytesCompleted")?.takeIf {
                it <= size && selection.nonnegative("bytesCompleted") == it
            } ?: throw IOException(tr("rpc.bigly_bt_rpc.inconsistent_biglybt_file_completion", "Inconsistent BiglyBT file completion"))
            val wanted = selection.opt("wanted") as? Boolean
                ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_file_selection_was_unavailable", "BiglyBT file selection was unavailable"))
            unaccounted -= size
            val level = selection.exactFileInteger("priority")
            if (priorities && (row.getJSONArray("wanted").opt(index) != wanted || level == null ||
                    exactWireInteger(row.getJSONArray("priorities").opt(index)) != level))
                throw IOException(tr("rpc.bigly_bt_rpc.inconsistent_biglybt_file_priority", "Inconsistent BiglyBT file priority"))
            val reported = when (level) {
                -1L -> ClientFilePriority.LOW
                0L -> ClientFilePriority.NORMAL
                1L -> ClientFilePriority.HIGH
                else -> if (priorities) throw IOException(tr("common.unknown_biglybt_file_priority", "Unknown BiglyBT file priority")) else null
            }
            val band = if (!wanted && priorities) ClientFilePriority.SKIP else reported.takeIf { wanted }
            FileFact(path, size, completed, wanted, band)
        }
        if (unaccounted != 0L) throw IOException(tr("rpc.bigly_bt_rpc.biglybt_file_sizes_did_not_account_for",
            "BiglyBT file sizes did not account for the torrent"))
        return facts
    }

    private suspend fun selectedRow(session: Session, reviewed: Job, tag: Long, fields: List<String>): JSONObject {
        val requested = if (reviewed.catalogIdentity == null) fields else
            fields + listOf("isPrivate", "magnetLink", "addedDate")
        val reply = arguments(exchange(accessor("torrent-get", requested, tag, reviewed.nativeId),
            session.authorization, session.csrf), tag)
        val jobs = reply.optJSONArray("torrents") ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_returned_no_selected_job",
            "BiglyBT returned no selected job"))
        val row = jobs.optJSONObject(0)
        if (jobs.length() != 1 || row == null ||
            row.exactFileInteger("id") != reviewed.nativeId ||
            row.opt("hashString") != reviewed.reportedHash ||
            row.opt("name") != reviewed.name ||
            row.opt("downloadDir") != reviewed.reportedDirectory ||
            exactWireDecimal(row.opt("metadataPercentComplete"))?.compareTo(java.math.BigDecimal.ONE) != 0 ||
            row.exactFileInteger("totalSize") != reviewed.totalBytes)
            throw IOException(tr("rpc.bigly_bt_rpc.the_selected_biglybt_job_could_not_be",
                "The selected BiglyBT job could not be confirmed"))
        if (reviewed.catalogIdentity != null &&
            (row.opt("isPrivate") != false || row.exactFileInteger("addedDate") != reviewed.registeredAt ||
                publicV1(reviewed.reportedHash, row.opt("magnetLink")) != reviewed.catalogIdentity))
            throw IOException(tr("rpc.bigly_bt_rpc.the_biglybt_registration_changed_during_inspection",
                "The BiglyBT registration changed during inspection"))
        return row
    }

    private suspend fun exchange(
        body: ByteArray, authorization: String? = null, csrf: String? = null
    ) = wire.exchange(TransmissionReadOnlyRpc.Request(endpoint, body, authorization, csrf, searchBounded = true))

    private fun arguments(response: TransmissionReadOnlyRpc.Response, tag: Long): JSONObject {
        if (response.status == 401) throw RpcHttpStatusException(401)
        if (response.status != 200) throw IOException(tr("rpc.bigly_bt_rpc.biglybt_accessor_did_not_return_a_result",
            "BiglyBT accessor did not return a result"))
        val envelope = ExactRpcJson.objectBody(response.body, preserveDecimals = true)
        if (envelope.exactFileInteger("tag") != tag || envelope.opt("result") != "success")
            throw IOException(tr("rpc.bigly_bt_rpc.invalid_biglybt_accessor_receipt", "Invalid BiglyBT accessor receipt"))
        return envelope.optJSONObject("arguments") ?: throw IOException(tr("rpc.bigly_bt_rpc.biglybt_accessor_returned_no_arguments",
            "BiglyBT accessor returned no arguments"))
    }

    private fun accessor(method: String, fields: List<String>, tag: Long, id: Long? = null): ByteArray =
        JSONObject().put("method", method).put("tag", tag)
            .put("arguments", JSONObject().put("fields", JSONArray(fields)).apply {
                id?.let { put("ids", JSONArray().put(it)) }
                if ("peers" in fields) put("peer-fields", JSONArray(PEER_FLAGS))
            }).toString().toByteArray(Charsets.UTF_8)

    private fun JSONObject.text(field: String, max: Int) =
        (opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= max && '\u0000' !in it }

    private fun JSONObject.nonnegative(field: String) = exactFileInteger(field)?.takeIf { it >= 0 }

    internal companion object {
        /** The folders BiglyBT's own Add accepts here, so a default is always usable. */
        private val TRACKER_ADDRESS = Regex("^(https?|udp|wss?)://", RegexOption.IGNORE_CASE)
        fun validFolder(folder: String) = ClientDefaultFolderEditor.validDefaultFolder(folder) &&
            BiglyBtAddPlan.usableFolder(folder)

        const val ENGINE_VERSION = "4.2.0.0"
        const val WEBUI_VERSION = "1.3.3"
        const val SESSION_TAG = 1L
        const val INVENTORY_TAG = 2L
        const val FILES_TAG = 3L
        const val FILES_READBACK_TAG = 4L
        const val PIECES_TAG = 5L
        const val PIECES_READBACK_TAG = 6L
        const val QUEUE_TAG = 7L
        const val QUEUE_SELECTED_TAG = 8L
        const val QUEUE_PREWRITE_TAG = 9L
        const val QUEUE_WRITE_TAG = 10L
        const val QUEUE_READBACK_TAG = 11L
        const val DEFAULT_FOLDER_TAG = 32L
        const val FOLDERS_TAG = 33L
        const val TRAFFIC_TAG = 34L
        const val IDENTITY_TAG = 35L
        /** The same number of transfers that an rTorrent list may have. */
        const val MAX_ROWS = 12_000
        const val MAX_FILES = 5_000
        const val MAX_PIECES = ReportedPieceMap.MAX_PIECES.toLong()
        // The pinned plugin generates a synthetic btih on v2. Every btmh or unexpected
        // parameter disqualifies this entire read, including a plausible 40-character prefix.
        private fun publicV1(locator: String, raw: Any?): TorrentIdentity {
            val hash = locator.lowercase(Locale.ROOT)
            val prefix = "magnet:?xt=urn:btih:$hash&"
            val link = raw as? String
            if (!REPORTED_HASH.matches(locator) || hash.all { it == '0' } || link == null ||
                link.length > 16_384 || !link.startsWith(prefix) || link.any { it.code !in 33..126 || it == '#' })
                throw IOException(tr("rpc.bigly_bt_rpc.biglybt_v1_topic_unavailable", "BiglyBT v1 topic unavailable"))
            val fields = link.substring(prefix.length).split('&', limit = 129)
            if (fields.size > 128 || !fields.first().startsWith("dn=") || fields.first().length == 3 ||
                fields.any { field ->
                    val value = field.substringAfter('=', "")
                    value.isEmpty() || value.any { it in ";?=" } ||
                        value.indices.any { i -> value[i] == '%' && (i + 2 >= value.length ||
                            value[i + 1].digitToIntOrNull(16) == null || value[i + 2].digitToIntOrNull(16) == null) }
                } || fields.drop(1).any { it.substringBefore('=') !in setOf("tr", "ws", "net") })
                throw IOException(tr("rpc.bigly_bt_rpc.additional_or_unrecognized_biglybt_topic",
                    "Additional or unrecognized BiglyBT topic"))
            return TorrentIdentity(hash, null)
        }

        val REPORTED_HASH = Regex("[A-Fa-f0-9]{40}")
        val SESSION_FIELDS = listOf("biglybt-version", "version", "rpc-version", "az-rpc-version")
        val INVENTORY_FIELDS = listOf("id", "hashString", "name", "downloadDir", "status", "metadataPercentComplete",
            "totalSize", "sizeWhenDone", "leftUntilDone", "rateDownload", "rateUpload", "queuePosition")
        // XMWebUI 1.3.3 TorrentGetMethods.torrentGet_peers: omit address, port and peer client.
        private val PEER_FLAGS = listOf("isIncoming", "isDownloadingFrom", "isUploadingTo", "isUTP")
        val SELECTED_FIELDS = listOf("id", "hashString", "name", "downloadDir", "metadataPercentComplete", "totalSize")
        private val priorityFields = mapOf(
            ClientFilePriority.LOW to "priority-low", ClientFilePriority.NORMAL to "priority-normal",
            ClientFilePriority.HIGH to "priority-high"
        )
        val FILES_FIELDS = SELECTED_FIELDS + listOf("files", "fileStats")
        val PIECES_FIELDS = SELECTED_FIELDS + listOf("pieceCount", "pieceSize", "pieces")
    }
}
