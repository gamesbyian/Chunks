package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Exact aria2 1.37.0 inspection and explicitly reviewed paused-queue ordering. */
/** The daemon's default download folder, with every other global option kept for comparison. */
internal data class Aria2FolderOption(val path: String, val owner: Any, val others: Map<String, String>) {
    override fun toString() = "aria2 default folder (redacted)"
}

internal class Aria2Rpc(
    endpoint: String,
    private val token: String,
    private val wire: Wire = HttpWire
) {
    private val endpoint = validateEndpoint(endpoint)
    private val queueBinding = Any()

    val queueScope: String by lazy {
        val address = this.endpoint
        val normalized = listOf(address.scheme.lowercase(Locale.ROOT), address.host.lowercase(Locale.ROOT),
            (if (address.port != -1) address.port else if (address.scheme.equals("https", true)) 443 else 80).toString(),
            address.rawPath)
        val digest = MessageDigest.getInstance("SHA-256").digest(JSONArray(normalized).toString().encodeToByteArray())
        "aria2-queue:" + digest.toHexString()
    }

    init {
        require(token.length in 1..512 && token.none { it.isISOControl() }) { tr("rpc.aria2_rpc.invalid_aria2_rpc_secret",
            "Invalid aria2 RPC secret") }
    }

    internal class Reply(val status: Int, val body: String) {
        override fun toString() = "aria2 response (redacted)"
    }

    internal fun interface Wire {
        suspend fun exchange(endpoint: URI, body: ByteArray): Reply
    }

    enum class State(val wire: String) {
        ACTIVE("active"), WAITING("waiting"), PAUSED("paused"),
        ERROR("error"), COMPLETE("complete"), REMOVED("removed")
    }

    data class Torrent(
        val gid: String,
        val infoHash: String,
        val name: String,
        val reportedDirectory: String,
        val state: State,
        val seeder: Boolean?,
        val totalBytes: Long?,
        val completedBytes: Long,
        val uploadedBytes: Long,
        val downloadBytesPerSecond: Long,
        val uploadBytesPerSecond: Long,
        /** One-based in the full native waiting list, including paused non-BitTorrent jobs. */
        val waitingPosition: Int? = null,
        val ruleHosts: List<String>? = null,
        val metadataPending: Boolean = false,
        /** The magnet job this payload came from. aria2 keeps naming it after that finished record was cleared. */
        val magnetGid: String? = null
    ) {
        override fun toString() = "aria2 torrent (redacted)"
    }

    data class Snapshot(val version: String, val torrents: List<Torrent>, val nonTorrentCount: Int, val waitingCount: Int) {
        override fun toString() = "aria2 snapshot (redacted)"
    }

    data class FileFact(val path: String, val sizeBytes: Long, val completedBytes: Long, val wanted: Boolean) {
        override fun toString() = "aria2 file (redacted)"
    }

    class QueueReview internal constructor(internal val binding: Any, val roster: Aria2WaitingQueue,
        internal val session: String)

    private data class Counts(val active: Int, val waiting: Int, val stopped: Int)
    private data class Job(val gid: String, val state: State, val torrent: Torrent?,
        val parent: String? = null, val payload: String? = null, val metadataHash: String? = null) {
        override fun toString() = "aria2 job (redacted)"
    }

    private enum class Method(val wire: String) {
        MAGNET("addUri"), ADD("addTorrent"), REMOVE("remove"), REMOVE_RESULT("removeDownloadResult"), CHANGE_OPTION("changeOption"), JOB_OPTIONS("getOption"), OPTIONS("getGlobalOption"), CHANGE_OPTIONS("changeGlobalOption"),
        SESSION("getSessionInfo"), PAUSE("pause"), RESUME("unpause"),
        VERSION("getVersion"), COUNTS("getGlobalStat"),
        ACTIVE("tellActive"), WAITING("tellWaiting"), STOPPED("tellStopped"),
        PEERS("getPeers"), STATUS("tellStatus"), FILES("getFiles"), QUEUE_MOVE("changePosition")
    }

    suspend fun inspect(): Snapshot = withTimeout(40_000) {
        verifyEndpoint()
        inventory()
    }

    /** A missing info dictionary is never an actionable transfer, even after a metadata handoff. */
    internal class MetadataUnavailable internal constructor(internal val gid: String, internal val hash: String) :
        IOException(tr("rpc.aria2_rpc.aria2_bittorrent_metadata_is_incomplete", "aria2 BitTorrent metadata is incomplete"))

    internal class MetadataReport internal constructor(val explanation: String) : IOException(explanation)

    /** Only the one-shot inspection follows reported links. No registration or command capability escapes. */
    suspend fun inspectWithMetadataReport(): Snapshot = withTimeout(40_000) {
        try {
            inspect()
        } catch (missing: MetadataUnavailable) {
            val process = sessionId()
            suspend fun status(gid: String): JSONObject {
                val fields = JSONArray(listOf("gid", "status", "infoHash", "bittorrent", "following", "followedBy"))
                val row = result(Method.STATUS, gid, fields) as? JSONObject ?: throw missing
                if (row.opt("gid") != gid || row.opt("infoHash") != missing.hash) throw missing
                return row
            }
            val parent = status(missing.gid)
            if (parent.optJSONObject("bittorrent")?.has("info") != false || parent.has("following")) throw missing
            val description = when (parent.opt("status")) {
                "active", "waiting", "paused" -> {
                    if (parent.has("followedBy")) throw missing
                    tr("rpc.aria2_rpc.aria2_reports_a_job_without_torrent_metadata",
                        "aria2 reports a job without torrent metadata. Check its peers and tracker in aria2, then read inventory " +
                        "again.")
                }
                "complete" -> {
                    val next = parent.optJSONArray("followedBy")?.takeIf { it.length() == 1 }?.opt(0) as? String
                        ?: throw missing
                    if (!GID.matches(next) || next == missing.gid || next == "0000000000000000") throw missing
                    val child = status(next)
                    if (child.opt("following") != missing.gid || child.has("followedBy") ||
                        child.optJSONObject("bittorrent")?.optJSONObject("info") == null) throw missing
                    val state = State.entries.singleOrNull { it.wire == child.opt("status") && it != State.REMOVED }
                        ?: throw missing
                    tr("rpc.aria2_rpc.aria2_reports_a_completed_metadata_job_and",
                        "aria2 reports a completed metadata job and a separate {wire} payload job for the same hash. Check the " +
                        "payload in aria2. Do not add it again. Chunks cannot use this pair as one registration.",
                        state.wire)
                }
                else -> throw missing
            }
            if (sessionId() != process) throw missing
            throw MetadataReport(description)
        }
    }

    private class Inventory(val snapshot: Snapshot, val parents: Map<String, String>)

    data class Catalog(
        val snapshot: Snapshot,
        val registration: RegistrationRead,
        val ruleCaps: RuleCaps
    )

    /** A linked inventory never escapes as a general command or receipt capability. */
    suspend fun inspectForCatalog(): Catalog = withTimeout(40_000) {
        verifyEndpoint()
        val process = sessionId()
        val first = readInventory(allowHandoff = true)
        val ordinary = first.parents.isEmpty() && first.snapshot.torrents.none { it.metadataPending }
        val catalog = if (ordinary) first else {
            val fresh = readInventory(allowHandoff = true)
            if (fresh.parents != first.parents ||
                fresh.snapshot.torrents.map { it.stableRegistration() } !=
                    first.snapshot.torrents.map { it.stableRegistration() })
                throw IOException(tr("rpc.aria2_rpc.the_aria2_magnet_registration_changed", "The aria2 magnet registration changed"))
            fresh
        }
        if (sessionId() != process) throw IOException(tr("rpc.aria2_rpc.aria2_restarted_during_inventory",
            "aria2 restarted during inventory"))
        val registration = RegistrationRead(process, catalog.snapshot, linked = catalog.parents.values.toSet())
        val caps = RuleCaps(if (ordinary) registration else RegistrationRead(process, catalog.snapshot, catalog.parents), catalog.parents)
        Catalog(catalog.snapshot, registration, caps)
    }

    /** Only a positive upload cap can be requested. Never publish lifecycle operations for a pair. */
    class RuleCaps internal constructor(private val read: RegistrationRead, parents: Map<String, String>) {
        internal constructor(same: RuleCaps, parents: Map<String, String>) : this(same.read, parents)
        private val parentByChild = parents.entries.associate { it.value to it.key }
        val snapshot get() = read.snapshot
        fun policyScope(profileId: String) = read.policyScope(profileId)
        fun registration(row: Torrent) = parentByChild[row.gid]?.let { "$it:${row.gid}" } ?: row.gid
        suspend fun transferLimits(row: Torrent) = read.transferLimits(row)
        suspend fun setUpload(row: Torrent, before: Aria2TransferLimits, target: Long): ClientOperationOutcome {
            require(target > 0)
            return read.changeTransferLimit(row, before, Aria2TransferLimit.UPLOAD, target)
        }
    }

    private suspend fun inventory(): Snapshot = readInventory(false).snapshot

    private suspend fun readInventory(allowHandoff: Boolean): Inventory {
        val before = counts()
        val active = jobs(Method.ACTIVE, setOf(State.ACTIVE), keys, allowHandoff = allowHandoff)
        val waitingStates = setOf(State.WAITING, State.PAUSED)
        val waiting = jobs(Method.WAITING, waitingStates, 0, MAX_JOBS + 1, keys, allowHandoff = allowHandoff)
        val stopped = jobs(Method.STOPPED, setOf(State.ERROR, State.COMPLETE, State.REMOVED), 0, MAX_JOBS + 1, keys, allowHandoff = allowHandoff)
        val rows = active + waiting + stopped
        if (counts() != before || Counts(active.size, waiting.size, stopped.size) != before ||
            rows.map(Job::gid).toSet().size != rows.size) throw IOException(tr("rpc.aria2_rpc.the_aria2_inventory_changed_during_the_read",
                "The aria2 inventory changed during the read"))
        // A count cannot detect a reorder or a same-count replacement. Confirm the native order
        // and each GID's exact BitTorrent identity before attaching any position to a row.
        if (waiting.isNotEmpty()) {
            val confirmed = jobs(Method.WAITING, waitingStates, 0, MAX_JOBS + 1, keys, allowHandoff = allowHandoff)
            if (waiting.map { Triple(it.gid, it.state, it.torrent?.infoHash to (it.parent to it.torrent?.metadataPending)) } !=
                confirmed.map { Triple(it.gid, it.state, it.torrent?.infoHash to (it.parent to it.torrent?.metadataPending)) }) {
                throw IOException(tr("rpc.aria2_rpc.the_aria2_waiting_list_changed_during_the",
                    "The aria2 waiting list changed during the read"))
            }
        }
        val torrents = active.mapNotNull(Job::torrent) + waiting.mapIndexedNotNull { index, job ->
            job.torrent?.copy(waitingPosition = index + 1)
        } + stopped.mapNotNull(Job::torrent)
        if (torrents.map(Torrent::infoHash).toSet().size != torrents.size)
            throw IOException(tr("rpc.aria2_rpc.the_aria2_inventory_contains_ambiguous_bittorrent_identi",
                "The aria2 inventory contains ambiguous BitTorrent identities"))
        // Clearing the finished magnet or removing its payload leaves the other one listed alone, as any other job.
        val listed = rows.associateBy(Job::gid)
        val parents = stopped.filter { it.payload != null && listed[it.payload].let { row -> row != null && row.state != State.REMOVED } }
            .associateBy(Job::gid)
        val children = rows.filter { it.parent != null && it.parent in listed }
        if (parents.size != children.size || children.any { child ->
                val parent = parents[child.parent]
                parent == null || parent.payload != child.gid || parent.metadataHash != child.torrent?.infoHash
            }) throw IOException(tr("rpc.aria2_rpc.the_aria2_magnet_handoff_could_not_be",
                "The aria2 magnet handoff could not be confirmed"))
        val others = rows.count { it.torrent == null && it.payload == null && it.state != State.REMOVED }
        return Inventory(Snapshot(VERSION, torrents, others, waiting.size),
            parents.mapValues { requireNotNull(it.value.payload) })
    }

    /** Ephemeral capability bound to one challenged daemon process and one exact inventory. */
    inner class RegistrationRead internal constructor(
        private val session: String, val snapshot: Snapshot, private val policyParents: Map<String, String>? = null,
        private val linked: Set<String> = emptySet()
    ) {
        /** A magnet, or its payload before the first Start: its own review comes first, so here it can only be removed. */
        fun awaitsReview(row: Torrent) = row.metadataPending ||
            row.gid in linked && row.state == State.PAUSED && row.completedBytes == 0L

        private val limitsBinding = Any()
        internal val rpc get() = this@Aria2Rpc

        /** The same registration in a later read of the same daemon process, or null when anything identifying it changed. */
        fun sameJobIn(later: RegistrationRead, hash: String): Torrent? {
            if (later.session != session) return null
            val before = snapshot.torrents.singleOrNull { it.infoHash == hash } ?: return null
            return later.snapshot.torrents.singleOrNull { it.infoHash == hash }?.takeIf {
                it.gid == before.gid && it.name == before.name && it.reportedDirectory == before.reportedDirectory
            }
        }

        suspend fun reviewQueue(): QueueReview = this@Aria2Rpc.reviewQueue()
        suspend fun freshInventory(): Snapshot = withTimeout(40_000) {
            verifyEndpoint()
            readInventory(allowHandoff = true).snapshot
        }
        val queueScope get() = this@Aria2Rpc.queueScope
        suspend fun moveInWaitingQueue(review: QueueReview, row: Aria2WaitingQueue.Row, move: Aria2QueueMove) =
            this@Aria2Rpc.moveInWaitingQueue(review, row, move)

        /** A restarted daemon needs a new baseline. Never expose its session ID. */
        fun policyScope(profileId: String): String {
            val identity = io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
                io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2, endpoint.toString(), "")
            require(identity.value == profileId)
            return MessageDigest.getInstance("SHA-256").digest("$profileId:$session".encodeToByteArray()).toHexString()
        }

        suspend fun limits(): Aria2GlobalLimits = withTimeout(40_000) {
            verifyEndpoint()
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            val queue = readWaitingQueue()
            val options = result(Method.OPTIONS) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.no_aria2_settings",
                "No aria2 settings"))
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            Aria2GlobalLimits.from(limitsBinding, options, queue)
        }

        /** aria2 is usually given a range to choose from and does not say which port it took. */
        suspend fun exactListenPort(): Long? = withTimeout(20_000) {
            verifyEndpoint()
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            ((result(Method.OPTIONS) as? JSONObject)?.opt("listen-port") as? String)?.toLongOrNull()?.takeIf { it in 1L..65_535L }
        }

        suspend fun defaultFolder(): Aria2FolderOption = withTimeout(40_000) {
            verifyEndpoint()
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            val options = result(Method.OPTIONS) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.no_aria2_settings",
                "No aria2 settings"))
            val path = options.exactFilePath("dir").takeIf(::posixPath)
                ?: throw IOException(tr("rpc.aria2_rpc.unsupported_aria2_default_folder", "Unsupported aria2 default folder"))
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            Aria2FolderOption(path, limitsBinding,
                options.keys().asSequence().filter { it != "dir" }.associateWith { options.get(it).toString() })
        }

        /** One `dir` write for later downloads; jobs already registered keep their own folder. */
        fun folderEditor(current: () -> Boolean) = ClientSettingEdit(
            record = ClientSettingRecord(TransferActionKind.CLIENT_FILES) { queueScope }, family =
            object : ClientSettingFamily<Aria2FolderOption, Unit, String> {
                override suspend fun read() = if (current()) defaultFolder() else null
                override fun representable(reviewed: Aria2FolderOption, field: Unit, target: String) = when {
                    reviewed.owner !== limitsBinding || !current() -> tr("rpc.aria2_rpc.refresh_the_connected_aria2_client",
                        "Refresh the connected aria2 client")
                    !ClientDefaultFolderEditor.validDefaultFolder(target) || !posixPath(target) ->
                        tr("common.enter_an_absolute_folder_such_as_data", "Enter an absolute folder such as /data/downloads")
                    else -> null
                }
                override fun satisfies(observed: Aria2FolderOption, field: Unit, target: String) =
                    ClientHashes.sameDirectory(observed.path, target)
                override fun unchangedExcept(reviewed: Aria2FolderOption, observed: Aria2FolderOption, field: Unit) =
                    reviewed.others == observed.others
                override suspend fun write(reviewed: Aria2FolderOption, field: Unit, target: String) {
                    representable(reviewed, field, target)?.let { throw ClientRefusedException(it) }
                    val reply = response(Method.CHANGE_OPTIONS, true, JSONObject().put("dir", target))
                    if (reply.opt("result") != "OK") throw ClientWriteUncertainException(tr("rpc.aria2_rpc.unconfirmed_aria2_setting",
                        "Unconfirmed aria2 setting"))
                }
            })

        fun limitEditor(current: () -> Boolean) = ClientSettingEdit(limitFamily(current),
            record = ClientSettingRecord(TransferActionKind.CLIENT_SPEED) { queueScope })

        fun limitFamily(current: () -> Boolean): ClientSettingFamily<Aria2GlobalLimits, Aria2Limit, Long> =
            object : ClientSettingFamily<Aria2GlobalLimits, Aria2Limit, Long> {
                override suspend fun read() = if (current()) limits() else null

                override fun representable(reviewed: Aria2GlobalLimits, field: Aria2Limit, target: Long) = when {
                    !reviewed.belongsTo(limitsBinding) || !current() -> tr("rpc.aria2_rpc.refresh_the_connected_aria2_client",
                        "Refresh the connected aria2 client")
                    field !in reviewed.available -> tr("rpc.aria2_rpc.this_aria2_client_did_not_report_that",
                        "This aria2 client did not report that setting")
                    field.requiresIdle && !reviewed.idle -> tr("rpc.aria2_rpc.pause_all_jobs_before_changing_this_setting",
                        "Pause all jobs before changing this setting")
                    target !in field.range -> tr("rpc.aria2_rpc.choose_a_supported_whole_number", "Choose a supported whole number")
                    else -> null
                }

                override fun satisfies(observed: Aria2GlobalLimits, field: Aria2Limit, target: Long) =
                    field in observed.available && observed[field] == target

                override fun unchangedExcept(reviewed: Aria2GlobalLimits, observed: Aria2GlobalLimits, field: Aria2Limit) =
                    reviewed.unchangedExcept(observed, field)

                override suspend fun write(reviewed: Aria2GlobalLimits, field: Aria2Limit, target: Long) {
                    representable(reviewed, field, target)?.let { throw ClientRefusedException(it) }
                    val reply = response(Method.CHANGE_OPTIONS, true, JSONObject().put(field.key, field.wire(target)))
                    if (reply.opt("result") != "OK") throw ClientWriteUncertainException(tr("rpc.aria2_rpc.unconfirmed_aria2_setting",
                        "Unconfirmed aria2 setting"))
                }
            }

        suspend fun transferLimits(row: Torrent, linked: HeldSelection? = null): Aria2TransferLimits = bound(row) {
            require(row.state == State.ACTIVE || row.state == State.PAUSED ||
                (row.state == State.WAITING && row.waitingPosition != null))
            require(!row.metadataPending)
            verifyReviewedTorrent(row)
            fun changed(): Nothing = throw IOException(tr("rpc.aria2_rpc.refresh_this_aria2_transfer", "Refresh this aria2 transfer"))
            suspend fun confirmed(): Snapshot {
                if (policyParents == null) return linked?.confirm() ?: readInventory(allowHandoff = true).snapshot
                val fresh = readInventory(allowHandoff = true)
                if (fresh.parents != policyParents ||
                    fresh.snapshot.torrents.singleOrNull { it.gid == row.gid }?.stableRegistration() != row.stableRegistration())
                    changed()
                return fresh.snapshot
            }
            val current = confirmed().torrents.singleOrNull { it.infoHash == row.infoHash } ?: changed()
            if (current.gid != row.gid || current.state != row.state || current.name != row.name ||
                current.ruleHosts != row.ruleHosts ||
                current.reportedDirectory != row.reportedDirectory || current.totalBytes != row.totalBytes) changed()
            if (row.state == State.WAITING && current.waitingPosition != row.waitingPosition) changed()
            suspend fun sample(): Aria2TransferLimits {
                val job = result(Method.JOB_OPTIONS, row.gid) as? JSONObject ?: changed()
                val global = result(Method.OPTIONS) as? JSONObject ?: changed()
                return Aria2TransferLimits.from(row, limitsBinding, job, global)
            }
            val before = sample()
            // Bracket the multi-call parent/child inventory with both option samples.
            if (linked != null || policyParents != null) confirmed()
            if (before != sample()) changed()
            val checkWeb = before.available.any { it.webSeed }
            val (state, status) = if (!checkWeb) selectedStatus(row, keys) else try {
                selectedStatus(row, fileStatusKeys)
            } catch (_: OversizedReply) {
                // Keep ordinary controls available for jobs too large to inspect individual files.
                selectedStatus(row, keys)
            }
            if (torrent(status, row.gid, state).ruleHosts != row.ruleHosts) changed()
            if (linked != null && !linked.matchesPayload(row, status)) changed()
            if (linked == null && (status.has("followedBy") || status.opt("following") != row.magnetGid)) changed()
            if (state != row.state || status.exactCounter("totalLength") != (row.totalBytes ?: 0L)) changed()
            if (checkWeb && !hasWantedWebSeed(status)) before.withoutWebSeeds() else before
        }

        suspend fun changeTransferLimit(
            row: Torrent, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long, linked: HeldSelection? = null
        ): ClientOperationOutcome {
            val hash = row.infoHash
            val context = currentCoroutineContext()
            if (context[ClientOperationWriteBoundary] == null || context[RemoteWriteOwnerFence] == null)
                return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.review_the_transfer_again", "Review the transfer again"))
            val family = object : ClientSettingFamily<Aria2TransferLimits, Aria2TransferLimit, Long> {
                override suspend fun read() = transferLimits(row, linked)
                override fun representable(reviewed: Aria2TransferLimits, field: Aria2TransferLimit, target: Long) =
                    when {
                        !reviewed.belongsTo(row, limitsBinding) -> tr("rpc.aria2_rpc.refresh_this_aria2_registration",
                            "Refresh this aria2 registration")
                        field !in reviewed.available -> tr("rpc.aria2_rpc.this_transfer_did_not_report_that_setting",
                            "This transfer did not report that setting")
                        target !in field.range -> tr("rpc.aria2_rpc.choose_a_supported_transfer_setting",
                            "Choose a supported transfer setting")
                        else -> null
                    }

                override fun satisfies(observed: Aria2TransferLimits, field: Aria2TransferLimit, target: Long) =
                    field in observed.available && observed[field] == target

                override fun unchangedExcept(reviewed: Aria2TransferLimits, observed: Aria2TransferLimits,
                    field: Aria2TransferLimit) = reviewed.unchangedExcept(observed, field)

                override suspend fun write(reviewed: Aria2TransferLimits, field: Aria2TransferLimit, target: Long) {
                    RemoteWriteOwnerFence.check()
                    val option = JSONObject().put(field.key, field.wire(target))
                    if (response(Method.CHANGE_OPTION, true, row.gid, option).opt("result") != "OK")
                        throw ClientWriteUncertainException(tr("rpc.aria2_rpc.unconfirmed_aria2_transfer_limit",
                            "Unconfirmed aria2 transfer limit"))
                }
            }
            return when (val outcome = ClientSettingEdit(family, readbackAttempts = 1).apply(before, field, target)) {
                is SettingEditOutcome.Verified -> ClientOperationOutcome.Verified(hash, null)
                is SettingEditOutcome.Unchanged -> ClientOperationOutcome.Refused(hash, tr("common.already_set_3", "Already set"))
                is SettingEditOutcome.Refused -> ClientOperationOutcome.Refused(hash, outcome.reason)
                is SettingEditOutcome.ChangedSinceReview ->
                    ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.registration_or_limits_changed_or_could_not",
                        "Registration or limits changed or could not be confirmed"))
                is SettingEditOutcome.Pending -> ClientOperationOutcome.Pending(hash, null, outcome.reason)
                is SettingEditOutcome.Uncertain -> ClientOperationOutcome.Uncertain(hash, outcome.reason)
            }
        }

        fun operations(hash: String, othersMayStart: Boolean = false): ClientOperations {
            val row = snapshot.torrents.single { it.infoHash == hash }
            return ClientOperations(Aria2LifecycleClient(this, row, othersMayStart))
        }

        suspend fun refresh(): Snapshot {
            val latest = inspectForLifecycle()
            if (latest.session != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            return latest.snapshot
        }

        fun canReadFiles(row: Torrent) = snapshot.torrents.any { it === row } && canInspectFiles(row)
        fun canReadPieces(row: Torrent) = snapshot.torrents.any { it === row } && canInspectPieces(row)

        private suspend fun <T> bound(row: Torrent, inspect: suspend () -> T): T = withTimeout(40_000L) {
            if (snapshot.torrents.none { it === row }) throw IOException(tr("rpc.aria2_rpc.select_the_current_aria2_transfer",
                "Select the current aria2 transfer"))
            verifyEndpoint()
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed", "The aria2 process changed"))
            val facts = inspect()
            if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.the_aria2_process_changed_while_reading",
                "The aria2 process changed while reading"))
            facts
        }

        suspend fun files(row: Torrent) = bound(row) { inspectFiles(row) }
        // aria2 1.37.0 gatherPeer reports active peers only, with port zero for incoming peers.
        suspend fun peers(row: Torrent) = bound(row) {
            suspend fun confirm() {
                if (row.state != State.ACTIVE || row.metadataPending ||
                    selectedStatus(row, keys).first != State.ACTIVE) throw IOException(tr("rpc.aria2_rpc.refresh_the_active_aria2_job",
                        "Refresh the active aria2 job"))
            }
            confirm()
            val peers = result(Method.PEERS, row.gid) as? JSONArray ?: throw IOException(tr("rpc.aria2_rpc.missing_aria2_peers",
                "Missing aria2 peers"))
            val summary = peerActivity(peers)
            confirm()
            summary
        }

        suspend fun pieces(row: Torrent) = bound(row) { inspectPieces(row) }

        /** The tracker tiers, or one web seed address per server, exactly as aria2 reports them. Read-only. */
        suspend fun sources(row: Torrent, kind: ClientSourceKind): List<ClientSource> = bound(row) {
            if (kind == ClientSourceKind.TRACKER) {
                val status = result(Method.STATUS, row.gid, keys) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.missing_aria2_job",
                    "Missing aria2 job"))
                if (status.opt("gid") != row.gid || status.opt("infoHash") != row.infoHash) throw IOException(tr("common.aria2_registration_changed",
                    "aria2 registration changed"))
                val bt = status.optJSONObject("bittorrent") ?: throw IOException(tr("rpc.aria2_rpc.missing_tracker_report",
                    "Missing tracker report"))
                if (!bt.has("announceList")) return@bound emptyList()
                val tiers = bt.getJSONArray("announceList")
                ClientSourceText.rows(tiers) { it as JSONArray }.flatMapIndexed { tier, urls ->
                    ClientSourceText.rows(urls) { ClientSource(it as String, tier) }
                }
            } else {
                val files = result(Method.FILES, row.gid) as? JSONArray ?: throw IOException(tr("rpc.aria2_rpc.missing_aria2_files",
                    "Missing aria2 files"))
                val servers = LinkedHashMap<String, ClientSource>()
                for (i in 0 until files.length()) {
                    val uris = files.getJSONObject(i).getJSONArray("uris")
                    for (j in 0 until uris.length()) {
                        val address = uris.getJSONObject(j).getString("uri")
                        val server = ClientSourceText.canonical(address).split('/').take(3).joinToString("/")
                        servers.putIfAbsent(server, ClientSource(address))
                        if (servers.size > ClientSourceText.MAX) throw IOException(tr("common.too_many_sources", "Too many sources"))
                    }
                }
                servers.values.toList()
            }
        }

        suspend fun selection(row: Torrent): List<ClientFile> = bound(row) {
            inspectFiles(row, pausedOnly = true).mapIndexed { i, file ->
                ClientFile(i + 1, file.path, file.sizeBytes, file.completedBytes,
                    if (file.wanted) ClientFilePriority.NORMAL else ClientFilePriority.SKIP)
            }
        }

        // This job option may differ from the daemon default. A skipped file can
        // already exist on disk and aria2 can unlink it on completion.
        private suspend fun requirePreservation(row: Torrent) {
            val safe = try {
                (result(Method.JOB_OPTIONS, row.gid) as? JSONObject)?.opt("bt-remove-unselected-file") == "false"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
            if (!safe) throw ClientRefusedException(tr("rpc.aria2_rpc.check_removal_of_skipped_files_in_review",
                "Check removal of skipped files in Review transfer limits or in aria2 before continuing"))
        }

        suspend fun select(
            row: Torrent, priorities: Map<Int, ClientFilePriority>, validateSnapshot: (List<ClientFile>) -> Boolean,
            beforeDispatch: suspend (List<ClientFile>) -> Unit = {}
        ) {
            val files = selection(row)
            if (files.size < 2 || priorities.keys != files.map { it.index }.toSet() ||
                priorities.values.any { it != ClientFilePriority.NORMAL && it != ClientFilePriority.SKIP } ||
                !validateSnapshot(files)) throw ClientRefusedException(tr("rpc.aria2_rpc.review_the_complete_paused_file_selection_again",
                    "Review the complete paused file selection again"))
            val wanted = files.filter { priorities[it.index] == ClientFilePriority.NORMAL }
            if (wanted.isEmpty()) throw ClientRefusedException(tr("common.keep_at_least_one_file_selected",
                "Keep at least one file selected"))
            val option = JSONObject().put("select-file", wanted.joinToString(",") { it.index.toString() })
            currentCoroutineContext().ensureActive()
            if (wanted.size != files.size) {
                requirePreservation(row)
                if (sessionId() != session) throw ClientRefusedException(tr("rpc.aria2_rpc.review_this_aria2_registration_again",
                    "Review this aria2 registration again"))
            }
            beforeDispatch(files)
            RemoteWriteOwnerFence.check()
            if (response(Method.CHANGE_OPTION, true, row.gid, option).opt("result") != "OK")
                throw ClientWriteUncertainException(tr("rpc.aria2_rpc.unconfirmed_aria2_file_selection", "Unconfirmed aria2 file selection"))
        }

        // A paused job can be unregistered without touching its payload. Keep the
        // whole waiting roster and every identified active registration in view.
        private suspend fun activeRegistrations(): Set<Torrent> {
            val active = jobs(Method.ACTIVE, setOf(State.ACTIVE), keys, allowHandoff = true)
                .map { it.torrent?.stableRegistration() ?: throw IOException(tr("rpc.aria2_rpc.an_active_aria2_job_has_no_verified",
                    "An active aria2 job has no verified identity")) }
            if (active.map(Torrent::gid).toSet().size != active.size ||
                active.map(Torrent::infoHash).toSet().size != active.size)
                throw IOException(tr("rpc.aria2_rpc.ambiguous_active_aria2_registrations", "Ambiguous active aria2 registrations"))
            return active.toSet()
        }

        private suspend fun removalRoster(expected: Set<Torrent>): Aria2WaitingQueue {
            if (sessionId() != session || activeRegistrations() != expected)
                throw IOException(tr("rpc.aria2_rpc.the_active_aria2_registrations_changed", "The active aria2 registrations changed"))
            val queue = readWaitingQueue()
            val activeIds = expected.map(Torrent::gid).toSet()
            val activeHashes = expected.map(Torrent::infoHash).toSet()
            if (queue.activeCount != expected.size || queue.rows.any { row ->
                    row.state != State.PAUSED || row.gid in activeIds || row.torrent?.let { it.infoHash in activeHashes } == true
                } || activeRegistrations() != expected || sessionId() != session)
                throw IOException(tr("rpc.aria2_rpc.the_aria2_queue_changed_during_removal_review",
                    "The aria2 queue changed during removal review"))
            return queue
        }

        private suspend fun stateNow(row: Torrent): State? {
            if (!row.metadataPending) return selectedStatus(row, keys).first
            val status = result(Method.STATUS, row.gid, keys) as? JSONObject ?: return null
            return State.entries.firstOrNull { it.wire == status.opt("status") }?.takeIf {
                status.opt("gid") == row.gid && status.opt("infoHash") == row.infoHash && !status.has("followedBy") &&
                    status.optJSONObject("bittorrent")?.has("info") == false }
        }

        suspend fun removePaused(row: Torrent) = withTimeout(40_000L) {
            val active = snapshot.torrents.filter { it.state == State.ACTIVE }.map { it.stableRegistration() }.toSet()
            val before = try {
                if (row.state != State.PAUSED || snapshot.torrents.none { it === row } ||
                    currentCoroutineContext()[ClientOperationWriteBoundary] == null)
                    throw ClientRefusedException(tr("rpc.aria2_rpc.review_this_paused_transfer_again", "Review this paused transfer again"))
                verifyEndpoint()
                val queue = removalRoster(active)
                val place = queue.rows.getOrNull((row.waitingPosition ?: 0) - 1)
                if (place?.gid != row.gid || !row.metadataPending && place.torrent != row.copy(waitingPosition = null) ||
                    stateNow(row) != State.PAUSED || sessionId() != session)
                    throw ClientRefusedException(tr("rpc.aria2_rpc.refresh_the_paused_queue_before_removing_this",
                        "Refresh the paused queue before removing this transfer"))
                queue
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: ClientRefusedException) {
                throw refused
            } catch (_: Exception) {
                throw ClientRefusedException(tr("rpc.aria2_rpc.could_not_verify_the_paused_aria2_queue",
                    "Could not verify the paused aria2 queue"))
            }
            RemoteWriteOwnerFence.check()
            if (response(Method.REMOVE, true, row.gid).opt("result") != row.gid)
                throw ClientWriteUncertainException(tr("rpc.aria2_rpc.unconfirmed_aria2_registration_removal",
                    "Unconfirmed aria2 registration removal"))
            val expected = before.copy(rows = before.rows.filterNot { it.gid == row.gid })
            val after = try { removalRoster(active) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { throw ClientPostWritePendingException(tr("rpc.aria2_rpc.the_aria2_queue_could_not_be_confirmed",
                    "The aria2 queue could not be confirmed")) }
            if (after != expected) throw ClientPostWritePendingException(tr("rpc.aria2_rpc.the_aria2_queue_could_not_be_confirmed",
                "The aria2 queue could not be confirmed"))
        }

        /** Takes one finished or failed job off aria2's list. aria2 already stopped using its files. */
        suspend fun removeEnded(row: Torrent) = withTimeout(40_000L) {
            try {
                if (row.state != State.COMPLETE && row.state != State.ERROR || snapshot.torrents.none { it === row } ||
                    currentCoroutineContext()[ClientOperationWriteBoundary] == null)
                    throw ClientRefusedException(tr("rpc.aria2_rpc.review_this_finished_transfer_again",
                        "Review this finished transfer again"))
                verifyEndpoint()
                if (stateNow(row) != row.state || sessionId() != session)
                    throw ClientRefusedException(tr("rpc.aria2_rpc.refresh_this_transfer_before_removing_it",
                        "Refresh this transfer before removing it"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: ClientRefusedException) {
                throw refused
            } catch (_: Exception) {
                throw ClientRefusedException(tr("rpc.aria2_rpc.could_not_verify_this_aria2_transfer",
                    "Could not verify this aria2 transfer"))
            }
            RemoteWriteOwnerFence.check()
            if (response(Method.REMOVE_RESULT, true, row.gid).opt("result") != "OK")
                throw ClientWriteUncertainException(tr("rpc.aria2_rpc.unconfirmed_aria2_registration_removal",
                    "Unconfirmed aria2 registration removal"))
        }

        suspend fun admission(row: Torrent, expected: State = row.state,
            held: List<String> = emptyList()): Aria2Admission = withTimeout(40_000) {
            require(snapshot.torrents.any { it === row } && expected in setOf(State.PAUSED, State.WAITING, State.ACTIVE))
            verifyEndpoint()
            require(sessionId() == session)
            val queue = readWaitingQueue()
            val options = result(Method.OPTIONS) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.no_aria2_settings",
                "No aria2 settings"))
            val limit = options.exactCounter(Aria2Limit.CONCURRENT.key)
            val detachSeeds = requireNotNull((options.opt("bt-detach-seed-only") as? String)?.toBooleanStrictOrNull())
            require(options.opt("optimize-concurrent-downloads") == "false" &&
                limit in Aria2Limit.CONCURRENT.range &&
                queue.activeCount + held.size >= 1)
            if (expected != State.ACTIVE) {
                val target = queue.rows.single { it.gid == row.gid }
                require(target.torrent == row.copy(state = expected, waitingPosition = null) &&
                    queue.rows.indexOf(target) + 1 == requireNotNull(row.waitingPosition) + held.size)
            }
            require(queue.rows.all { it.gid == row.gid || it.state == State.PAUSED })
            val active = activeRegistrations()
            val original = snapshot.torrents.filter { it.state == State.ACTIVE }
            require(held.distinct().size == held.size)
            held.asReversed().forEachIndexed { index, gid ->
                val job = original.single { it.gid == gid }.stableRegistration()
                require(queue.rows[index].torrent?.stableRegistration() == job.copy(state = State.PAUSED))
            }
            val prior = original.filterNot { it.gid in held }.map { it.stableRegistration() }
            val expectedActive = if (expected == State.ACTIVE) {
                val started = active.single { it.gid == row.gid }
                // aria2 can resolve length and seeding state only after allocation.
                require(started == row.stableRegistration().copy(state = State.ACTIVE, waitingPosition = null,
                    seeder = started.seeder, totalBytes = row.totalBytes ?: started.totalBytes))
                prior + started
            } else prior
            require(active.size == queue.activeCount && active.size == expectedActive.size &&
                active == expectedActive.toSet())
            require(active.none { job -> queue.rows.any { it.gid == job.gid || it.torrent?.infoHash == job.infoHash } })
            if (row.state == State.PAUSED && expected == State.PAUSED) requirePreservation(row)
            require(selectedStatus(row, keys).first == expected && sessionId() == session)
            Aria2Admission(this@RegistrationRead, row.gid, active, queue, limit.toInt(), held, detachSeeds).also {
                if (row.state == State.WAITING) require(!it.startsNow)
            }
        }

        /** One pause per receipt. The successor review is usable only on this same read. */
        suspend fun pauseForSlot(row: Torrent, prior: Aria2Admission, job: Torrent):
            Pair<ClientOperationOutcome, Aria2Admission?> {
            var sent = false
            var acknowledged = false
            try {
                val next = withTimeout(40_000) {
                    require(row.state == State.PAUSED && prior.occupied + prior.held.size == prior.limit &&
                        prior.candidates.any { it === job } && prior.matches(admission(row, held = prior.held)))
                    require(selectedStatus(job, keys).first == State.ACTIVE && sessionId() == session)
                    currentCoroutineContext().ensureActive()
                    RemoteWriteOwnerFence.check()
                    requireNotNull(currentCoroutineContext()[ClientOperationWriteBoundary]).beforeWrite()
                    sent = true
                    require(response(Method.PAUSE, true, job.gid).opt("result") == job.gid)
                    acknowledged = true
                    // Graceful pause can return before the request group leaves tellActive.
                    for (attempt in 0..10) {
                        val state = selectedStatus(job, keys).first
                        if (state == State.PAUSED) break
                        require(state == State.ACTIVE && attempt < 10)
                        kotlinx.coroutines.delay(200)
                    }
                    val held = prior.held + job.gid
                    val after = admission(row, held = held)
                    require(prior.confirmsPause(after, job) && after.matches(admission(row, held = held)))
                    after
                }
                return ClientOperationOutcome.Verified(job.infoHash, null) to next
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                val outcome = when {
                    acknowledged -> ClientOperationOutcome.Pending(job.infoHash, null, tr("rpc.aria2_rpc.pause_awaiting_queue_confirmation",
                        "Pause awaiting queue confirmation"))
                    sent -> ClientOperationOutcome.Uncertain(job.infoHash, tr("rpc.aria2_rpc.pause_not_acknowledged",
                        "Pause not acknowledged"))
                    else -> ClientOperationOutcome.Refused(job.infoHash, tr("rpc.aria2_rpc.review_the_aria2_queue_again",
                        "Review the aria2 queue again"))
                }
                return outcome to null
            }
        }

        suspend fun changeAdmission(row: Torrent, reviewed: Aria2Admission?) = withTimeout(40_000) {
            val queueing = reviewed != null
            val before = try {
                require(row.state == if (queueing) State.PAUSED else State.WAITING)
                val prior = reviewed ?: admission(row)
                require(prior.matches(admission(row, held = prior.held)))
                prior
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                throw ClientRefusedException(tr("rpc.aria2_rpc.the_aria2_queue_or_registration_changed_refresh",
                    "The aria2 queue or registration changed. Refresh and review again."))
            }
            currentCoroutineContext().ensureActive()
            RemoteWriteOwnerFence.check()
            if (queueing) requireNotNull(currentCoroutineContext()[ClientOperationWriteBoundary]).beforeWrite()
            val method = if (queueing) Method.RESUME else Method.PAUSE
            if (response(method, true, row.gid).opt("result") != row.gid)
                throw ClientWriteUncertainException(tr("rpc.aria2_rpc.the_exact_aria2_request_was_not_acknowledged",
                    "The exact aria2 request was not acknowledged"))
            val target = when {
                !queueing -> State.PAUSED
                before.startsNow -> State.ACTIVE
                else -> State.WAITING
            }
            val confirmed = try {
                val first = admission(row, target, before.held)
                before.matches(first, target) && first.matches(admission(row, target, before.held))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The daemon acknowledged the GID. A failed read cannot undo it.
                false
            }
            if (!confirmed)
                throw ClientPostWritePendingException(tr("rpc.aria2_rpc.the_aria2_queue_could_not_be_confirmed",
                    "The aria2 queue could not be confirmed"))
        }

        /** [othersMayStart]: the person accepted that aria2 gives this job's place to a waiting one. */
        suspend fun change(row: Torrent, start: Boolean, othersMayStart: Boolean = false) = withTimeout(40_000) {
            val needed = if (start) State.PAUSED else State.ACTIVE
            try {
                val queue = readWaitingQueue()
                if (!(othersMayStart && !start) && queue.rows.any { it.state != State.PAUSED } ||
                    (start && (queue.activeCount != 0 || queue.rows.singleOrNull { it.gid == row.gid }?.torrent?.infoHash != row.infoHash)))
                    throw ClientRefusedException(tr("rpc.aria2_rpc.review_active_transfers_and_queue_admission_first",
                        "Review active transfers and queue admission first"))
                if (start) requirePreservation(row)
                if (snapshot.torrents.none { it === row } || row.state != needed ||
                    selectedStatus(row, keys).first != needed || sessionId() != session)
                    throw ClientRefusedException(tr("rpc.aria2_rpc.the_reviewed_aria2_registration_changed",
                        "The reviewed aria2 registration changed"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: ClientRefusedException) {
                throw refused
            } catch (_: Exception) {
                throw ClientRefusedException(tr("rpc.aria2_rpc.refresh_this_aria2_registration_before_changing_it",
                    "Refresh this aria2 registration before changing it"))
            }
            currentCoroutineContext().ensureActive()
            RemoteWriteOwnerFence.check()
            val reply = response(if (start) Method.RESUME else Method.PAUSE, true, row.gid)
            if (reply.opt("result") != row.gid)
                throw ClientWriteUncertainException(tr("rpc.aria2_rpc.the_exact_aria2_request_was_not_acknowledged",
                    "The exact aria2 request was not acknowledged"))
        }

        override fun toString() = "aria2 registration read (redacted)"
    }

    /** A new review, never a continuation of the parent's authority. No generic Start or Remove capability. */
    /**
     * O010: aria2 gives the payload the seeding limits of its magnet when it opens it. Both reports are read, so the
     * limits chosen in Add are shown as kept only when the payload itself reports them.
     */
    data class HandoffSeeding(val ratio: String?, val minutes: String?, val upload: String?, val sameAsMagnet: Boolean) {
        val text: String get() = listOfNotNull(
            ratio?.let { if (it.toBigDecimalOrNull()?.signum() == 0) tr("rpc.aria2_rpc.no_ratio_limit", "no ratio limit") else tr("rpc.aria2_rpc.until_ratio",
                "until ratio {value}",
                it) },
            minutes?.let { tr("rpc.aria2_rpc.for_up_to_minutes", "for up to {value} minutes", it) },
            upload?.takeIf { it != "0" }?.let { tr("rpc.aria2_rpc.upload_limit_b_s", "upload limit {value} B/s", it) }
        ).joinToString(", ").ifEmpty { tr("rpc.aria2_rpc.aria2_reports_no_seeding_limit", "aria2 reports no seeding limit") }

        companion object {
            val KEYS = listOf(Aria2Limit.SEED_RATIO.key, Aria2Limit.SEED_TIME.key, Aria2TransferLimit.UPLOAD.key)
            fun read(magnet: JSONObject, payload: JSONObject) = HandoffSeeding(payload.opt(KEYS[0]) as? String,
                payload.opt(KEYS[1]) as? String, payload.opt(KEYS[2]) as? String, KEYS.all { magnet.opt(it) == payload.opt(it) })
        }
    }

    inner class HeldSelection internal constructor(
        val profileId: String, private val process: String, private val parent: String,
        private val row: Torrent, private val read: RegistrationRead, private val ownerCurrent: () -> Boolean
    ) : TorrentClient, Aria2LimitOwner {
        override val kind = TorrentClientKind.ARIA2
        val directory get() = row.reportedDirectory
        val payloadGid get() = row.gid
        val hasProgress get() = !running && row.completedBytes > 0L
        val completedSelection get() = hasProgress && row.completedBytes == row.totalBytes
        val name get() = row.name

        /** Null when either job's own options could not be read. */
        internal suspend fun seeding(): HandoffSeeding? {
            confirm()
            val magnet = result(Method.JOB_OPTIONS, parent) as? JSONObject ?: return null
            val payload = result(Method.JOB_OPTIONS, row.gid) as? JSONObject ?: return null
            confirm()
            return HandoffSeeding.read(magnet, payload)
        }

        override val waiting = false
        override fun supportsLimits(hash: String) = hash == row.infoHash && !stateRequested
        internal fun matchesPayload(reviewed: Torrent, status: JSONObject) =
            reviewed === row && status.opt("following") == parent && !status.has("followedBy") &&
                (running || status.opt("completedLength") == row.completedBytes.toString()) && !stateRequested && ownerCurrent()

        override suspend fun transferLimits() = read.transferLimits(row, this)

        override suspend fun changeLimit(hash: String, before: Aria2TransferLimits, field: Aria2TransferLimit, target: Long) =
            if (!supportsLimits(hash) || !ownerCurrent()) ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.review_the_magnet_again",
                "Review the magnet again"))
            else read.changeTransferLimit(row, before, field, target, this)

        internal suspend fun confirm(): Snapshot {
            if (!ownerCurrent() || sessionId() != process) unsupported()
            val fresh = readInventory(allowHandoff = true)
            val current = fresh.snapshot.torrents.singleOrNull { it.gid == row.gid }
            if (fresh.parents[parent] != row.gid || current == null || !running && current.completedBytes != row.completedBytes ||
                current.stableRegistration() != row.stableRegistration() || sessionId() != process || !ownerCurrent())
                unsupported()
            return fresh.snapshot
        }

        override suspend fun session() = ClientSessionInfo(kind, VERSION, null,
            if (running || hasProgress) emptySet() else setOf(ClientCapability.FILE_PRIORITIES), setOf(ClientFilePriority.NORMAL, ClientFilePriority.SKIP))

        override suspend fun files(hash: String): List<ClientFile> = withTimeout(40_000) {
            if (hash != row.infoHash) unsupported()
            confirm()
            val files = read.selection(row)
            if (hasProgress) {
                var total = 0L
                var done = 0L
                for (file in files) {
                    val bytes = file.completedBytes ?: unsupported()
                    if (file.priority == ClientFilePriority.NORMAL) {
                        total = Math.addExact(total, file.sizeBytes)
                        done = Math.addExact(done, bytes)
                    } else if (bytes != 0L) unsupported()
                }
                if (total != row.totalBytes || done != row.completedBytes) unsupported()
            } else if (files.any { it.completedBytes != 0L }) unsupported()
            confirm()
            files
        }

        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>,
            validateSnapshot: (List<ClientFile>) -> Boolean) {
            if (hasProgress || running || hash != row.infoHash || currentCoroutineContext()[ClientOperationWriteBoundary] == null ||
                currentCoroutineContext()[RemoteWriteOwnerFence] == null) unsupported()
            confirm()
            read.select(row, priorities, { files -> files.all { it.completedBytes == 0L } && validateSnapshot(files) },
                beforeDispatch = { expected ->
                    confirm()
                    verifySelection(expected)
                })
        }

        private suspend fun verifySelection(expected: List<ClientFile>, desired: State = State.PAUSED) {
            // The full queue check takes multiple RPCs. Recheck sibling choices after it.
            val (state, status) = selectedStatus(row, fileStatusKeys)
            val facts = fileFacts(status.optJSONArray("files"), row.reportedDirectory + "/")
            if (state != desired || status.opt("following") != parent || status.has("followedBy") ||
                desired == State.PAUSED && status.opt("completedLength") != row.completedBytes.toString() ||
                completedSelection && status.opt("seeder") != "true" ||
                hasProgress && (status.exactCounter("totalLength") != row.totalBytes ||
                    status.exactCounter("completedLength") < row.completedBytes) || facts.size != expected.size || facts.indices.any { i ->
                    val file = expected[i]
                    val seen = facts[i]
                    file.path != seen.path || file.sizeBytes != seen.sizeBytes || desired == State.PAUSED && seen.completedBytes != file.completedBytes ||
                        hasProgress && seen.completedBytes < requireNotNull(file.completedBytes) ||
                        completedSelection && !seen.wanted && seen.completedBytes != 0L ||
                        seen.wanted != (file.priority == ClientFilePriority.NORMAL)
                } || !ownerCurrent() || sessionId() != process) unsupported()
        }

        val running get() = row.state == State.ACTIVE
        private val dispatched = java.util.concurrent.atomic.AtomicBoolean()
        val stateRequested get() = dispatched.get()

        private suspend fun safePayloadOptions(): Boolean {
            val options = result(Method.JOB_OPTIONS, row.gid) as? JSONObject ?: return false
            return options.opt("allow-overwrite") == "false" && options.opt("bt-remove-unselected-file") == "false" &&
                options.opt("bt-seed-unverified") == "false" && options.opt("check-integrity") == "true" &&
                (!completedSelection || options.opt("bt-hash-check-seed") == "true")
        }

        /** Pause needs no file consent. Start must carry the complete list the person just saw. */
        suspend fun changePayload(review: List<ClientFile>?): ClientOperationOutcome {
            val hash = row.infoHash
            val start = review != null
            fun refused() = ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.check_the_magnet_files_safety_options_and",
                "Check the magnet files, safety options and idle queue"))
            val context = currentCoroutineContext()
            val boundary = context[ClientOperationWriteBoundary] ?: return refused()
            if (context[RemoteWriteOwnerFence] == null || start == running || dispatched.get()) return refused()
            var sent = false
            try {
                return withTimeout(40_000) {
                    verifyEndpoint()
                    confirm()
                    if (review != null) {
                        if (review.none { it.priority == ClientFilePriority.NORMAL } || files(hash) != review)
                            return@withTimeout refused()
                        if (!safePayloadOptions()) return@withTimeout refused()
                    }
                    val inventory = confirm()
                    if (inventory.nonTorrentCount != 0 || inventory.torrents.any {
                            it.state == State.WAITING || start && it.state == State.ACTIVE
                        }) return@withTimeout refused()
                    if (review != null) {
                        verifySelection(review)
                        if (!safePayloadOptions()) return@withTimeout refused()
                    }
                    checkProcessForRead()
                    if (!ownerCurrent() || !dispatched.compareAndSet(false, true)) return@withTimeout refused()
                    boundary.beforeWrite()
                    sent = true
                    if (result(if (start) Method.RESUME else Method.PAUSE, row.gid) != row.gid)
                        throw IOException(tr("rpc.aria2_rpc.unexpected_payload_reply", "Unexpected payload reply"))
                    repeat(10) {
                        kotlinx.coroutines.delay(500)
                        checkProcessForRead()
                        val fresh = readInventory(allowHandoff = true)
                        val observed = fresh.snapshot.torrents.single { it.gid == row.gid }
                        if (fresh.parents[parent] != row.gid || observed.infoHash != hash ||
                            observed.name != row.name || observed.reportedDirectory != directory)
                            throw IOException(tr("rpc.aria2_rpc.the_payload_changed", "The payload changed"))
                        val desired = if (start) State.ACTIVE else State.PAUSED
                        if (observed.state == desired) {
                            if (completedSelection && (observed.seeder != true || observed.totalBytes != row.totalBytes ||
                                    observed.completedBytes != row.completedBytes)) unsupported()
                            if (review != null) verifySelection(review, desired)
                            checkProcessForRead()
                            return@withTimeout ClientOperationOutcome.Verified(hash, observed.asClientTorrent())
                        }
                    }
                    ClientOperationOutcome.Pending(hash, null, tr("rpc.aria2_rpc.the_requested_payload_state_was_not_confirmed",
                        "The requested payload state was not confirmed"))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return if (sent) ClientOperationOutcome.Uncertain(hash, tr("rpc.aria2_rpc.check_the_payload_without_retrying",
                    "Check the payload without retrying")) else refused()
            }
        }

        private suspend fun checkProcessForRead() {
            RemoteWriteOwnerFence.check()
            if (!ownerCurrent() || sessionId() != process) unsupported()
        }

        private fun unsupported(): Nothing = throw ClientRefusedException(tr("rpc.aria2_rpc.review_the_current_magnet_payload",
            "Review the current magnet payload"))
        override suspend fun torrent(hash: String): ClientTorrent? = unsupported()
        override suspend fun torrents(): List<ClientTorrent> = unsupported()
        override suspend fun add(request: ClientAddRequest): Unit = unsupported()
        override suspend fun setStarted(hash: String, started: Boolean): Unit = unsupported()
        override suspend fun remove(hash: String, deleteData: Boolean): Unit = unsupported()
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = unsupported()
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = unsupported()
        override suspend fun recheck(hash: String): Unit = unsupported()
    }

    private class Submitted(
        val hash: String, val gid: String, val directory: String, val name: String?, val files: List<TorrentMetainfoFile>, val skipped: Set<Int>,
        val seeding: Map<String, String>,
        val used: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean()
    ) {
        /** A Start was requested. The files were confirmed before it, and their progress now moves between reads. */
        @Volatile var startRequested = false
    }

    /** Add-only authority. A fresh visit never resolves a prior Add by a bare hash. */
    inner class AddClient(val profileId: String, private val ownerCurrent: () -> Boolean) : TorrentClient {
        private fun checkOwner() {
            if (!ownerCurrent()) throw IOException(tr("rpc.aria2_rpc.reopen_aria2_add_after_the_account_changed",
                "Reopen aria2 Add after the account changed"))
        }

        override val kind = TorrentClientKind.ARIA2
        private var process: String? = null
        private var directory: String? = null
        @Volatile private var submitted: Submitted? = null

        private suspend fun checkProcess() {
            checkOwner()
            if (sessionId() != process) throw IOException(tr("rpc.aria2_rpc.aria2_restarted_reopen_add", "aria2 restarted. Reopen Add"))
            checkOwner()
        }

        override suspend fun session(): ClientSessionInfo = withTimeout(40_000) {
            checkOwner()
            verifyEndpoint()
            val id = sessionId()
            val options = result(Method.OPTIONS) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.missing_aria2_settings",
                "Missing aria2 settings"))
            val folder = options.exactFilePath("dir").takeIf(::posixPath)
                ?: throw IOException(tr("rpc.aria2_rpc.unsupported_aria2_default_folder", "Unsupported aria2 default folder"))
            if (process == null) {
                process = id
                directory = folder
            }
            if (process != id || directory != folder) throw IOException(tr("rpc.aria2_rpc.reopen_aria2_add", "Reopen aria2 Add"))
            checkProcess()
            ClientSessionInfo(kind, VERSION, folder,
                setOf(ClientCapability.ADD_TORRENT_FILE, ClientCapability.ADD_MAGNET, ClientCapability.ADD_STOPPED,
                    ClientCapability.ADD_TO_DIRECTORY, ClientCapability.ADD_WITH_FILE_CHOICES, ClientCapability.START_STOP),
                setOf(ClientFilePriority.NORMAL, ClientFilePriority.SKIP))
        }

        /** aria2 counts connected peers and web servers together. */
        override suspend fun connectedPeerCount(hash: String): Int? = withTimeout(40_000) {
            val row = current().torrents.singleOrNull { it.infoHash == hash && it.state == State.ACTIVE } ?: return@withTimeout null
            val status = result(Method.STATUS, row.gid, JSONArray(listOf("gid", "infoHash", "connections"))) as? JSONObject
            checkProcess()
            status?.takeIf { it.opt("gid") == row.gid && it.opt("infoHash") == hash }
                ?.exactCounter("connections")?.takeIf { it <= Int.MAX_VALUE }?.toInt()
        }

        private suspend fun current(): Snapshot {
            checkProcess()
            val snapshot = readInventory(allowHandoff = true).snapshot
            checkProcess()
            return snapshot
        }

        /** A new visit first identifies the running process, which every later read is then held to. */
        override suspend fun torrent(hash: String): ClientTorrent? {
            if (process == null) session()
            return readRegistration(hash).first
        }

        /** Every job aria2 holds, to compare with a snapshot. It grants no authority over any of them. */
        suspend fun listed(): List<ClientTorrent> = withTimeout(40_000) { current().torrents.map { it.asClientTorrent() } }

        /** This Add's `torrents()` stays unsupported; suggestions need only the reported folders. */
        override suspend fun transferFolders(): List<String?> =
            withTimeout(40_000) { current().torrents.map { it.reportedDirectory } }

        // Universal Add uses zero-based metainfo indices, independent of Details' native file numbering.
        override suspend fun files(hash: String): List<ClientFile> = readRegistration(hash).second
            ?: throw IOException(tr("rpc.aria2_rpc.review_the_submitted_aria2_registration", "Review the submitted aria2 registration"))

        /** The magnet, or the payload aria2 lists in its place as soon as the metadata is here. */
        private suspend fun startedMagnet(sent: Submitted): ClientTorrent? {
            checkProcess()
            val now = readInventory(allowHandoff = true)
            checkProcess()
            val row = now.snapshot.torrents.singleOrNull { it.infoHash == sent.hash } ?: return null
            if (row.reportedDirectory != sent.directory || row.gid != sent.gid && now.parents[sent.gid] != row.gid)
                throw IOException(tr("rpc.aria2_rpc.the_aria2_registration_changed", "The aria2 registration changed"))
            return row.asClientTorrent()
        }

        private suspend fun readRegistration(hash: String, requireIdle: Boolean = false): Pair<ClientTorrent?, List<ClientFile>?> =
            withTimeout(40_000) {
            submitted?.takeIf { it.hash == hash && it.name == null && it.startRequested }?.let { return@withTimeout startedMagnet(it) to null }
            val inventory = current()
            if (requireIdle && (inventory.nonTorrentCount != 0 || inventory.torrents.any {
                    it.state == State.ACTIVE || it.state == State.WAITING
                })) throw IOException(tr("rpc.aria2_rpc.review_the_aria2_queue", "Review the aria2 queue"))
            val rows = inventory.torrents
            val row = rows.singleOrNull { it.infoHash == hash }
            val sent = submitted?.takeIf { it.hash == hash }
            if (sent != null && (row != null && row.gid != sent.gid ||
                    rows.any { it.gid == sent.gid && it.infoHash != hash }))
                throw IOException(tr("rpc.aria2_rpc.the_aria2_registration_changed", "The aria2 registration changed"))
            if (sent != null && sent.name == null) {
                if (row == null || !row.metadataPending || row.state != State.PAUSED || row.reportedDirectory != sent.directory)
                    throw IOException(tr("rpc.aria2_rpc.aria2_did_not_confirm_the_paused_magnet", "aria2 did not confirm the paused magnet"))
                val options = result(Method.JOB_OPTIONS, sent.gid) as? JSONObject
                if (options == null || magnetOptions.any { (key, value) -> options.opt(key) != value })
                    throw IOException(tr("rpc.aria2_rpc.aria2_did_not_confirm_metadata_settings", "aria2 did not confirm metadata settings"))
                confirmSeeding(sent, options)
                checkProcess()
                return@withTimeout row.asClientTorrent() to null
            }
            val verifiedFiles = if (sent != null && row != null) {
                if (row.metadataPending || row.name != sent.name || row.reportedDirectory != sent.directory)
                    throw IOException(tr("rpc.aria2_rpc.the_aria2_name_or_folder_changed", "The aria2 name or folder changed"))
                if (sent.seeding.isNotEmpty()) confirmSeeding(sent, result(Method.JOB_OPTIONS, sent.gid) as? JSONObject)
                if (sent.startRequested) {
                    checkProcess()
                    return@withTimeout row.asClientTorrent() to null
                }
                val files = inspectFiles(row, pausedOnly = sent.skipped.isNotEmpty())
                checkProcess()
                if (files.size != sent.files.size || files.indices.any { index ->
                        val expected = sent.files[index]
                        val observed = files[index]
                        observed.path != "${row.reportedDirectory}/${expected.path}" ||
                            observed.sizeBytes != expected.sizeBytes || observed.wanted != (index !in sent.skipped)
                    }) throw IOException(tr("rpc.aria2_rpc.aria2_did_not_confirm_all_reviewed_files",
                        "aria2 did not confirm all reviewed files"))
                files.mapIndexed { index, observed ->
                    ClientFile(index, sent.files[index].path, observed.sizeBytes, observed.completedBytes,
                        if (observed.wanted) ClientFilePriority.NORMAL else ClientFilePriority.SKIP)
                }
            } else null
            row?.asClientTorrent() to verifiedFiles
        }

        private fun confirmSeeding(sent: Submitted, options: JSONObject?) {
            if (sent.seeding.any { (key, value) -> options?.opt(key) != value })
                throw IOException(tr("rpc.aria2_rpc.aria2_did_not_confirm_the_seeding_limits", "aria2 did not confirm the seeding limits"))
        }

        /** aria2 reports the largest request it reads. It cannot be changed while aria2 runs. */
        private suspend fun requestLimit(): Long = (result(Method.OPTIONS) as? JSONObject)
            ?.takeIf { it.has("rpc-max-request-size") }?.exactCounter("rpc-max-request-size") ?: DEFAULT_REQUEST_BYTES

        private suspend fun seedingOptions(limits: ClientSeedingLimits?): Map<String, String> {
            limits ?: return emptyMap()
            seedingRefusal(limits)?.let { throw ClientRefusedException(it) }
            // aria2 has no "no time limit" value, so a daemon-wide seed time cannot be lifted for one job.
            if (limits.seconds == null) {
                val defaults = result(Method.OPTIONS) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.missing_aria2_settings",
                    "Missing aria2 settings"))
                if (defaults.has(Aria2Limit.SEED_TIME.key)) throw ClientRefusedException(
                    tr("rpc.aria2_rpc.aria2_has_a_seed_time_for_every",
                        "aria2 has a seed time for every transfer. Choose a rule with a time limit or change it in aria2"))
            }
            return seedingWire(limits)
        }

        /** The registration this Add created, for records that must follow exactly this job. */
        fun registration(hash: String): String? = submitted?.takeIf { it.hash == hash }?.gid

        suspend fun reviewHeldSelection(hash: String, running: Boolean = false): HeldSelection? = withTimeout(40_000) {
            checkOwner()
            verifyEndpoint()
            val id = sessionId()
            val fresh = readInventory(allowHandoff = true)
            val row = fresh.snapshot.torrents.singleOrNull { it.infoHash == hash } ?: return@withTimeout null
            val parent = fresh.parents.entries.singleOrNull { it.value == row.gid }?.key ?: return@withTimeout null
            if (row.state != (if (running) State.ACTIVE else State.PAUSED) || row.metadataPending ||
                !running && row.completedBytes > 0L && row.seeder != (row.completedBytes == row.totalBytes) ||
                !validAddFolder(row.reportedDirectory) || !canInspectFiles(row)) return@withTimeout null
            HeldSelection(profileId, id, parent, row, RegistrationRead(id, fresh.snapshot), ownerCurrent)
                .also { it.confirm() }
        }

        // Bind the complete reported tiers in memory only. Never display paths or retain passkeys.
        private suspend fun metadataTrackers(row: Torrent): Pair<String, List<String>> {
            val status = result(Method.STATUS, row.gid, keys) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.missing_metadata_job",
                "Missing metadata job"))
            val bt = status.optJSONObject("bittorrent")
            if (bt == null || bt.has("info") || status.opt("gid") != row.gid || status.opt("dir") != row.reportedDirectory ||
                status.opt("infoHash") != row.infoHash || status.opt("status") != "paused" || status.has("following") ||
                status.has("followedBy") || status.opt("numPieces") != "0" || status.opt("completedLength") != "0" ||
                status.opt("totalLength") != "0" || status.opt("seeder") != "false") throw IOException(tr("rpc.aria2_rpc.check_the_paused_magnet",
                    "Check the paused magnet"))
            val tiers = bt.optJSONArray("announceList") ?: throw IOException(tr("rpc.aria2_rpc.missing_tracker_report",
                "Missing tracker report"))
            val hosts = ReportedRuleHosts.aria(tiers) ?: throw IOException(tr("rpc.aria2_rpc.unsupported_tracker_report",
                "Unsupported tracker report"))
            return tiers.toString() to hosts
        }

        /** A fresh review of one parent. Pause and resume grants are disjoint and single-use. */
        inner class MetadataReview internal constructor(private val row: Torrent, private val trackers: Pair<String, List<String>>?) {
            val running get() = row.state == State.ACTIVE
            val hosts get() = trackers?.second.orEmpty()
            val gid get() = row.gid
            val folder get() = row.reportedDirectory
            val hash get() = row.infoHash
            private val used = java.util.concurrent.atomic.AtomicBoolean()
            val available get() = !used.get() && ownerCurrent()

            internal suspend fun confirm(): State {
                val inventory = current()
                val observed = inventory.torrents.single { it.gid == gid }
                if (!row.metadataPending || row.state !in setOf(State.ACTIVE, State.PAUSED) ||
                    observed.stableRegistration().copy(state = row.state, waitingPosition = row.waitingPosition) != row ||
                    inventory.nonTorrentCount != 0 || inventory.torrents.any { it.state == State.WAITING || !running && it.state == State.ACTIVE })
                    throw IOException(tr("rpc.aria2_rpc.check_the_active_magnet_and_queue", "Check the active magnet and queue"))
                val options = result(Method.JOB_OPTIONS, gid) as? JSONObject
                if (options == null || magnetOptions.any { (key, value) -> options.opt(key) != value })
                    throw IOException(tr("rpc.aria2_rpc.check_metadata_settings", "Check metadata settings"))
                if (!running && (observed != row || options.has("bt-tracker") || options.has("bt-exclude-tracker") ||
                        metadataTrackers(row) != trackers)) throw IOException(tr("rpc.aria2_rpc.review_the_paused_metadata_sources",
                            "Review the paused metadata sources"))
                checkProcess()
                return observed.state
            }

            suspend fun change(): ClientOperationOutcome {
                if (!running) return requestMetadata(Submitted(hash, gid, folder, null, emptyList(), emptySet(), emptyMap(), used)) {
                    available && confirm() == State.PAUSED && confirm() == State.PAUSED
                }
                fun refused() = ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.review_the_active_metadata_job_again",
                    "Review the active metadata job again"))
                val context = currentCoroutineContext()
                val boundary = context[ClientOperationWriteBoundary] ?: return refused()
                if (context[RemoteWriteOwnerFence] == null || !available) return refused()
                var sent = false
                return try {
                    withTimeout(40_000) {
                        session()
                        if (confirm() != State.ACTIVE || confirm() != State.ACTIVE) return@withTimeout refused()
                        RemoteWriteOwnerFence.check()
                        if (!ownerCurrent() || !used.compareAndSet(false, true)) return@withTimeout refused()
                        boundary.beforeWrite()
                        sent = true
                        if (result(Method.PAUSE, gid) != gid) throw IOException(tr("rpc.aria2_rpc.unexpected_pause_reply",
                            "Unexpected pause reply"))
                        repeat(10) {
                            kotlinx.coroutines.delay(500)
                            RemoteWriteOwnerFence.check()
                            if (confirm() == State.PAUSED && confirm() == State.PAUSED) {
                                RemoteWriteOwnerFence.check()
                                return@withTimeout ClientOperationOutcome.Verified(hash, null)
                            }
                        }
                        ClientOperationOutcome.Pending(hash, null, tr("rpc.aria2_rpc.metadata_pause_unconfirmed",
                            "Metadata pause unconfirmed"))
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (sent) ClientOperationOutcome.Uncertain(hash, tr("rpc.aria2_rpc.check_metadata_without_retrying",
                        "Check metadata without retrying")) else refused()
                }
            }
        }

        suspend fun reviewMetadata(hash: String, running: Boolean): MetadataReview? = withTimeout(40_000) {
            session()
            val expected = if (running) State.ACTIVE else State.PAUSED
            val row = current().torrents.singleOrNull { it.infoHash == hash && it.metadataPending && it.state == expected }
                ?: return@withTimeout null
            MetadataReview(row, if (running) null else metadataTrackers(row)).takeIf { it.confirm() == expected }
        }

        fun canResolve(hash: String) = submitted?.let { it.hash == hash && it.name == null && !it.used.get() && !it.startRequested } == true

        /** One explicit continuation of this Add. Never unpause the linked payload or a restored GID. */
        suspend fun resolveMetadata(hash: String): ClientOperationOutcome {
            val sent = submitted?.takeIf { canResolve(hash) && it.hash == hash && it.name == null }
                ?: return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.check_the_paused_magnet_in_aria2",
                    "Check the paused magnet in aria2"))
            return requestMetadata(sent) {
                readRegistration(hash, requireIdle = true).first?.runState == ClientRunState.STOPPED && submitted === sent
            }
        }

        private suspend fun requestMetadata(sent: Submitted, eligible: suspend () -> Boolean): ClientOperationOutcome {
            val hash = sent.hash
            fun refused() = ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.check_the_paused_magnet_in_aria2",
                "Check the paused magnet in aria2"))
            val context = currentCoroutineContext()
            val boundary = context[ClientOperationWriteBoundary] ?: return refused()
            if (sent.used.get() || context[RemoteWriteOwnerFence] == null) return refused()
            var sentRequest = false
            try {
                return withTimeout(40_000) {
                    session()
                    if (!eligible() || !sent.used.compareAndSet(false, true)) return@withTimeout refused()
                    RemoteWriteOwnerFence.check()
                    checkOwner()
                    boundary.beforeWrite()
                    sentRequest = true
                    if (result(Method.RESUME, sent.gid) != sent.gid) throw IOException(tr("rpc.aria2_rpc.unconfirmed_metadata_request",
                        "Unconfirmed metadata request"))
                    val fields = JSONArray(listOf("gid", "status", "infoHash", "dir"))
                    repeat(24) {
                        kotlinx.coroutines.delay(1_000)
                        RemoteWriteOwnerFence.check()
                        checkOwner()
                        val parent = result(Method.STATUS, sent.gid, fields) as? JSONObject
                        if (parent == null || parent.opt("gid") != sent.gid || parent.opt("infoHash") != hash ||
                            parent.opt("dir") != sent.directory) throw IOException(tr("rpc.aria2_rpc.the_magnet_registration_changed",
                                "The magnet registration changed"))
                        if (parent.opt("status") in setOf("active", "waiting", "paused")) return@repeat
                        checkProcess()
                        val fresh = readInventory(allowHandoff = true)
                        checkProcess()
                        val child = fresh.parents[sent.gid]
                        if (child != null) {
                            val row = fresh.snapshot.torrents.single { it.gid == child }
                            if (row.infoHash != hash || row.state != State.PAUSED || row.metadataPending ||
                                row.reportedDirectory != sent.directory || row.completedBytes != 0L)
                                throw IOException(tr("rpc.aria2_rpc.review_the_payload_in_aria2", "Review the payload in aria2"))
                            val again = readInventory(allowHandoff = true)
                            checkProcess()
                            val confirmed = again.snapshot.torrents.single { it.gid == child }
                            if (again.parents[sent.gid] != child || confirmed.stableRegistration() != row.stableRegistration() ||
                                confirmed.completedBytes != 0L)
                                throw IOException(tr("rpc.aria2_rpc.the_payload_registration_changed", "The payload registration changed"))
                            return@withTimeout ClientOperationOutcome.Verified(hash, row.asClientTorrent())
                        }
                        if (fresh.snapshot.torrents.none { it.gid == sent.gid && it.infoHash == hash &&
                                it.metadataPending && it.reportedDirectory == sent.directory })
                            throw IOException(tr("rpc.aria2_rpc.the_magnet_registration_changed", "The magnet registration changed"))
                    }
                    ClientOperationOutcome.Pending(hash, null, tr("rpc.aria2_rpc.check_metadata_in_transfers",
                        "Check metadata in Transfers"))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return if (sentRequest) ClientOperationOutcome.Uncertain(hash, tr("rpc.aria2_rpc.check_metadata_in_transfers",
                    "Check metadata in Transfers")) else refused()
            }
        }

        /** A new session can only report membership, never attest an earlier metadata request. */
        suspend fun metadataMembership(hash: String): Boolean {
            checkOwner()
            val listed = inspectForCatalog().snapshot.torrents.any { it.infoHash == hash }
            checkOwner()
            return listed
        }

        fun ownsAttempt(hash: String) = submitted?.hash == hash

        override suspend fun add(request: ClientAddRequest) = withTimeout(40_000) {
            if (request.startNow || request.filePriorities.isNotEmpty()) unsupported()
            val source = request.source
            if (source is ClientAddSource.Magnet) {
                if (request.hasFileChoices || magnetRefusal(source) != null) unsupported()
                val folder = request.directory ?: directory ?: unsupported()
                if (!validAddFolder(folder)) unsupported()
                session()
                val before = current()
                if (before.torrents.any { it.infoHash == source.infoHash } ||
                    before.torrents.size + before.nonTorrentCount >= MAX_JOBS)
                    throw ClientRefusedException(tr("rpc.aria2_rpc.aria2_already_has_this_transfer_or_its",
                        "aria2 already has this transfer or its inventory is full"))
                val seeding = seedingOptions(request.seeding)
                val gid = UUID.randomUUID().toString().replace("-", "").take(16)
                val options = JSONObject(magnetOptions).put("gid", gid).put("pause", "true").put("dir", folder)
                seeding.forEach { (key, value) -> options.put(key, value) }
                RemoteWriteOwnerFence.check()
                checkOwner()
                submitted = Submitted(source.infoHash, gid, folder, null, emptyList(), emptySet(), seeding)
                if (result(Method.MAGNET, JSONArray().put(source.uri), options) != gid)
                    throw IOException(tr("rpc.aria2_rpc.unexpected_aria2_magnet_reply", "Unexpected aria2 magnet reply"))
                checkProcess()
                return@withTimeout
            }
            val file = source as? ClientAddSource.TorrentFile ?: unsupported()
            addRefusal(file)?.let { throw ClientRefusedException(it) }
            val bytes = file.bytes
            val preview = file.preview
            val expected = preview.files.ifEmpty { listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, false)) }
            val skipped = request.skippedFiles.toMap()
            if (!ClientFileLayout.reviewMatches(preview, skipped) || skipped.size >= expected.size)
                throw ClientRefusedException(tr("rpc.aria2_rpc.review_the_file_paths_and_keep_at",
                    "Review the file paths and keep at least one file selected"))
            val default = directory ?: unsupported()
            val folder = request.directory ?: default
            if (!validAddFolder(folder)) throw ClientRefusedException(tr("rpc.aria2_rpc.enter_an_exact_absolute_unix_folder",
                "Enter an exact absolute Unix folder"))
            if (expected.any { !posixPath("$folder/${it.path}") }) unsupported()
            session()
            val before = current()
            if (before.torrents.any { it.infoHash == file.infoHash } ||
                before.torrents.size + before.nonTorrentCount >= MAX_JOBS)
                throw ClientRefusedException(tr("rpc.aria2_rpc.aria2_already_has_this_transfer_or_its",
                    "aria2 already has this transfer or its inventory is full"))
            val seeding = seedingOptions(request.seeding)
            // Assign the GID before dispatch so a lost reply can never adopt another registration.
            val gid = UUID.randomUUID().toString().replace("-", "").take(16)
            val options = JSONObject().put("gid", gid).put("pause", "true").put("dir", folder)
                .put("rpc-save-upload-metadata", "false")
            if (skipped.isNotEmpty()) {
                val wanted = expected.indices.filterNot(skipped::containsKey)
                options.put("bt-remove-unselected-file", "false")
                options.put("select-file", wanted.joinToString(",") { (it + 1).toString() })
            }
            seeding.forEach { (key, value) -> options.put(key, value) }
            val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
            // The JSON writer escapes each slash. aria2 cuts the connection above its own limit, so nothing is sent then.
            val sending = encoded.length.toLong() + encoded.count { it == '/' } + options.toString().length + 1_024
            val accepted = requestLimit()
            if (sending > accepted) throw ClientRefusedException(
                tr("rpc.aria2_rpc.this_torrent_needs_a_request_of_kib",
                    "This .torrent needs a request of {sending} KiB. aria2 takes {accepted} KiB. Raise rpc-max-request-size where " +
                    "aria2 is started",
                    sending / 1024 + 1, accepted / 1024))
            RemoteWriteOwnerFence.check()
            checkOwner()
            submitted = Submitted(file.infoHash, gid, folder, preview.name, expected, skipped.keys, seeding)
            if (result(Method.ADD, encoded, JSONArray(), options) != gid)
                throw IOException(tr("rpc.aria2_rpc.unexpected_aria2_add_reply", "Unexpected aria2 Add reply"))
            checkProcess()
        }

        private fun unsupported(): Nothing = throw ClientRefusedException(tr("rpc.aria2_rpc.use_a_paused_v1_magnet_or_document",
            "Use a paused v1 magnet or document in an absolute aria2 folder"))
        override suspend fun torrents(): List<ClientTorrent> = unsupported()
        override fun startsAfterStoppedAdd(source: ClientAddSource) = true

        /** Starts only the job this Add registered and confirmed. aria2 runs it, or lets it wait behind its own limit. */
        private fun canStartMagnet(sent: Submitted) = sent.name == null && !sent.startRequested && !sent.used.get()

        /**
         * The requested Start of the magnet this Add registered: aria2 fetches its metadata and goes on with all its files.
         * The magnet was added to stop before its files, so that is switched off, read back, and only then is it resumed.
         */
        private suspend fun startMagnet(sent: Submitted) {
            checkProcess()
            val rows = readInventory(allowHandoff = true).snapshot.torrents
            checkProcess()
            if (rows.none { it.gid == sent.gid && it.infoHash == sent.hash && it.metadataPending && it.state == State.PAUSED })
                throw ClientRefusedException(tr("rpc.aria2_rpc.the_aria2_registration_changed", "The aria2 registration changed"))
            if (rows.any { it.state == State.WAITING }) throw ClientRefusedException(tr("rpc.aria2_rpc.other_aria2_jobs_are_waiting",
                "Other aria2 jobs are waiting"))
            RemoteWriteOwnerFence.check()
            checkOwner()
            sent.startRequested = true
            if (result(Method.CHANGE_OPTION, sent.gid, JSONObject().put(PAUSE_METADATA, "false")) != "OK" ||
                (result(Method.JOB_OPTIONS, sent.gid) as? JSONObject)?.opt(PAUSE_METADATA) != "false")
                throw IOException(tr("rpc.aria2_rpc.aria2_did_not_confirm_metadata_settings", "aria2 did not confirm metadata settings"))
            checkProcess()
            RemoteWriteOwnerFence.check()
            if (result(Method.RESUME, sent.gid) != sent.gid) throw IOException(tr("rpc.aria2_rpc.unconfirmed_start", "Unconfirmed Start"))
        }

        override suspend fun setStarted(hash: String, started: Boolean) {
            val sent = submitted?.takeIf { it.hash == hash && it.name != null && !it.startRequested }
            if (started) submitted?.takeIf(::canStartMagnet)?.takeIf { it.hash == hash }?.let { return startMagnet(it) }
            if (!started || sent == null) unsupported()
            checkProcess()
            // Paused magnets beside it have no part in this.
            val read = RegistrationRead(requireNotNull(process), readInventory(allowHandoff = true).snapshot)
            checkProcess()
            val row = read.snapshot.torrents.singleOrNull { it.gid == sent.gid && it.infoHash == hash && it.state == State.PAUSED }
                ?: throw ClientRefusedException(tr("rpc.aria2_rpc.the_aria2_registration_changed", "The aria2 registration changed"))
            val admission = if (read.snapshot.torrents.none { it.state == State.ACTIVE }) null else try { read.admission(row) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { throw ClientRefusedException(tr("rpc.aria2_rpc.other_aria2_jobs_are_waiting",
                    "Other aria2 jobs are waiting")) }
            sent.startRequested = true
            // The shared workflow already crossed the write boundary for this one request.
            kotlinx.coroutines.withContext(ClientOperationWriteBoundary {}) {
                if (admission == null) read.change(row, start = true) else read.changeAdmission(row, admission)
            }
        }
        override suspend fun remove(hash: String, deleteData: Boolean): Unit = unsupported()
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>): Unit = unsupported()
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean): Unit = unsupported()
        override suspend fun recheck(hash: String): Unit = unsupported()
    }

    private suspend fun sessionId(): String =
        ((result(Method.SESSION) as? JSONObject)?.opt("sessionId") as? String)
            ?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_session",
                "Invalid aria2 session"))

    suspend fun inspectForLifecycle(): RegistrationRead = withTimeout(40_000) {
        verifyEndpoint()
        val before = sessionId()
        val inventory = readInventory(allowHandoff = true)
        if (sessionId() != before) throw IOException(tr("rpc.aria2_rpc.aria2_restarted_during_inventory",
            "aria2 restarted during inventory"))
        RegistrationRead(before, inventory.snapshot, linked = inventory.parents.values.toSet())
    }

    /**
     * What each torrent job has sent. aria2 has no total, and its run number is not kept or shown. It reports no received
     * bytes at all: completedLength is progress, which also grows when aria2 checks files that were already there.
     * uploadLength continues from the job's control file, but reads 0 until aria2 loads that when the job runs.
     */
    suspend fun jobTraffic(): ClientJobTraffic = withTimeout(40_000) {
        verifyEndpoint()
        val session = sessionId()
        val rows = readInventory(true).snapshot.torrents.filter { !it.metadataPending }
        if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.aria2_restarted_during_the_read", "aria2 restarted during the read"))
        val run = MessageDigest.getInstance("SHA-256").digest("traffic:$session".encodeToByteArray()).toHexString()
        ClientJobTraffic(run, rows.associate { row ->
            row.gid to row.uploadedBytes.takeUnless { row.state == State.PAUSED || row.state == State.WAITING }
        })
    }

    suspend fun reviewQueue(): QueueReview = withTimeout(40_000) {
        verifyEndpoint()
        val session = sessionId()
        QueueReview(queueBinding, readOrder(session), session)
    }

    /** Active jobs hold no place in this order. Their bytes and rates can change during review, their registrations cannot. */
    private suspend fun readOrder(session: String): Aria2WaitingQueue {
        suspend fun activeJobs() = try { jobs(Method.ACTIVE, setOf(State.ACTIVE), keys, allowHandoff = true) }
            catch (_: MetadataUnavailable) { null }
        fun seeds(active: List<Job>): Set<Torrent>? = active.map { job ->
            job.torrent?.takeIf { it.seeder == true && it.totalBytes != null && it.completedBytes == it.totalBytes }
                ?.stableRegistration() ?: return null
        }.toSet()
        fun registrations(active: List<Job>) = active.associate { it.gid to it.torrent?.infoHash }
        if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.aria2_restarted_before_queue_review",
            "aria2 restarted before queue review"))
        val first = activeJobs()
        val waiting = readWaitingQueue()
        val second = activeJobs()
        val ids = first?.let(::registrations)
        val hashes = ids?.values?.filterNotNull().orEmpty()
        val verified = first != null && second != null && ids == registrations(second) && ids?.size == waiting.activeCount &&
            hashes.distinct().size == hashes.size &&
            waiting.rows.none { row -> row.gid in ids || row.torrent?.infoHash?.let(hashes::contains) == true }
        if (sessionId() != session) throw IOException(tr("rpc.aria2_rpc.aria2_restarted_during_queue_review",
            "aria2 restarted during queue review"))
        if (waiting.activeCount == 0 && !verified) throw IOException(tr("rpc.aria2_rpc.aria2_activity_changed_during_queue_review",
            "aria2 activity changed during queue review"))
        if (!verified) return waiting
        val seeding = seeds(requireNotNull(first))?.takeIf { it == seeds(requireNotNull(second)) }
        return waiting.copy(activeSeeds = seeding.orEmpty(), active = ids)
    }

    suspend fun moveInWaitingQueue(review: QueueReview, row: Aria2WaitingQueue.Row,
        move: Aria2QueueMove): ClientOperationOutcome =
        moveInWaitingQueue(review, row, review.roster.target(review.roster.rows.indexOf(row) + 1, move) ?: 0)

    suspend fun moveInWaitingQueue(review: QueueReview, row: Aria2WaitingQueue.Row,
        target: Int): ClientOperationOutcome {
        val hash = row.torrent?.infoHash.orEmpty()
        if (review.binding !== queueBinding || hash.isEmpty())
            return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.review_this_authenticated_aria2_waiting_queue_again",
                "Review this authenticated aria2 waiting queue again."))
        val reviewed = review.roster
        val position = reviewed.rows.indexOf(row) + 1
        if (!reviewed.mayChange || position == 0 || target !in 1..reviewed.rows.size || position == target)
            return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.choose_a_different_position_in_the_waiting",
                "Choose a different position in the waiting queue."))
        val boundary = currentCoroutineContext()[ClientOperationWriteBoundary]
            ?: return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.a_queue_move_needs_an_authorized_receipt",
                "A queue move needs an authorized receipt."))
        var dispatched = false
        return try {
            verifyEndpoint()
            if (readOrder(review.session) != reviewed)
                return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.the_aria2_waiting_queue_changed_review_it",
                    "The aria2 waiting queue changed. Review it again."))
            val selected = result(Method.STATUS, row.gid, keys) as? JSONObject
            if (selected == null || waitingRow(selected) != row || readOrder(review.session) != reviewed)
                return ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.the_selected_aria2_registration_changed",
                    "The selected aria2 registration changed."))
            currentCoroutineContext().ensureActive()
            boundary.beforeWrite()
            dispatched = true
            val moved = response(Method.QUEUE_MOVE, authenticated = true, row.gid, target - 1, "POS_SET")
            if (exactWireInteger(moved.opt("result")) != (target - 1).toLong())
                return ClientOperationOutcome.Uncertain(hash, tr("rpc.aria2_rpc.aria2_did_not_confirm_the_requested_position",
                    "aria2 did not confirm the requested position."))
            if (readOrder(review.session) == reviewed.moved(row, target)) ClientOperationOutcome.Verified(hash, null)
            else ClientOperationOutcome.Pending(hash, null, tr("rpc.aria2_rpc.the_full_aria2_waiting_queue_differed_from",
                "The full aria2 waiting queue differed from the reviewed order."))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched) ClientOperationOutcome.Uncertain(hash, tr("rpc.aria2_rpc.the_aria2_queue_order_could_not_be",
                "The aria2 queue order could not be verified."))
            else ClientOperationOutcome.Refused(hash, tr("rpc.aria2_rpc.could_not_confirm_the_exact_aria2_waiting",
                "Could not confirm the exact aria2 waiting queue."))
        }
    }

    private suspend fun readWaitingQueue(): Aria2WaitingQueue {
        suspend fun rows(): List<Aria2WaitingQueue.Row> {
            val raw = result(Method.WAITING, 0, MAX_JOBS + 1, keys) as? JSONArray
                ?: throw IOException(tr("rpc.aria2_rpc.the_exact_aria2_waiting_list_is_unavailable",
                    "The exact aria2 waiting list is unavailable"))
            if (raw.length() > MAX_JOBS) throw IOException(tr("rpc.aria2_rpc.the_aria2_waiting_list_exceeds_the_review",
                "The aria2 waiting list exceeds the review limit"))
            return List(raw.length()) { waitingRow(raw.getJSONObject(it)) }
        }
        val before = counts()
        val waiting = rows()
        if (waiting.size != before.waiting || waiting.map { it.gid }.toSet().size != waiting.size ||
            waiting.mapNotNull { it.torrent?.infoHash }.let { it.toSet().size != it.size } ||
            waiting != rows() || counts() != before) throw IOException(tr("rpc.aria2_rpc.the_aria2_waiting_list_changed_during_the",
                "The aria2 waiting list changed during the read"))
        return Aria2WaitingQueue(before.active, before.stopped, waiting)
    }

    private fun waitingRow(row: JSONObject): Aria2WaitingQueue.Row {
        val gid = (row.opt("gid") as? String)?.takeIf { GID.matches(it) && it != "0000000000000000" }
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_waiting_gid", "Invalid aria2 waiting GID"))
        val state = when (row.opt("status")) {
            "waiting" -> State.WAITING
            "paused" -> State.PAUSED
            else -> throw IOException(tr("rpc.aria2_rpc.unrecognized_aria2_waiting_state", "Unrecognized aria2 waiting state"))
        }
        // A magnet without metadata keeps its place in the list, but nothing here can move or start it.
        val magnet = row.optJSONObject("bittorrent")?.has("info") == false && row.opt("numPieces") == "0" &&
            (row.opt("infoHash") as? String)?.let(INFOHASH::matches) == true
        val torrent = if (!magnet && (row.has("bittorrent") || row.has("infoHash"))) torrent(row, gid, state) else null
        val directory = row.exactFilePath("dir").takeIf { it.length <= 4096 && it.none(Char::isISOControl) }
            ?: throw IOException(tr("rpc.aria2_rpc.the_aria2_waiting_directory_is_unavailable",
                "The aria2 waiting directory is unavailable"))
        val total = row.exactCounter("totalLength")
        val completed = row.exactCounter("completedLength")
        if (completed > total) throw IOException(tr("rpc.aria2_rpc.inconsistent_aria2_waiting_bytes", "Inconsistent aria2 waiting bytes"))
        return Aria2WaitingQueue.Row(gid, torrent, state, directory, total, completed, row.exactCounter("uploadLength"))
    }

    fun canInspectFiles(torrent: Torrent): Boolean = torrent.state != State.REMOVED &&
        (torrent.reportedDirectory == "/" || posixPath(torrent.reportedDirectory.removeSuffix("/")))

    suspend fun inspectFiles(reviewed: Torrent, pausedOnly: Boolean = false): List<FileFact> = withTimeout(40_000) {
        if (!canInspectFiles(reviewed)) throw IOException(tr("rpc.aria2_rpc.select_an_identified_aria2_torrent_with_a",
            "Select an identified aria2 torrent with a POSIX path"))
        verifyReviewedTorrent(reviewed)
        verifyEndpoint()
        val prefix = reviewed.reportedDirectory.trimEnd('/') + "/"
        suspend fun observe(): Pair<State, List<FileFact>> {
            val (state, status) = selectedStatus(reviewed, fileStatusKeys)
            if (pausedOnly && state != State.PAUSED) throw ClientRefusedException(tr("rpc.aria2_rpc.refresh_this_paused_aria2_job",
                "Refresh this paused aria2 job"))
            return state to fileFacts(status.optJSONArray("files"), prefix)
        }
        val before = observe()
        val files = fileFacts(result(Method.FILES, reviewed.gid) as? JSONArray, prefix)
        val after = observe()
        if (before != after || files != before.second) throw IOException(tr("rpc.aria2_rpc.the_aria2_file_report_changed_during_the",
            "The aria2 file report changed during the read"))
        files
    }

    fun canInspectPieces(torrent: Torrent): Boolean = torrent.state != State.REMOVED

    suspend fun inspectPieces(reviewed: Torrent): ReportedPieceLayout = withTimeout(40_000) {
        if (!canInspectPieces(reviewed)) throw IOException(tr("rpc.aria2_rpc.select_a_current_aria2_torrent",
            "Select a current aria2 torrent"))
        verifyReviewedTorrent(reviewed)
        verifyEndpoint()
        val first = pieceFacts(selectedStatus(reviewed, pieceStatusKeys).second)
        val latest = pieceFacts(selectedStatus(reviewed, pieceStatusKeys).second)
        if (first.total != latest.total || first.nominalPieceBytes != latest.nominalPieceBytes)
            throw IOException(tr("rpc.aria2_rpc.the_aria2_piece_layout_changed_during_the",
                "The aria2 piece layout changed during the read"))
        latest
    }

    private fun pieceFacts(row: JSONObject): ReportedPieceLayout {
        val count = row.exactCounter("numPieces").takeIf { it in 1..MAX_PIECES }
            ?: throw IOException(tr("rpc.aria2_rpc.the_aria2_piece_count_is_unavailable_or",
                "The aria2 piece count is unavailable or exceeds its read limit"))
        val size = row.exactCounter("pieceLength").takeIf { it > 0 }
            ?: throw IOException(tr("rpc.aria2_rpc.the_aria2_nominal_piece_length_is_unavailable",
                "The aria2 nominal piece length is unavailable"))
        val field = row.opt("bitfield")
        if (field == null || field == "") return ReportedPieceLayout.unavailable(count.toInt(), size)
        val hex = (field as? String)?.takeIf { it.length.toLong() == 2 * ((count + 7) / 8) && HEX.matches(it) }
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_piece_field_encoding", "Invalid aria2 piece field encoding"))
        val bytes = hex.hexToByteArray()
        val tail = (count % 8).toInt()
        if (tail != 0 && (bytes.last().toInt() and ((1 shl (8 - tail)) - 1)) != 0)
            throw IOException(tr("rpc.aria2_rpc.invalid_aria2_piece_field_padding", "Invalid aria2 piece field padding"))
        // aria2 puts the first piece in each byte's high bit.
        for (index in bytes.indices) bytes[index] = (Integer.reverse(bytes[index].toInt()) ushr 24).toByte()
        return ReportedPieceLayout.fromLowBits(count.toInt(), size, bytes)
    }

    private fun verifyReviewedTorrent(reviewed: Torrent) {
        if (!GID.matches(reviewed.gid) || reviewed.gid == "0000000000000000" || !INFOHASH.matches(reviewed.infoHash))
            throw IOException(tr("rpc.aria2_rpc.select_an_exact_aria2_torrent", "Select an exact aria2 torrent"))
    }

    // Only the availability bit survives this read. A web seed URI may contain credentials.
    private fun hasWantedWebSeed(status: JSONObject): Boolean {
        val files = status.optJSONArray("files") ?: return false
        if (files.length() !in 1..MAX_FILES) return false
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            if (file.opt("selected") != "true") continue
            val sources = file.optJSONArray("uris") ?: continue
            for (j in 0 until sources.length()) {
                val uri = sources.optJSONObject(j)?.opt("uri") as? String ?: continue
                if (uri.startsWith("http://") || uri.startsWith("https://")) return true
            }
        }
        return false
    }

    private class OversizedReply : IOException(tr("rpc.aria2_rpc.aria2_response_exceeded_its_byte_limit",
        "aria2 response exceeded its byte limit"))

    private suspend fun selectedStatus(reviewed: Torrent, statusKeys: JSONArray): Pair<State, JSONObject> {
        val status = result(Method.STATUS, reviewed.gid, statusKeys) as? JSONObject
            ?: throw IOException(tr("rpc.aria2_rpc.the_selected_aria2_status_is_unavailable", "The selected aria2 status is unavailable"))
        val state = State.entries.firstOrNull { it.wire == status.opt("status") && it != State.REMOVED }
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_selected_job_state", "Invalid aria2 selected job state"))
        val current = torrent(status, reviewed.gid, state)
        if (status.opt("gid") != reviewed.gid || current.infoHash != reviewed.infoHash ||
            current.name != reviewed.name || current.reportedDirectory != reviewed.reportedDirectory) {
            throw IOException(tr("rpc.aria2_rpc.the_selected_aria2_torrent_changed", "The selected aria2 torrent changed"))
        }
        return state to status
    }

    private fun fileFacts(rows: JSONArray?, prefix: String): List<FileFact> {
        if (rows == null || rows.length() !in 1..MAX_FILES) throw IOException(tr("rpc.aria2_rpc.the_aria2_file_list_exceeds_its_read",
            "The aria2 file list exceeds its read limit or is unavailable"))
        val paths = HashSet<String>(rows.length())
        return List(rows.length()) { position ->
            val row = rows.optJSONObject(position) ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_file", "Invalid aria2 file"))
            val path = row.exactFilePath("path")
            val size = row.exactCounter("length")
            val completed = row.exactCounter("completedLength")
            val wanted = when (row.opt("selected")) {
                "true" -> true
                "false" -> false
                else -> throw IOException(tr("rpc.aria2_rpc.invalid_aria2_file_selection_state", "Invalid aria2 file selection state"))
            }
            if (row.exactCounter("index") != position + 1L || completed > size || !posixPath(path) ||
                !path.startsWith(prefix) || !paths.add(path)) throw IOException(tr("rpc.aria2_rpc.invalid_or_ambiguous_aria2_file_facts",
                    "Invalid or ambiguous aria2 file facts"))
            FileFact(path, size, completed, wanted)
        }
    }

    private suspend fun verifyEndpoint() {
        // An HTTP success alone could be a proxy or a daemon that ignored the review secret.
        val anonymous = response(Method.VERSION, authenticated = false)
        val denial = anonymous.optJSONObject("error")
        if (anonymous.has("result") || exactWireInteger(denial?.opt("code")) != 1L ||
            denial?.opt("message") != "Unauthorized") throw IOException(tr("rpc.aria2_rpc.aria2_did_not_require_its_rpc_secret",
                "aria2 did not require its RPC secret"))
        val version = result(Method.VERSION) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_version",
            "Invalid aria2 version"))
        val features = version.optJSONArray("enabledFeatures")
        if (version.opt("version") != VERSION || features == null ||
            !(0 until features.length()).any { features.opt(it) == "BitTorrent" })
            throw IOException(tr("rpc.aria2_rpc.verified_aria2_1_37_0_with_bittorrent", "Verified aria2 1.37.0 with BitTorrent is required"))
    }

    private suspend fun counts(): Counts {
        val observed = result(Method.COUNTS) as? JSONObject ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_inventory_count",
            "Invalid aria2 inventory count"))
        val active = observed.exactCount("numActive")
        val waiting = observed.exactCount("numWaiting")
        val stopped = observed.exactCount("numStopped")
        if (active + waiting + stopped > MAX_JOBS) throw IOException(tr("rpc.aria2_rpc.the_aria2_inventory_exceeds_its_read_limit",
            "The aria2 inventory exceeds its read limit"))
        return Counts(active, waiting, stopped)
    }

    private suspend fun jobs(method: Method, states: Set<State>, vararg args: Any, allowHandoff: Boolean = false): List<Job> {
        val rows = result(method, *args) as? JSONArray ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_inventory",
            "Invalid aria2 inventory"))
        if (rows.length() > MAX_JOBS) throw IOException(tr("rpc.aria2_rpc.the_aria2_inventory_exceeds_its_read_limit",
            "The aria2 inventory exceeds its read limit"))
        return List(rows.length()) { position ->
            val row = rows.optJSONObject(position) ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_job", "Invalid aria2 job"))
            val gid = (row.opt("gid") as? String)?.takeIf { GID.matches(it) && it != "0000000000000000" }
                ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_gid", "Invalid aria2 GID"))
            val state = states.firstOrNull { it.wire == row.opt("status") } ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_job_state",
                "Invalid aria2 job state"))
            val hasTorrentIdentity = row.has("bittorrent") || row.has("infoHash")
            if (state != State.REMOVED && row.optJSONObject("bittorrent")?.has("info") == false) {
                val hash = row.opt("infoHash") as? String
                if (hash != null && INFOHASH.matches(hash)) {
                    if (allowHandoff && state in setOf(State.PAUSED, State.ACTIVE, State.WAITING, State.ERROR) && !row.has("following") && !row.has("followedBy") &&
                        row.opt("numPieces") == "0" && row.opt("totalLength") == "0" &&
                        row.opt("completedLength") == "0" && row.opt("seeder") == "false") {
                        val directory = row.exactFilePath("dir").takeIf(::validAddFolder) ?: throw MetadataUnavailable(gid, hash)
                        return@List Job(gid, state, Torrent(gid, hash, tr("rpc.aria2_rpc.magnet_metadata_pending",
                            "Magnet · metadata pending"), directory,
                            state, false, null, 0, 0, 0, 0, metadataPending = true))
                    }
                    val payload = row.optJSONArray("followedBy")?.takeIf { it.length() == 1 }?.opt(0) as? String
                    if (!allowHandoff || state != State.COMPLETE || row.has("following") || payload == null)
                        throw MetadataUnavailable(gid, hash)
                    return@List Job(gid, state, null, payload = payload, metadataHash = hash)
                }
            }
            val torrent = if (hasTorrentIdentity && state != State.REMOVED) torrent(row, gid, state) else null
            if (torrent != null && row.has("followedBy")) throw IOException(tr("rpc.aria2_rpc.unexpected_aria2_payload_chain",
                "Unexpected aria2 payload chain"))
            val parent = if (torrent != null && row.has("following")) row.opt("following") as? String
                ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_metadata_link", "Invalid aria2 metadata link")) else null
            Job(gid, state, torrent, parent)
        }
    }

    private fun torrent(row: JSONObject, gid: String, state: State): Torrent {
        val info = row.optJSONObject("bittorrent")?.optJSONObject("info")
            ?: throw IOException(tr("rpc.aria2_rpc.aria2_bittorrent_metadata_is_incomplete", "aria2 BitTorrent metadata is incomplete"))
        val hash = (row.opt("infoHash") as? String)?.takeIf(INFOHASH::matches)
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_bittorrent_identity", "Invalid aria2 BitTorrent identity"))
        val name = (info.opt("name") as? String)?.takeIf { it.length in 1..1024 && it.none(Char::isISOControl) }
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_torrent_name", "Invalid aria2 torrent name"))
        val directory = row.exactFilePath("dir").takeIf { it.length <= 4096 && it.none(Char::isISOControl) }
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_reported_directory", "Invalid aria2 reported directory"))
        val seeder = when (row.opt("seeder")) {
            null -> null
            "true" -> true
            "false" -> false
            else -> throw IOException(tr("rpc.aria2_rpc.invalid_aria2_seeding_state", "Invalid aria2 seeding state"))
        }
        // A paused, unallocated Add can advertise zero before the daemon resolves its length.
        val total = row.exactCounter("totalLength").takeIf { it > 0 }
        val completed = row.exactCounter("completedLength")
        if (completed > 0 && (total == null || completed > total)) throw IOException(tr("rpc.aria2_rpc.invalid_aria2_completed_bytes",
            "Invalid aria2 completed bytes"))
        return Torrent(gid, hash, name, directory, state, seeder, total, completed, row.exactCounter("uploadLength"),
            row.exactCounter("downloadSpeed"), row.exactCounter("uploadSpeed"),
            ruleHosts = ReportedRuleHosts.aria(row.optJSONObject("bittorrent")?.optJSONArray("announceList")),
            magnetGid = row.opt("following") as? String)
    }

    data class PeerActivity(val connected: Int, val seeds: Int, val incoming: Int,
                            val sendingToUs: Int, val receivingFromUs: Int, val chokingUs: Int, val chokedByUs: Int)

    private fun peerActivity(peers: JSONArray): PeerActivity {
        fun JSONObject.flag(name: String) = when (opt(name)) {
            "true" -> 1
            "false" -> 0
            else -> throw IOException(tr("rpc.aria2_rpc.invalid_peer_flag", "Invalid peer flag"))
        }
        var seeds = 0
        var incoming = 0
        var sending = 0
        var receiving = 0
        var choking = 0
        var choked = 0
        for (index in 0 until peers.length()) {
            val peer = peers.optJSONObject(index) ?: throw IOException(tr("rpc.aria2_rpc.invalid_peer", "Invalid peer"))
            val port = peer.exactCounter("port")
            if (port > 65535) throw IOException(tr("rpc.aria2_rpc.invalid_peer_port", "Invalid peer port"))
            if (port == 0L) incoming++
            seeds += peer.flag("seeder")
            choking += peer.flag("peerChoking")
            choked += peer.flag("amChoking")
            if (peer.exactCounter("downloadSpeed") > 0) sending++
            if (peer.exactCounter("uploadSpeed") > 0) receiving++
        }
        return PeerActivity(peers.length(), seeds, incoming, sending, receiving, choking, choked)
    }

    private fun JSONObject.exactCounter(field: String): Long =
        (opt(field) as? String)?.takeIf(DECIMAL::matches)?.toLongOrNull()
            ?: throw IOException(tr("rpc.aria2_rpc.invalid_aria2_counter", "Invalid aria2 counter"))

    private fun JSONObject.exactCount(field: String): Int = exactCounter(field).takeIf { it <= MAX_JOBS }?.toInt()
        ?: throw IOException(tr("rpc.aria2_rpc.the_aria2_inventory_exceeds_its_read_limit", "The aria2 inventory exceeds its read limit"))

    private suspend fun result(method: Method, vararg args: Any): Any {
        val reply = response(method, authenticated = true, *args)
        if (reply.has("error") || reply.isNull("result")) throw SignInProblem(tr("rpc.aria2_rpc.aria2_refused_an_authenticated_read",
            "aria2 refused an authenticated read"))
        return reply.get("result")
    }

    private suspend fun response(method: Method, authenticated: Boolean, vararg args: Any): JSONObject {
        val id = UUID.randomUUID().toString()
        val params = JSONArray()
        if (authenticated) params.put("token:$token")
        args.forEach { params.put(it) }
        val message = JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("method", "aria2.${method.wire}").put("params", params)
        val reply = wire.exchange(endpoint, message.toString().encodeToByteArray())
        if (reply.status !in setOf(200, 400, 401) || reply.body.length > MAX_BODY)
            throw IOException(tr("rpc.aria2_rpc.unexpected_aria2_http_reply", "Unexpected aria2 HTTP reply"))
        val json = ExactRpcJson.objectBody(reply.body)
        if (json.opt("jsonrpc") != "2.0" || json.opt("id") != id ||
            json.has("result") == json.has("error") || (json.has("result") && reply.status != 200))
            throw IOException(tr("rpc.aria2_rpc.unexpected_aria2_reply_identity", "Unexpected aria2 reply identity"))
        return json
    }

    internal object HttpWire : Wire {
        private val json = "application/json".toMediaType()

        override suspend fun exchange(endpoint: URI, body: ByteArray): Reply = try {
            ClientRpcHttp.exchange(endpoint, "", "POST", body, json,
                mapOf("Accept" to "application/json"), timeoutMs = 5_000) { response ->
                val bytes = response.body.byteStream().readAtMost(MAX_BODY + 1)
                if (bytes.size > MAX_BODY) throw OversizedReply()
                // aria2 sends valid error envelopes on HTTP 400 and 401.
                Reply(response.code, bytes.decodeToString(throwOnInvalidSequence = true))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (large: OversizedReply) {
            throw large
        } catch (failure: Exception) {
            throw TransportFailure.wrap(tr("rpc.aria2_rpc.aria2_connection_or_response_could_not_be",
                "aria2 connection or response could not be verified"), failure)
        }
    }

    internal companion object {
        private const val PAUSE_METADATA = "pause-metadata"
        private val magnetOptions = mapOf(PAUSE_METADATA to "true", "bt-load-saved-metadata" to "false",
            "bt-save-metadata" to "false", "rpc-save-upload-metadata" to "false", "bt-metadata-only" to "false")

        fun magnetRefusal(source: ClientAddSource.Magnet): String? {
            val parts = source.uri.removePrefix("magnet:?").split('&')
            val topic = "xt=urn:btih:${source.infoHash}"
            return if (source.uri.encodeToByteArray().decodeToString() == source.uri &&
                source.uri.startsWith("magnet:?") && '#' !in source.uri && parts.count { it == topic } == 1 &&
                parts.all { it == topic || it.startsWith("dn=") || it.startsWith("tr=") }) null
            else tr("rpc.aria2_rpc.use_one_v1_magnet_with_only_an", "Use one v1 magnet with only an optional name and trackers.")
        }

        /** Why aria2 cannot hold these limits exactly, or null. */
        fun seedingRefusal(limits: ClientSeedingLimits): String? = when {
            limits.ratio != null && ratioHundredths(limits.ratio) == null -> tr("rpc.aria2_rpc.aria2_cannot_keep_this_seed_ratio_exactly",
                "aria2 cannot keep this seed ratio exactly")
            limits.seconds != null && (limits.seconds % 60 != 0L ||
                limits.seconds / 60 !in 1L..Aria2Limit.SEED_TIME.range.last) -> tr("rpc.aria2_rpc.aria2_seed_times_are_whole_minutes",
                    "aria2 seed times are whole minutes")
            limits.uploadBytesPerSecond != null &&
                limits.uploadBytesPerSecond !in 1L..Aria2TransferLimit.UPLOAD.maximum -> tr("rpc.aria2_rpc.aria2_cannot_keep_this_upload_limit",
                    "aria2 cannot keep this upload limit")
            else -> null
        }

        private fun ratioHundredths(ratio: java.math.BigDecimal): Long? = try {
            ratio.movePointRight(2).longValueExact().takeIf { it in 1L..Aria2Limit.SEED_RATIO.range.last }
        } catch (_: ArithmeticException) { null }

        // Without a ratio goal, 0 lifts aria2's own default of 1.0.
        private fun seedingWire(limits: ClientSeedingLimits) = buildMap {
            put(Aria2Limit.SEED_RATIO.key, Aria2Limit.SEED_RATIO.wire(limits.ratio?.let(::ratioHundredths) ?: 0L))
            limits.seconds?.let { put(Aria2Limit.SEED_TIME.key, (it / 60).toString()) }
            limits.uploadBytesPerSecond?.let { put(Aria2TransferLimit.UPLOAD.key, it.toString()) }
        }

        fun validAddFolder(path: String) = posixPath(path) && path == path.trim() &&
            path.encodeToByteArray().decodeToString() == path

        fun addRefusal(file: ClientAddSource.TorrentFile): String? = when {
            file.preview.fileCount > MAX_FILES -> tr("rpc.aria2_rpc.aria2_file_verification_supports_up_to_files",
                "aria2 file verification supports up to {maxFILES} files.",
                MAX_FILES)
            file.preview.files.any { it.padding } -> tr("rpc.aria2_rpc.aria2_cannot_verify_this_padding_layout",
                "aria2 cannot verify this padding layout.")
            else -> null
        }

        const val VERSION = "1.37.0"
        /** aria2's own default. */
        private const val DEFAULT_REQUEST_BYTES = 2_097_152L
        private const val MAX_JOBS = 512
        /** The file list of this many files with long paths stays inside [MAX_BODY]. */
        const val MAX_FILES = 5_000
        private const val MAX_PIECES = ReportedPieceMap.MAX_PIECES.toLong()
        private val HEX = Regex("[0-9A-Fa-f]+")
        private const val MAX_BODY = 8 * 1_048_576
        private val GID = Regex("[0-9a-f]{16}")
        private val INFOHASH = Regex("[0-9a-f]{40}")
        private val DECIMAL = Regex("0|[1-9][0-9]{0,18}")
        private val keys = JSONArray(listOf("gid", "status", "numPieces", "following", "followedBy", "bittorrent", "infoHash", "dir", "seeder", "totalLength",
            "completedLength", "uploadLength", "downloadSpeed", "uploadSpeed"))
        private val fileStatusKeys = JSONArray(keys.toString()).put("files")
        private val pieceStatusKeys = JSONArray(keys.toString()).put("pieceLength").put("bitfield")

        private fun posixPath(path: String): Boolean = path.length in 2..4096 && path.startsWith('/') &&
            path.none { it.isISOControl() || it == '\\' } &&
            path.substring(1).split('/').none { it.isEmpty() || it == "." || it == ".." }

        fun validateEndpoint(value: String): URI {
            require(value.length in 1..2048 && value.none(Char::isISOControl)) { tr("rpc.aria2_rpc.invalid_aria2_rpc_address",
                "Invalid aria2 RPC address") }
            val endpoint = try { URI(value) }
            catch (_: java.net.URISyntaxException) { throw IllegalArgumentException(tr("rpc.aria2_rpc.invalid_aria2_rpc_address",
                "Invalid aria2 RPC address")) }
            require(endpoint.rawPath == "/jsonrpc" && endpoint.userInfo == null && endpoint.rawQuery == null &&
                endpoint.rawFragment == null && !endpoint.host.isNullOrEmpty() &&
                (endpoint.port == -1 || endpoint.port in 1..65535)) { tr("rpc.aria2_rpc.use_the_exact_aria2_rpc_address",
                    "Use the exact aria2 RPC address") }
            require(endpoint.scheme.equals("https", true) || (endpoint.scheme.equals("http", true) &&
                endpoint.host in setOf("127.0.0.1", "[::1]"))) { tr("rpc.aria2_rpc.aria2_requires_https_except_literal_loopback",
                    "aria2 requires HTTPS except literal loopback") }
            return endpoint
        }
    }
}
