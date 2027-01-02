package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Authenticated qBittorrent WebUI API v2 client (4.x and 5.x).
 *
 * Login success is only "Ok." plus one bounded SID cookie. qBittorrent
 * answers 403 before executing a handler when the session is missing or
 * expired, so a single re-login and resend after 403 is pre-execution and
 * safe; any transport failure on a mutator is uncertain. Version dialects:
 * WebAPI >= 2.11 (qBittorrent 5) uses start/stop, older pause/resume.
 */
internal class QBittorrentClient(
    credentials: RemoteCredentials,
    private val wire: QBittorrentReadOnlyRpc.Wire = QBittorrentReadOnlyRpc.HttpWire(credentials.username)
) : TorrentClient, ReviewedQueueClient, ReviewedAdmissionClient, PieceMapClient, PeerFilterClient, PeerBindingClient,
    AdvancedSettingsClient, FullIdentityJobPort, FullIdentitySeedPort, AssignedClientLabels {
    override val kind = TorrentClientKind.QBITTORRENT
    override fun reviewsStarts(version: String?) = version in admissionVersions
    override fun ordersQueue(version: String?) = version in queueOrderVersions
    override fun reportsPieces(version: String?) = version in reportVersions
    private val auth = credentials
    override val actionEnvironment by lazy { actionEnvironment(io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT, credentials) }
    private val webRoot: URI = QBittorrentReadOnlyRpc.validateRoot(credentials.endpoint)
    private val origin = URI(webRoot.scheme, null, webRoot.host, webRoot.port, "/", null, null)
        .toString().removeSuffix("/")
    @Volatile private var loginGeneration = Any()
    private var cookie: String? = null
        set(value) {
            loginGeneration = Any()
            field = value
        }
    private var webApi: List<Int>? = null

    enum class PeerConnectionStatus { CONNECTED, FIREWALLED, DISCONNECTED }

    /** The daemon's session-wide opinion. This reads no peer addresses and performs no port test. */
    suspend fun peerConnectionStatus(): PeerConnectionStatus? = optionalRead {
        val response = ExactRpcJson.objectBody(request("GET", "transfer/info", maxResponseBytes = 16_384))
        when (response.opt("connection_status")) {
            "connected" -> PeerConnectionStatus.CONNECTED
            "firewalled" -> PeerConnectionStatus.FIREWALLED
            "disconnected" -> PeerConnectionStatus.DISCONNECTED
            else -> null
        }
    }

    override suspend fun session(): ClientSessionInfo {
        val version = text(request("GET", "app/version"), 128)
        val api = text(request("GET", "app/webapiVersion"), 64)
        webApi = api.split('.').map { it.toIntOrNull() ?: 0 }
        val dir = request("GET", "app/defaultSavePath").trim().takeIf { it.startsWith("/") }
        return ClientSessionInfo(
            kind, version, dir,
            ClientCapability.entries.toSet() - ClientCapability.ADD_WITH_FILE_CHOICES,
            filePriorities = setOf(ClientFilePriority.SKIP, ClientFilePriority.NORMAL, ClientFilePriority.HIGH),
            browsesDirectories = compare(webApi.orEmpty(), listOf(2, 11, 2)) >= 0
        )
    }

    /** `app/getDirectoryContent` (qBittorrent 5.0 and newer). */
    override suspend fun childDirectories(path: String): List<String> {
        val folder = ClientHashes.requireDirectory(path)
        val sent = folder.trimEnd('/').ifEmpty { "/" }
        val reply = request("GET", "app/getDirectoryContent?mode=dirs&dirPath=" +
            URLEncoder.encode(sent, "UTF-8").replace("+", "%20"), maxResponseBytes = DIRECTORY_MAX_BYTES)
        val rows = ExactRpcJson.arrayBody(reply)
        return childFolders(folder, (0 until rows.length()).map { rows.opt(it) as? String })
    }

    override suspend fun effectiveBandwidth(): EffectiveBandwidth? = optionalRead {
        // These accessors are separate requests. Refuse an observed change across two reads.
        val first = readEffectiveBandwidth() ?: return@optionalRead null
        first.takeIf { it == readEffectiveBandwidth() }
    }

    private suspend fun readEffectiveBandwidth(): EffectiveBandwidth? {
        val mode = readBandwidthScalar("speedLimitsMode")?.takeIf { it == 0L || it == 1L } ?: return null
        val download = readBandwidthScalar("downloadLimit") ?: return null
        val upload = readBandwidthScalar("uploadLimit") ?: return null
        return EffectiveBandwidth(mode == 1L, download, upload)
    }

    /**
     * Configured normal and alternate rates exist only in `app/preferences`. That reply cannot be
     * narrowed (a field argument still returns every preference) and it also carries stored
     * proxy, mail and DynDNS passwords. Parse it with the exact unique-key reader, keep only the
     * four allowlisted integer rates and never retain, log or quote the reply. The effective
     * accessors bracket it and must agree with the active mode's configured pair, so the units
     * (bytes/s, stored as whole KiB) and the mode are observed, not assumed. 0 is unlimited.
     */
    override suspend fun nativeBandwidth(): NativeBandwidth? = optionalRead {
        val before = effectiveBandwidth() ?: return@optionalRead null
        val configured = readConfiguredRates() ?: return@optionalRead null
        if (effectiveBandwidth() != before) return@optionalRead null
        val active = if (before.alternateMode) configured.alternateDownload to configured.alternateUpload
            else configured.download to configured.upload
        if (active != (before.downloadBytesPerSecond to before.uploadBytesPerSecond)) return@optionalRead null
        NativeBandwidth(
            NativeBandwidth.Limit(configured.download > 0, configured.download, unlimitedWireValue = 0),
            NativeBandwidth.Limit(configured.upload > 0, configured.upload, unlimitedWireValue = 0),
            NativeBandwidth.Alternate(before.alternateMode, configured.alternateDownload,
                configured.alternateUpload, zeroIsUnlimited = true),
            nativeStepBytes = 1024
        )
    }

    /** One `app/setPreferences` write of exactly one allowlisted rate key, in bytes/s (0 = unlimited). */
    override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
        val key = when (field) {
            BandwidthField.DOWNLOAD -> "dl_limit"
            BandwidthField.UPLOAD -> "up_limit"
            BandwidthField.ALTERNATE_DOWNLOAD -> "alt_dl_limit"
            BandwidthField.ALTERNATE_UPLOAD -> "alt_up_limit"
        }
        val bytes = when (target) {
            is BandwidthTarget.Stored -> throw ClientRefusedException(tr("common.no_separate_saved_rate", "No separate saved rate"))
            BandwidthTarget.Unlimited -> 0L
            is BandwidthTarget.Limit -> target.bytesPerSecond.takeIf { it > 0 && it % 1024L == 0L }
                ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_stores_limits_in_whole_kib_s",
                    "qBittorrent stores limits in whole KiB/s"))
        }
        form("app/setPreferences", "json" to JSONObject().put(key, bytes).toString())
    }

    /**
     * One `transfer/setSpeedLimitsMode` (an exact set). A qBittorrent without it answers 404, which is refused with
     * nothing changed: its `toggleSpeedLimitsMode` is never used, because a doubled toggle lands on the wrong mode.
     */
    override suspend fun setAlternativeLimitsActive(reviewed: NativeBandwidth, active: Boolean) {
        form("transfer/setSpeedLimitsMode", "mode" to if (active) "1" else "0")
    }

    /**
     * The master queue switch and three active limits from the same exact, allowlisted
     * `app/preferences` read as the configured rates (-1 = unlimited). Nothing else is retained.
     */
    /** qBittorrent's session payload counters from transfer/info; they restart with the client. */
    override suspend fun trafficTotals(): ClientTrafficTotals? = optionalRead {
        val info = ExactRpcJson.objectBody(request("GET", "transfer/info", maxResponseBytes = 4096))
        val down = exactWireInteger(info.opt("dl_info_data"))?.takeIf { it >= 0 } ?: return@optionalRead null
        val up = exactWireInteger(info.opt("up_info_data"))?.takeIf { it >= 0 } ?: return@optionalRead null
        ClientTrafficTotals(down, up, ClientTrafficTotals.Scope.SESSION)
    }

    override suspend fun nativeQueue(): NativeQueue? = optionalRead {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        readQueueLimits(preferences)
    }

    private fun readQueueLimits(preferences: JSONObject): NativeQueue? {
        fun limit(key: String): NativeQueue.Limit? = exactWireInteger(preferences.opt(key))
            ?.takeIf { it in -1..Int.MAX_VALUE.toLong() }?.let { NativeQueue.Limit(it >= 0, it) }
        return NativeQueue(
            preferences.opt("queueing_enabled") as? Boolean ?: return null,
            limit("max_active_downloads") ?: return null,
            limit("max_active_uploads") ?: return null,
            limit("max_active_torrents") ?: return null,
            // Absent on qBittorrent before 4.4: then there is no checking limit to show or change.
            if (preferences.has("max_active_checking_torrents"))
                limit("max_active_checking_torrents") ?: return null else null,
            exemptSlow = preferences.opt("dont_count_slow_torrents") as? Boolean,
            thresholds = buildMap {
                for (field in QueueField.entries) {
                    val key = field.thresholdKey ?: continue
                    if (preferences.has(key)) put(field, exactWireInteger(preferences.opt(key))
                        ?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null)
                }
            })
    }

    private suspend fun admissionSnapshot(hash: String, pressureOnly: Boolean,
        pendingRemoval: Pair<RemoteAdmission, String>? = null): RemoteAdmission? {
        val version = text(request("GET", "app/version", maxResponseBytes = 128), 128)
        if (version !in admissionVersions)
            throw IOException(tr("rpc.q_bittorrent_client.review_the_connected_qbittorrent_version",
                "Review the connected qBittorrent version"))
        val generation = loginGeneration
        val prefs = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES, reauthenticate = false))
        val limits = readQueueLimits(prefs) ?: throw IOException(tr("rpc.q_bittorrent_client.queue_limits_unavailable",
            "Queue limits unavailable"))
        if (limits.queueing == false && pressureOnly) return null
        require(limits.queueing == true)
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info?limit=${ReviewedQueueRoster.MAX_ROWS + 1}",
            maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY, reauthenticate = false))
        require(loginGeneration === generation)
        // v5.3.1 unregisters before publishing compacted priorities. This intermediate
        // read can never verify a change or authorize a write. Await fresh, complete reads.
        if (pendingRemoval != null && pendingRemoval.first.boundTo(this, generation) &&
            pendingRemoval.first.removalGap(rows, pendingRemoval.second)) return null
        if (pressureOnly) {
            // Avoid an extra dialog for ordinary Start, including a non-full mixed queue.
            val activity = QBittorrentQueueActivity.read(rows)
            if (!activity.pressure(hash, limits)) return null
        }
        return RemoteAdmission.read(this, generation, hash, limits,
            prefs.opt("dont_count_slow_torrents") == false, rows, version)
    }

    override suspend fun reviewAdmission(hash: String): RemoteAdmission? {
        val first = admissionSnapshot(hash, pressureOnly = true) ?: return null
        require(first.matches(admissionSnapshot(hash, pressureOnly = false), emptySet()))
        return first
    }

    override suspend fun applyAdmissionStep(review: RemoteAdmission, mode: RemoteAdmission.Mode,
        selected: Set<String>, stopped: Set<String>, removals: Set<String>): ClientOperationOutcome =
        applyReviewedAdmissionStep(review, mode, selected, stopped, removals,
            { pending -> admissionSnapshot(review.target.hash, false, pending) }) { hash, victim, remove, dispatch ->
            val before = {
                if (!review.boundTo(this, loginGeneration)) throw ClientRefusedException(tr("rpc.q_bittorrent_client.connection_changed",
                    "Connection changed"))
                dispatch()
            }
            if (remove)
                removeChecked(hash, deleteData = false, beforeWrite = before, reauthenticate = false)
            else if (!victim && mode == RemoteAdmission.Mode.FORCE)
                form("torrents/setForceStart", "hashes" to hash, "value" to "true", reauthenticate = false, beforeWrite = before)
            else {
                val action = if (review.legacyQB) {
                    if (victim) "pause" else "resume"
                } else if (victim) "stop" else "start"
                form("torrents/$action", "hashes" to hash, reauthenticate = false, beforeWrite = before)
            }
        }

    suspend fun queueLimitActivity(): QBittorrentQueueActivity? = optionalRead {
        suspend fun read() = QBittorrentQueueActivity.read(ExactRpcJson.arrayBody(
            request("GET", "torrents/info?limit=${ReviewedQueueRoster.MAX_ROWS + 1}",
                maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)))
        val first = read()
        first.takeIf { it == read() }
    }

    private val queueOwners = queueOrderVersions.associateWith { Any() }

    override suspend fun queueRoster(): ReviewedQueueRoster {
        val version = text(request("GET", "app/version", maxResponseBytes = 128), 128)
        val owner = queueOwners[version]
            ?: throw IOException(tr("rpc.q_bittorrent_client.reviewed_queue_moves_require_qbittorrent_4_6",
                "Reviewed queue moves require qBittorrent 4.6.3, 5.1.0, 5.1.4 or 5.3.1"))
        // Keep only this switch from the exact preferences read. The rest can contain secrets.
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        if (preferences.opt("queueing_enabled") != true)
            throw IOException(tr("rpc.q_bittorrent_client.native_qbittorrent_queueing_is_disabled_or_unknown",
                "Native qBittorrent queueing is disabled or unknown"))
        val rows = ExactRpcJson.arrayBody(
            request("GET", "torrents/info?limit=${ReviewedQueueRoster.MAX_ROWS + 1}",
                maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY))
        return ReviewedQueueRoster.qBittorrentOrder(owner, rows, legacy = version == LEGACY_TRANSFER_VERSION)
    }

    override suspend fun moveInStoppedQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderMove
    ): ClientOperationOutcome = moveInQueue(hash, reviewed, direction, null)

    /** Moves one v2 or hybrid job. The whole registration is matched in the queue; the locator only addresses the request. */
    internal suspend fun moveReportedInQueue(
        expected: QBittorrentReportedIdentity, reviewed: ReviewedQueueRoster, direction: QueueOrderMove
    ): ClientOperationOutcome {
        val key = expected.receiptHash
        return moveInQueue(expected.locator, reviewed, direction, expected.queueOwner).under(key)
    }

    private suspend fun moveInQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderMove, owner: io.github.gamesbyian.chunks.engine.LocalFolderOwner?
    ): ClientOperationOutcome = moveReviewedStoppedQueue(hash, reviewed, direction, QUEUE_READBACK_DELAYS_MS, local = owner) { exact, beforeWrite ->
        val action = when (direction) {
            QueueOrderMove.FRONT -> "topPrio"
            QueueOrderMove.EARLIER -> "increasePrio"
            QueueOrderMove.LATER -> "decreasePrio"
            QueueOrderMove.BACK -> "bottomPrio"
        }
        form("torrents/$action", "hashes" to exact, beforeWrite = beforeWrite, reauthenticate = false)
    }

    /**
     * Ratio, seeding-time and inactive-seeding-time limits (-1 = off) and the client's own action,
     * from the same exact, allowlisted preferences read. Action 0 stops, 1 removes the job,
     * 2 super-seeds and 3 removes the job with its files; any other value is unknown.
     */
    override suspend fun nativeSeedingLimits(): NativeSeedingLimits? = optionalRead {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        fun minutes(key: String): NativeSeedingLimits.Minutes? = exactWireInteger(preferences.opt(key))
            ?.takeIf { it in -1..Int.MAX_VALUE.toLong() }?.let { NativeSeedingLimits.Minutes(it >= 0, it) }
        val ratio = exactWireDecimal(preferences.opt("max_ratio"))
            ?.takeIf { it >= java.math.BigDecimal.ONE.negate() } ?: return@optionalRead null
        val action = when (exactWireInteger(preferences.opt("max_ratio_act"))) {
            0L -> SeedLimitAction.STOP
            1L -> SeedLimitAction.REMOVE_JOB
            2L -> SeedLimitAction.SUPER_SEED
            3L -> SeedLimitAction.REMOVE_JOB_AND_DATA
            else -> SeedLimitAction.UNKNOWN
        }
        NativeSeedingLimits(
            NativeSeedingLimits.Ratio(ratio.signum() >= 0, ratio),
            minutes("max_seeding_time") ?: return@optionalRead null,
            minutes("max_inactive_seeding_time") ?: return@optionalRead null,
            action)
    }

    /**
     * One `app/setPreferences` write. qBittorrent 4.6.3 reads a limit's value from the SAME request
     * when its `*_enabled` key is true (an absent value becomes 0, which would act on every seeding
     * transfer at once), so enabling always sends the pair; turning off sends only the switch.
     */
    override suspend fun setNativeSeedingLimit(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) {
        if (target.keepOff) throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_cannot_restore_inactive_seeding_values",
            "qBittorrent cannot restore inactive seeding values"))
        val (enabledKey, valueKey) = when (field) {
            SeedingLimitField.RATIO -> "max_ratio_enabled" to "max_ratio"
            SeedingLimitField.SEEDING_TIME -> "max_seeding_time_enabled" to "max_seeding_time"
            SeedingLimitField.IDLE_TIME -> "max_inactive_seeding_time_enabled" to "max_inactive_seeding_time"
        }
        val json = JSONObject()
        when (target) {
            SeedingLimitTarget.Off -> json.put(enabledKey, false)
            is SeedingLimitTarget.Ratio -> {
                if (field != SeedingLimitField.RATIO || target.value.signum() <= 0)
                    throw ClientRefusedException(tr("rpc.q_bittorrent_client.choose_a_positive_ratio", "Choose a positive ratio"))
                json.put(enabledKey, true).put(valueKey, target.value.toDouble())
            }
            is SeedingLimitTarget.Minutes -> {
                if (field == SeedingLimitField.RATIO || target.minutes !in 1..Int.MAX_VALUE.toLong())
                    throw ClientRefusedException(tr("rpc.q_bittorrent_client.choose_a_positive_number_of_minutes",
                        "Choose a positive number of minutes"))
                json.put(enabledKey, true).put(valueKey, target.minutes)
            }
        }
        // A new session must recheck the action at the limit before any write.
        form("app/setPreferences", "json" to json.toString(), reauthenticate = false)
    }

    /**
     * qBittorrent 5 renamed the paused-start preference `start_paused_enabled` (4.x) to
     * `add_stopped_enabled`. Use the one key the daemon actually reports; refuse when it reports both
     * or neither, so a write never targets a key this version ignores.
     */
    private fun addStoppedKey(preferences: JSONObject): String? {
        val key = listOf("add_stopped_enabled", "start_paused_enabled").singleOrNull(preferences::has)
        return key?.takeIf { preferences.opt(it) is Boolean }
    }

    /** The bandwidth scheduler from the same exact, allowlisted preferences read. */
    override suspend fun nativeSchedule(): NativeSchedule? = optionalRead {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        fun integer(key: String) = exactWireInteger(preferences.opt(key))
        fun minute(hourKey: String, minuteKey: String): Int? {
            val hour = integer(hourKey)?.takeIf { it in 0..23 } ?: return null
            val minute = integer(minuteKey)?.takeIf { it in 0..59 } ?: return null
            return (hour * 60 + minute).toInt()
        }
        NativeSchedule(
            preferences.opt("scheduler_enabled") as? Boolean ?: return@optionalRead null,
            minute("schedule_from_hour", "schedule_from_min") ?: return@optionalRead null,
            minute("schedule_to_hour", "schedule_to_min") ?: return@optionalRead null,
            integer("scheduler_days")?.let(NativeSchedule::qbittorrentDays) ?: return@optionalRead null)
    }

    /**
     * One `app/setPreferences` write. qBittorrent 4.6.3 ignored `schedule_from_hour` sent alone
     * and applied it only with `schedule_from_min`, so a time is always sent as its hour/minute pair.
     */
    override suspend fun setNativeSchedule(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) {
        val json = JSONObject()
        when (field) {
            ScheduleField.ENABLED -> json.put("scheduler_enabled",
                (target as? ScheduleTarget.Switch)?.on ?: throw ClientRefusedException(tr("common.choose_on_or_off", "Choose on or off")))
            ScheduleField.START, ScheduleField.END -> {
                val minute = (target as? ScheduleTarget.Minute)?.minute?.takeIf { it in 0..1439 }
                    ?: throw ClientRefusedException(tr("common.choose_a_time_of_day", "Choose a time of day"))
                val prefix = if (field == ScheduleField.START) "schedule_from" else "schedule_to"
                json.put("${prefix}_hour", minute / 60).put("${prefix}_min", minute % 60)
            }
            ScheduleField.DAYS -> json.put("scheduler_days", ClientScheduleEditor.qbittorrentDays(
                (target as? ScheduleTarget.Days)?.days ?: throw ClientRefusedException(tr("common.choose_days", "Choose days")))
                ?: throw ClientRefusedException(tr("common.qbittorrent_schedules_every_day_weekdays_weekends_or",
                    "qBittorrent schedules every day, weekdays, weekends or one day")))
        }
        form("app/setPreferences", "json" to json.toString(), reauthenticate = false)
    }

    /** Download defaults from the same exact, allowlisted preferences read. */
    override suspend fun nativeDownloads(): NativeDownloads? = optionalRead {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        readDownloads(preferences)
    }

    /** qBittorrent reports one disk, the one of its default save folder, so any other folder has no answer. */
    override suspend fun freeSpaceFor(hash: String): Long? = torrent(hash)?.let { freeSpaceOf(it) }

    internal suspend fun freeSpaceOf(job: ClientTorrent): Long? {
        val downloads = nativeDownloads() ?: return null
        val root = downloads.defaultDirectory?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        if (downloads.incompleteDirectory?.enabled != false) return null
        val folder = job.downloadDirectory?.trimEnd('/') ?: return null
        if (folder != root && !folder.startsWith("$root/")) return null
        val state = JSONObject(request("GET", "sync/maindata")).optJSONObject("server_state") ?: return null
        return (state.opt("free_space_on_disk") as? Number)?.toLong()?.takeIf { it >= 0 }
    }

    private fun readDownloads(preferences: JSONObject): NativeDownloads? {
        fun flag(key: String) = preferences.opt(key) as? Boolean
        fun path(key: String) = (preferences.opt(key) as? String)?.takeIf { it.startsWith("/") && it.length <= 4096 }
        return NativeDownloads(
            path("save_path"),
            path("temp_path")?.let { temp -> flag("temp_path_enabled")?.let { NativeDownloads.Directory(it, temp) } },
            flag(addStoppedKey(preferences) ?: return null) ?: return null,
            flag("preallocate_all") ?: return null,
            flag("incomplete_files_ext") ?: return null,
            flag("add_to_top_of_queue"))
    }

    /** One `app/setPreferences` write of exactly one download-default switch. */
    override suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) {
        val key = when (field) {
            // A failed lookup happens before any write, so it is a refusal, never an unknown outcome.
            DownloadsField.ADD_PAUSED -> optionalRead {
                val prefs = ExactRpcJson.objectBody(
                    request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES, reauthenticate = false))
                if (readDownloads(prefs) == reviewed) addStoppedKey(prefs) else null
            } ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.review_the_current_qbittorrent_download_defaults_again",
                "Review the current qBittorrent download defaults again"))
            DownloadsField.PREALLOCATE -> "preallocate_all"
            DownloadsField.PARTIAL_SUFFIX -> "incomplete_files_ext"
            DownloadsField.QUEUE_NEW_FIRST -> if (reviewed.queueNewFirst != null) "add_to_top_of_queue"
                else throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_did_not_report_its_queue_default",
                    "qBittorrent did not report its queue default"))
        }
        form("app/setPreferences", "json" to JSONObject().put(key, on).toString(), reauthenticate = false)
    }

    /**
     * `save_path` for future transfers only. qBittorrent also moves, or switches to manual, the
     * transfers in automatic management when that default changes, so any such transfer refuses
     * the change before anything is sent.
     */
    override suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) {
        val folder = ClientHashes.requireDirectory(directory)
        val automatic = optionalRead {
            val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info", reauthenticate = false))
            (0 until rows.length()).count { rows.getJSONObject(it).opt("auto_tmm") != false }
        } ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.could_not_check_which_transfers_qbittorrent_manages",
            "Could not check which transfers qBittorrent manages automatically"))
        if (automatic > 0) throw ClientRefusedException(
            tr("rpc.q_bittorrent_client.qbittorrent_would_move_or_change_transfer_s",
                "qBittorrent would move or change {automatic} transfer(s) in automatic management. Turn that off for them in " +
                "qBittorrent first",
                automatic))
        form("app/setPreferences", "json" to JSONObject().put("save_path", folder).toString(), reauthenticate = false)
    }

    /** qBittorrent moves unfinished transfers' files when this changes, so none may be unfinished. */
    override suspend fun setNativeSecondDirectory(reviewed: NativeDownloads, target: NativeDownloads.Directory) {
        val folder = ClientHashes.requireDirectory(target.path)
        val unfinished = optionalRead {
            val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info", reauthenticate = false))
            (0 until rows.length()).count {
                val row = rows.getJSONObject(it)
                row.getLong("amount_left") != 0L || row.getDouble("progress") < 1.0
            }
        } ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.could_not_check_for_unfinished_transfers_on",
            "Could not check for unfinished transfers on qBittorrent"))
        if (unfinished > 0) throw ClientRefusedException(
            tr("rpc.q_bittorrent_client.qbittorrent_would_move_the_files_of_unfinished",
                "qBittorrent would move the files of {unfinished} unfinished transfer(s). Finish them first",
                unfinished))
        form("app/setPreferences", "json" to JSONObject().put("temp_path_enabled", target.enabled)
            .put("temp_path", folder).toString(), reauthenticate = false)
    }

    /**
     * Disk and cache keys this daemon's own preferences report; which exist depends on its libtorrent
     * build (`disk_cache`/`disk_cache_ttl` on 1.2, `memory_working_set_limit`/`hashing_threads` on 2.x).
     * `disk_cache` is MiB with -1 = automatic and 0 = off.
     */
    override suspend fun nativeDiskCache(): NativeDiskCache? = optionalRead {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        val values = buildMap {
            for ((field, key) in diskSettingNames) {
                if (!preferences.has(key)) continue
                val raw = exactWireInteger(preferences.opt(key)) ?: return@optionalRead null
                // The queue is bytes, unlike qBittorrent's MiB memory settings.
                // Never round an unrepresentable value into an editable observation.
                if (field == DiskCacheField.DISK_QUEUE && raw % 1024 != 0L) continue
                put(field, when {
                    field == DiskCacheField.CACHE_SIZE && raw == -1L -> NativeDiskCache.AUTO
                    raw < 0 || raw > Int.MAX_VALUE -> return@optionalRead null
                    field == DiskCacheField.DISK_QUEUE -> raw / 1024
                    field.size -> raw * 1024
                    else -> raw
                })
            }
        }
        if (values.isEmpty()) return@optionalRead null
        // qBittorrent can echo both families even though only one reaches settings_pack.
        val cache = values.keys.any { ClientDiskCacheEditor.cacheField(it) }
        val modern = listOf(DiskCacheField.HASHING_THREADS, DiskCacheField.MEMORY_LIMIT).filter { it in values }
        val engine = if (cache || modern.isNotEmpty()) optionalRead {
            val info = ExactRpcJson.objectBody(request("GET", "app/buildInfo", maxResponseBytes = 4096))
            (info.opt("libtorrent") as? String)?.takeIf { it.matches(Regex("[12]([.][0-9]{1,6}){2,3}")) }
                ?.substringBefore('.')
        } else null
        val ignored = when {
            !cache || engine == "1" -> null
            engine == "2" -> tr("rpc.q_bittorrent_client.libtorrent_2_ignores_the_disk_cache_size",
                "libtorrent 2 ignores the disk cache size and expiry preferences")
            else -> tr("rpc.q_bittorrent_client.could_not_verify_that_this_engine_applies",
                "Could not verify that this engine applies cache size and expiry")
        }
        val reasons = if (engine != "2")
            modern.associateWith { tr("rpc.q_bittorrent_client.requires_a_confirmed_libtorrent_2_engine",
                "requires a confirmed libtorrent 2 engine") }
        else emptyMap()
        NativeDiskCache(values, sizeStepKiB = 1024, autoCacheExpressible = true,
            cacheIgnoredReason = ignored, readOnlyReasons = reasons)
    }

    /** One `app/setPreferences` write of exactly one disk/cache key. */
    override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
        ClientDiskCacheEditor.representable(reviewed, field, target)?.let { throw ClientRefusedException(it) }
        val key = diskSettingNames[field] ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_has_no_such_disk_setting",
            "qBittorrent has no such disk setting"))
        val value = when (target) {
            DiskCacheTarget.Auto -> if (field == DiskCacheField.CACHE_SIZE) -1L
                else throw ClientRefusedException(tr("common.choose_a_number", "Choose a number"))
            is DiskCacheTarget.Value -> when {
                field == DiskCacheField.DISK_QUEUE -> target.value * 1024
                field.size -> target.value / 1024
                else -> target.value
            }
        }
        form("app/setPreferences", "json" to JSONObject().put(key, value).toString(), reauthenticate = false)
    }

    private fun encryptionOf(preferences: JSONObject) = when (exactWireInteger(preferences.opt("encryption"))) {
        0L -> NativeNetwork.Encryption.PREFERRED
        1L -> NativeNetwork.Encryption.REQUIRED
        2L -> NativeNetwork.Encryption.DISABLED
        else -> NativeNetwork.Encryption.UNKNOWN
    }

    override val advancedSettings get() = AdvancedSetting.qBittorrent
    override suspend fun advancedValues() = ClientAdvancedSettings(AdvancedSetting.read(advancedSettings,
        ExactRpcJson.objectBody(request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))))
    override suspend fun setAdvanced(setting: AdvancedSetting, value: Any) {
        if (setting !in advancedSettings || !setting.accepts(value)) throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_has_no_such_setting",
            "qBittorrent has no such setting"))
        form("app/setPreferences", "json" to JSONObject().put(setting.key, value).toString(), reauthenticate = false)
    }

    override suspend fun peerBinding(): ClientPeerBinding? {
        val preferences = ExactRpcJson.objectBody(request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        val port = exactWireInteger(preferences.opt("listen_port"))?.takeIf { it in 0..65_535 } ?: return null
        val network = preferences.opt("current_network_interface") as? String
        val networks = network?.let { optionalRead { ExactRpcJson.arrayBody(request("GET", "app/networkInterfaceList")) } }
        val addresses = network?.takeIf { it.isNotEmpty() }?.let { optionalRead {
            ExactRpcJson.arrayBody(request("GET", "app/networkInterfaceAddressList?iface=" + java.net.URLEncoder.encode(it, "UTF-8"))) } }
        return ClientPeerBinding(port..port, random = null, randomIsNow = false, encryptionOf(preferences),
            listOf(NativeNetwork.Encryption.REQUIRED, NativeNetwork.Encryption.PREFERRED, NativeNetwork.Encryption.DISABLED),
            network = network, address = preferences.opt("current_interface_address") as? String).now(
            networks = (0 until minOf(networks?.length() ?: 0, 256)).mapNotNull { index -> networks?.optJSONObject(index)?.let { row ->
                val value = row.opt("value") as? String ?: return@let null
                ClientPeerBinding.Choice((row.opt("name") as? String).orEmpty().ifBlank { value }, value)
            } }.filter { it.value.isNotEmpty() },
            addresses = (0 until minOf(addresses?.length() ?: 0, 256)).mapNotNull { addresses?.opt(it) as? String }.filter { it.isNotEmpty() })
    }

    /** One `app/setPreferences` write of exactly one key. */
    override suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget) {
        val change = JSONObject()
        when {
            field == PeerBindingField.PORT && target is PeerBindingTarget.Port -> change.put("listen_port", target.port)
            field == PeerBindingField.ENCRYPTION && target is PeerBindingTarget.Rule -> change.put("encryption", when (target.encryption) {
                NativeNetwork.Encryption.PREFERRED -> 0
                NativeNetwork.Encryption.REQUIRED -> 1
                NativeNetwork.Encryption.DISABLED -> 2
                else -> throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_has_no_such_encryption_rule",
                    "qBittorrent has no such encryption rule"))
            })
            field == PeerBindingField.NETWORK && target is PeerBindingTarget.Place -> change.put("current_network_interface", target.value)
            field == PeerBindingField.ADDRESS && target is PeerBindingTarget.Place -> change.put("current_interface_address", target.value)
            else -> throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_has_no_such_setting",
                "qBittorrent has no such setting"))
        }
        form("app/setPreferences", "json" to change.toString(), reauthenticate = false)
    }

    override suspend fun peerFilter(): ClientPeerFilter? {
        val preferences = ExactRpcJson.objectBody(request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        return ClientPeerFilter(preferences.opt("ip_filter_enabled") as? Boolean ?: return null,
            preferences.opt("ip_filter_path") as? String ?: return null, sourceIsFile = true,
            trackers = preferences.opt("ip_filter_trackers") as? Boolean)
    }

    /** One `app/setPreferences` write of exactly one IP filter key. */
    override suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget) {
        val change = JSONObject()
        when {
            field == PeerFilterField.ON && target is PeerFilterTarget.Switch -> change.put("ip_filter_enabled", target.on)
            field == PeerFilterField.TRACKERS && target is PeerFilterTarget.Switch -> change.put("ip_filter_trackers", target.on)
            field == PeerFilterField.SOURCE && target is PeerFilterTarget.Source -> change.put("ip_filter_path", target.value)
            else -> throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_has_no_such_setting",
                "qBittorrent has no such setting"))
        }
        form("app/setPreferences", "json" to change.toString(), reauthenticate = false)
    }

    /** Network settings from the same exact, allowlisted preferences read (-1 peers = unlimited). */
    override suspend fun nativeNetwork(): NativeNetwork? = optionalRead {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        fun flag(key: String) = preferences.opt(key) as? Boolean
        fun peers(key: String): NativeNetwork.Limit? = exactWireInteger(preferences.opt(key))
            ?.takeIf { it == -1L || it in 1..Int.MAX_VALUE.toLong() }?.let { NativeNetwork.Limit(it > 0, it) }
        NativeNetwork(
            exactWireInteger(preferences.opt("listen_port"))?.takeIf { it in 0..65_535 },
            encryptionOf(preferences),
            flag("dht") ?: return@optionalRead null, flag("pex") ?: return@optionalRead null,
            flag("lsd") ?: return@optionalRead null, flag("upnp") ?: return@optionalRead null,
            peers("max_connec") ?: return@optionalRead null, peers("max_connec_per_torrent") ?: return@optionalRead null,
            unlimitedPeersExpressible = true,
            uploadSlotsGlobal = if (preferences.has("max_uploads")) peers("max_uploads") ?: return@optionalRead null else null,
            uploadSlotsPerTorrent = if (preferences.has("max_uploads_per_torrent"))
                peers("max_uploads_per_torrent") ?: return@optionalRead null else null,
            attemptsPerSecond = peers("connection_speed")?.takeIf { it.count in 1L..100L })
    }

    /** One `app/setPreferences` write of exactly one network key. */
    override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
        if (field == NetworkField.ATTEMPTS_PER_SECOND && ClientNetworkEditor.representable(reviewed, field, target) != null)
            throw ClientRefusedException(tr("common.unsupported_connection_attempt_rate", "Unsupported connection attempt rate"))
        val key = when (field) {
            NetworkField.DHT -> "dht"
            NetworkField.PEX -> "pex"
            NetworkField.LSD -> "lsd"
            NetworkField.PORT_FORWARDING -> "upnp"
            NetworkField.GLOBAL_UPLOAD_CEILING, NetworkField.GLOBAL_DOWNLOAD_CEILING,
            NetworkField.MIN_UPLOAD_SLOTS, NetworkField.MIN_DOWNLOAD_SLOTS,
            NetworkField.NORMAL_MINIMUM, NetworkField.SEED_MINIMUM, NetworkField.SEED_PEERS, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> throw ClientRefusedException(tr("common.rtorrent_default_only",
                "rTorrent default only"))
            NetworkField.PEERS_GLOBAL -> "max_connec"
            NetworkField.PEERS_PER_TORRENT -> "max_connec_per_torrent"
            NetworkField.ATTEMPTS_PER_SECOND -> "connection_speed"
            NetworkField.UPLOAD_SLOTS_GLOBAL -> "max_uploads"
            NetworkField.UPLOAD_SLOTS_PER_TORRENT -> "max_uploads_per_torrent"
        }
        val json = JSONObject()
        when (target) {
            is NetworkTarget.Switch -> json.put(key, target.on)
            NetworkTarget.Inherit -> throw ClientRefusedException(tr("common.no_inherited_peer_limit_here", "No inherited peer limit here"))
            NetworkTarget.Unlimited -> json.put(key, -1)
            is NetworkTarget.Count -> json.put(key, target.count.takeIf { it in 1..Int.MAX_VALUE.toLong() }
                ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_limit", "Invalid qBittorrent limit")))
        }
        form("app/setPreferences", "json" to json.toString())
    }

    /** One `app/setPreferences` write of exactly one active-limit key (-1 = unlimited). */
    override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
        if (field == QueueField.QUEUEING) {
            val on = (target as? QueueTarget.Switch)?.on ?: throw ClientRefusedException(tr("common.choose_on_or_off", "Choose on or off"))
            form("app/setPreferences", "json" to JSONObject().put("queueing_enabled", on).toString())
            return
        }
        val key = when (field) {
            QueueField.DOWNLOADS -> "max_active_downloads"
            QueueField.SEEDS -> "max_active_uploads"
            QueueField.TOTAL -> "max_active_torrents"
            QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS -> {
                if (target !is QueueTarget.Threshold || ClientQueueEditor.representable(reviewed, field, target) != null)
                    throw ClientRefusedException(tr("rpc.q_bittorrent_client.review_the_slow_transfer_thresholds_first",
                        "Review the slow transfer thresholds first"))
                val setting = JSONObject().put(requireNotNull(field.thresholdKey), target.count)
                form("app/setPreferences", "json" to setting.toString())
                return
            }
            QueueField.STALLED_MINUTES -> throw ClientRefusedException(tr("common.transmission_setting_only", "Transmission setting only"))
            QueueField.CHECKING -> if (reviewed.checking != null) "max_active_checking_torrents"
                else throw ClientRefusedException(tr("rpc.q_bittorrent_client.this_qbittorrent_has_no_checking_limit",
                    "This qBittorrent has no checking limit"))
            QueueField.EXEMPT_SLOW -> {
                if (reviewed.exemptSlow == null || target !is QueueTarget.Switch)
                    throw ClientRefusedException(tr("common.review_the_slow_torrent_setting_first", "Review the slow torrent setting first"))
                form("app/setPreferences", "json" to JSONObject().put("dont_count_slow_torrents", target.on).toString())
                return
            }
            QueueField.QUEUEING -> error("handled above")
        }
        val value = when (target) {
            QueueTarget.Unlimited -> if (field == QueueField.CHECKING)
                throw ClientRefusedException(tr("common.choose_a_number_of_checking_transfers", "Choose a number of checking transfers")) else -1L
            is QueueTarget.Slots -> target.count.takeIf { it in (if (field == QueueField.CHECKING) 1L else 0L)..Int.MAX_VALUE.toLong() }
                ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_active_limit",
                    "Invalid qBittorrent active limit"))
            is QueueTarget.StoredSlots, is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> throw ClientRefusedException(tr("common.choose_a_number_of_transfers",
                "Choose a number of transfers"))
        }
        form("app/setPreferences", "json" to JSONObject().put(key, value).toString())
    }

    private class ConfiguredRates(
        val download: Long, val upload: Long, val alternateDownload: Long, val alternateUpload: Long
    )

    private suspend fun readConfiguredRates(): ConfiguredRates? {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        fun rate(key: String): Long? = exactWireInteger(preferences.opt(key))
            ?.takeIf { it in 0..Int.MAX_VALUE.toLong() && it % 1024 == 0L }
        return ConfiguredRates(
            rate("dl_limit") ?: return null, rate("up_limit") ?: return null,
            rate("alt_dl_limit") ?: return null, rate("alt_up_limit") ?: return null)
    }

    private suspend fun readBandwidthScalar(path: String): Long? {
        val value = request("GET", "transfer/$path", maxResponseBytes = 32).trim(' ', '\r', '\n', '\t')
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        return value.toLongOrNull()
    }

    override suspend fun transferSource(hash: String): ClientAddSource? {
        val exact = ClientHashes.requireHash(hash)
        // WebAPI >= 2.8.14 exports the job's exact .torrent (binary).
        val exported = try {
            withContext(Dispatchers.IO) {
                val session = cookie ?: login().also { cookie = it }
                wire.exchange(QBittorrentReadOnlyRpc.Request(
                    URI(webRoot.toString() + "api/v2/torrents/export?hash=$exact"), "GET", null, origin, session))
            }.takeIf { it.status == 200 }?.raw
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (exported != null) {
            val file = runCatching { ClientAddSource.TorrentFile(exported) }.getOrNull()
            if (file?.infoHash == exact) return file
        }
        val rows = optionalRead { ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=$exact")) } ?: return null
        val row = v1PolicyRow(rows, exact) ?: return null
        // Older WebUIs can mark a pending magnet public before learning its privacy.
        val privacy = reportedPrivate(exact, row)
        if (metadataPending(row) == true) {
            if (privacy == true || row.has("private") && !row.isNull("private") && privacy == null) return null
            // A name cannot carry a passkey. qBittorrent shows the hash where a magnet gave no name.
            return ClientMagnets.build(exact, (row.opt("name") as? String)?.takeUnless { it.equals(exact, ignoreCase = true) }, emptyList())
        }
        val source = when {
            privacy == false -> (row.opt("magnet_uri") as? String)?.takeIf { it.startsWith("magnet:?") }
                ?.let { runCatching { ClientAddSource.Magnet(it) }.getOrNull() }
            // qBittorrent >= 5.0 reports an explicit JSON null `private` until the job has metadata
            // (a magnet nobody has answered yet). Privacy is then unknown, not public, so the job's own
            // announce URLs must not travel. Its identity and name still can: a hash-only magnet cannot
            // carry a passkey. Malformed or absent evidence stays refused.
            privacy == null && row.has("private") && row.isNull("private") ->
                runCatching { ClientMagnets.build(exact, row.opt("name") as? String, emptyList()) }.getOrNull()
            else -> null
        }
        return source?.takeIf { it.infoHash == exact }
    }

    override val reportsPeerDirections: Boolean get() = true

    /** qBittorrent's per-transfer peer list (`sync/torrentPeers`); the peer flag "I" marks an incoming connection. */
    override suspend fun peerDirections(hash: String): io.github.gamesbyian.chunks.model.RemotePeerDirections? {
        val exact = ClientHashes.requireHash(hash)
        val body = request("GET", "sync/torrentPeers?hash=$exact&rid=0", maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)
        return qBittorrentPeerDirections(body)
    }

    override val renamesFiles: Boolean get() = true

    override suspend fun renameProblem(): String? {
        if (webApi == null) session()
        // It replaces an existing file without a word, so a version that cannot list a folder is not asked.
        return if (compare(webApi.orEmpty(), listOf(2, 11, 2)) >= 0) null
            else tr("rpc.q_bittorrent_client.renaming_needs_qbittorrent_5_older_versions_replace",
                "Renaming needs qBittorrent 5. Older versions replace a file that has the new name and cannot show Chunks that there " +
                "is one")
    }

    /** Lower-case names of the files and folders directly in [folder], or null when there is no such folder. */
    private suspend fun namesIn(folder: String): Set<String>? {
        val reply = try {
            request("GET", "app/getDirectoryContent?mode=all&dirPath=" +
                URLEncoder.encode(ClientHashes.requireDirectory(folder), "UTF-8").replace("+", "%20"),
                maxResponseBytes = DIRECTORY_MAX_BYTES)
        } catch (_: ClientNotFoundException) { return null }
        val rows = ExactRpcJson.arrayBody(reply)
        return (0 until rows.length()).map {
            (rows.opt(it) as? String ?: throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_did_not_report_this_folder",
                "qBittorrent did not report this folder")))
                .trimEnd('/').substringAfterLast('/').lowercase(java.util.Locale.ROOT)
        }.toSet()
    }

    override suspend fun showsOnlyFirst(existing: String, absent: String): Boolean {
        fun folder(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }
        fun name(path: String) = path.substringAfterLast('/').lowercase(java.util.Locale.ROOT)
        // The listing leaves hidden files out, so it can never show that such a name is free.
        if (name(absent).startsWith('.')) throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_cannot_check_a_name_that_starts",
            "qBittorrent cannot check a name that starts with a dot"))
        val first = namesIn(folder(existing)) ?: return false
        if (name(existing) !in first) return false
        val second = if (folder(absent) == folder(existing)) first else namesIn(folder(absent))
        return second == null || name(absent) !in second
    }

    override suspend fun rename(hash: String, change: ClientRename) {
        form(if (change.index == null) "torrents/renameFolder" else "torrents/renameFile",
            "hash" to ClientHashes.requireHash(hash), "oldPath" to change.from, "newPath" to change.to)
    }

    override val supportsPeerBans: Boolean get() = true
    override val supportsPeerAdd: Boolean get() = true

    override suspend fun addPeer(hash: String, address: String, port: Int) {
        form("torrents/addPeers", "hashes" to ClientHashes.requireHash(hash), "peers" to exactPeerEndpoint(address, port))
    }

    override suspend fun connectedPeers(hash: String): List<io.github.gamesbyian.chunks.model.RemoteConnectedPeer> {
        val exact = ClientHashes.requireHash(hash)
        return qBittorrentConnectedPeers(
            request("GET", "sync/torrentPeers?hash=$exact&rid=0", maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY))
    }

    /** qBittorrent keeps its manual bans as the newline-separated `banned_IPs` preference, client-wide. */
    override suspend fun bannedPeerAddresses(): Set<String> = qBittorrentBannedAddresses(readBannedText())

    private suspend fun readBannedText(): String {
        val preferences = ExactRpcJson.objectBody(
            request("GET", "app/preferences", maxResponseBytes = PREFERENCES_MAX_BYTES))
        return preferences.opt("banned_IPs") as? String ?: throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_did_not_report_its_banned_addresses",
            "qBittorrent did not report its banned addresses"))
    }

    /** `transfer/banPeers` takes host:port; qBittorrent bans the address on every transfer and ignores the port. */
    override suspend fun banPeerAddress(address: String) {
        val exact = requireNotNull(io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical(address)
            ?.takeIf { it == address }) { tr("rpc.q_bittorrent_client.not_one_canonical_address", "Not one canonical address") }
        form("transfer/banPeers", "peers" to (if (':' in exact) "[$exact]:1" else "$exact:1"))
    }

    /**
     * There is no unban method: read `banned_IPs`, drop only the lines naming [address] exactly, and write the rest
     * back unchanged. A ban added by someone else between the read and the write would be lost, so callers compare
     * a fresh read with the list they showed.
     */
    override suspend fun unbanPeerAddress(address: String) {
        val exact = requireNotNull(io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical(address)
            ?.takeIf { it == address }) { tr("rpc.q_bittorrent_client.not_one_canonical_address", "Not one canonical address") }
        val lines = readBannedText().split('\n')
        val kept = lines.filter { io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical(it) != exact }
        if (kept.size == lines.size) return
        form("app/setPreferences", "json" to JSONObject().put("banned_IPs", kept.joinToString("\n")).toString())
    }

    override val reportsMetainfo: Boolean get() = true

    /**
     * qBittorrent's `torrents/export` (WebAPI 2.8.14+): the exact .torrent bytes. 404 (unknown transfer, or a WebUI
     * without export) and 409 (metadata not received yet) are "none held", never a definition. A rejected session
     * is signed in again once; any other status or an oversized reply is an error.
     */
    override suspend fun metainfo(hash: String): ByteArray? = exportDefinition(hash, null)

    private suspend fun exportDefinition(hash: String, generation: Any?): ByteArray? = withContext(Dispatchers.IO) {
        val exact = ClientHashes.requireHash(hash)
        var relogged = false
        while (true) {
            val session = cookie ?: login().also { cookie = it }
            if (generation != null && loginGeneration !== generation) return@withContext null
            RemoteWriteOwnerFence.check()
            val response = try {
                wire.exchange(QBittorrentReadOnlyRpc.Request(URI(webRoot.toString() + "api/v2/torrents/export?hash=$exact"),
                    "GET", null, origin, session, maxResponseBytes = TorrentMetainfoReader.MAX_BYTES + 1))
            } catch (e: CancellationException) { throw e } catch (failure: Exception) {
                throw TransportFailure.wrap(tr("common.qbittorrent_connection_or_response_failed",
                    "qBittorrent connection or response failed"), failure)
            }
            when (response.status) {
                200 -> {
                    val raw = response.raw ?: throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_export_reply_was_not_binary",
                        "qBittorrent export reply was not binary"))
                    if (raw.isEmpty() || raw.size > TorrentMetainfoReader.MAX_BYTES)
                        throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_export_reply_has_an_unexpected_size",
                            "qBittorrent export reply has an unexpected size"))
                    return@withContext raw
                }
                403 -> { cookie = null; if (generation != null || relogged) throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_session_was_refused",
                    "qBittorrent session was refused")); relogged = true }
                404, 409 -> return@withContext null
                else -> throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_http",
                    "qBittorrent HTTP {status}",
                    response.status))
            }
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    override val reportsPeerOrigins: Boolean get() = true

    /** The DHT, PeX and LSD rows of the tracker list count connected peers that each of them also named. */
    override suspend fun peerOrigins(hash: String): io.github.gamesbyian.chunks.model.PeerOrigins {
        val exact = ClientHashes.requireHash(hash)
        suspend fun get(path: String) = request("GET", path, maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)
        val found = qBittorrentPeerOrigins(ExactRpcJson.arrayBody(get("torrents/trackers?hash=$exact")))
        val properties = ExactRpcJson.objectBody(get("torrents/properties?hash=$exact"))
        return io.github.gamesbyian.chunks.model.PeerOrigins(found.takeIf { it.isNotEmpty() }, overlapping = true,
            dhtNodes = exactWireInteger(ExactRpcJson.objectBody(get("transfer/info")).opt("dht_nodes"))?.takeIf { it >= 0 },
            verifiedBytes = io.github.gamesbyian.chunks.model.PeerOrigins.pieces(exactWireInteger(properties.opt("pieces_have")),
                exactWireInteger(properties.opt("piece_size")), exactWireInteger(properties.opt("total_size"))))
    }

    override val reportsTrackerStatus: Boolean get() = true
    override val supportsAnnounce: Boolean get() = true

    /** qBittorrent's per-transfer tracker list (`torrents/trackers`); only each row's status code is counted. */
    override suspend fun trackerStatus(hash: String): io.github.gamesbyian.chunks.model.TrackerFacts? {
        val exact = ClientHashes.requireHash(hash)
        val body = request("GET", "torrents/trackers?hash=$exact", maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)
        return qBittorrentTrackerStatus(body)
    }

    override val reportsLabels: Boolean get() = true

    private class AssignedLabels(val category: List<String>, val tags: List<String>, val managed: Boolean)

    private suspend fun assignedLabels(hash: String): AssignedLabels? {
        val exact = ClientHashes.requireHash(hash)
        val body = request("GET", "torrents/info?hashes=$exact", maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)
        val rows = ExactRpcJson.arrayBody(body)
        if (rows.length() != 1) throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_does_not_list_this_transfer_once",
            "qBittorrent does not list this transfer once"))
        val row = rows.getJSONObject(0)
        if (!(row.opt("hash") as? String).equals(exact, ignoreCase = true)) throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_reported_another_transfer",
            "qBittorrent reported another transfer"))
        val category = row.opt("category") as? String ?: return null
        val tags = row.opt("tags") as? String ?: return null
        val moves = row.opt("auto_tmm") as? Boolean ?: return null
        return AssignedLabels(listOfNotNull(category.takeIf { it.isNotEmpty() }),
            tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }, moves)
    }

    override suspend fun assignedLabelValues(hash: String, word: String): List<String>? = when (word) {
        "category" -> assignedLabels(hash)?.category
        "tag" -> assignedLabels(hash)?.tags
        else -> null
    }

    override suspend fun labels(hash: String): List<ClientLabelField>? {
        val assigned = assignedLabels(hash) ?: return null
        suspend fun get(path: String) = request("GET", path, maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)
        val categories = ExactRpcJson.objectBody(get("torrents/categories")).keys().asSequence().toList()
        return listOf(
            ClientLabelField("category", single = true, assigned.category, ClientLabelText.known(categories),
                createdFirst = true, locked = if (assigned.managed) tr("rpc.q_bittorrent_client.automatic_torrent_management_is_on_for_this",
                    "Automatic torrent management is on for this transfer, so another category could move its files. Change it in " +
                    "qBittorrent.") else null),
            ClientLabelField("tag", single = false, assigned.tags,
                ClientLabelText.known(ClientLabelText.strings(ExactRpcJson.arrayBody(get("torrents/tags"))))))
    }

    override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
        val exact = ClientHashes.requireHash(hash)
        if (fresh.single) {
            // A category without a folder of its own. qBittorrent refuses a name that it already has.
            if (on && fresh.creates(label)) form("torrents/createCategory", "category" to label, "savePath" to "")
            form("torrents/setCategory", "hashes" to exact, "category" to if (on) label else "")
        } else form(if (on) "torrents/addTags" else "torrents/removeTags", "hashes" to exact, "tags" to label)
    }

    override val sourceKinds: Set<ClientSourceKind> get() = ClientSourceKind.entries.toSet()

    private suspend fun api(): List<Int> = webApi ?: session().let { webApi.orEmpty() }

    /** `torrents/trackers` starts with DHT, PEX and LSD rows, which are not addresses. Web seeds change since WebAPI 2.11.3. */
    override suspend fun sources(hash: String, kind: ClientSourceKind): ClientSources? {
        val exact = ClientHashes.requireHash(hash)
        val trackers = kind == ClientSourceKind.TRACKER
        val body = request("GET", "torrents/${if (trackers) "trackers" else "webseeds"}?hash=$exact",
            maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY)
        val rows = ClientSourceText.rows(ExactRpcJson.arrayBody(body)) { row ->
            val value = row as? JSONObject ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_source_row",
                "Invalid qBittorrent source row"))
            val address = value.opt("url") as? String ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_source_row",
                "Invalid qBittorrent source row"))
            if (trackers && address.startsWith("** [")) null
            else ClientSource(address, (value.opt("tier") as? Number)?.toInt()?.takeIf { trackers && it >= 0 })
        }
        val edits = trackers || compare(api(), listOf(2, 11, 3)) >= 0
        return ClientSourceText.list(rows, adds = edits, removes = edits)
    }

    override suspend fun changeSource(
        hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?
    ) {
        val exact = ClientHashes.requireHash(hash)
        require((add == null) != (remove == null))
        fun encoded(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val api = api()
        if (kind == ClientSourceKind.WEB_SEED) {
            if (compare(api, listOf(2, 11, 3)) < 0) throw ClientRefusedException(tr("rpc.q_bittorrent_client.this_qbittorrent_cannot_change_web_seeds",
                "This qBittorrent cannot change web seeds"))
            // qBittorrent decodes the value once, then refuses characters that an address must keep encoded.
            val value = add ?: requireNotNull(remove).address.map { c ->
                if (c <= ' ' || c in "\"<>\\^`{|}") "%%%02X".format(c.code) else c.toString()
            }.joinToString("")
            form(if (add != null) "torrents/addWebSeeds" else "torrents/removeWebSeeds", "hash" to exact, "urls" to encoded(value))
        } else if (add != null) form("torrents/addTrackers", "hash" to exact, "urls" to add)
        else {
            val address = requireNotNull(remove).address
            // Newer versions decode this value, older ones do not, and WebAPI 2.11.2 covers both.
            val plain = '%' !in address && '|' !in address
            if (!plain && (compare(api, listOf(2, 11, 2)) == 0 || compare(api, listOf(2, 11, 2)) < 0 && '|' in address))
                throw ClientRefusedException(tr("rpc.q_bittorrent_client.this_qbittorrent_version_cannot_remove_that_address",
                    "This qBittorrent version cannot remove that address exactly"))
            form("torrents/removeTrackers", "hash" to exact,
                "urls" to if (compare(api, listOf(2, 11, 3)) >= 0) encoded(address) else address)
        }
    }

    private data class SelectionProgress(val completed: Long, val downloaded: Long, val progress: List<Double>)

    private data class PieceMapIdentity(
        val registeredAt: Long, val state: String, val size: Long, val place: String, val pieces: Int,
        val definition: TorrentIdentity?, val contentPath: String?, val files: List<ClientFile>,
        val nativePriorities: List<Long>,
        val selectionProgress: SelectionProgress? = null
    )

    /** Two independently checked exports and complete file rosters. A reported
     * fraction is not a completed byte count. No legacy file endpoint fallback. */
    suspend fun reportedSearchFiles(
        expected: QBittorrentReportedIdentity, sessionVersion: String
    ): List<ClientFile>? = stableFileReport(expected, sessionVersion, allowSkipped = true, observation = true)?.files

    /** Separate consent from search. No raw export leaves this adapter. */
    suspend fun trackerlessShareCopy(
        expected: QBittorrentReportedIdentity, sessionVersion: String
    ): ByteArray? = shareCopy(expected, sessionVersion) { TorrentMetainfoReader.trackerlessV2Copy(it, expected.identity) }

    /** The same two-read copy keeping only tracker and web seed addresses, for an explicit share with them. */
    suspend fun addressedShareCopy(expected: QBittorrentReportedIdentity, sessionVersion: String): ByteArray? =
        shareCopy(expected, sessionVersion) { TorrentMetainfoReader.addressedV2Copy(it, expected.identity) }

    /**
     * Two exports of one exact registration, in any run state: a definition does not depend on it. The registration and
     * version are read again around each export, and both exports must give the same copy with both full digests.
     */
    private suspend fun shareCopy(
        expected: QBittorrentReportedIdentity, sessionVersion: String, copy: (ByteArray) -> ByteArray
    ): ByteArray? = optionalRead {
        suspend fun registered(): Boolean {
            val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=${expected.locator}", maxResponseBytes = 32_768))
            val row = rows.optJSONObject(0).takeIf { rows.length() == 1 } ?: return false
            return QBittorrentReportedIdentity.read(row, expected.locator) == expected
        }
        // A stale selection must not even request another job's private definition.
        if (!registered()) return@optionalRead null
        val generation = loginGeneration
        var first: ByteArray? = null
        repeat(2) {
            if (request("GET", "app/version", maxResponseBytes = 64).trim() != sessionVersion) return@optionalRead null
            val bytes = exportDefinition(expected.locator, generation) ?: return@optionalRead null
            val stripped = withContext(Dispatchers.Default) { copy(bytes) }
            if (!registered() || generation !== loginGeneration) return@optionalRead null
            if (first?.contentEquals(stripped) == false) return@optionalRead null
            first = stripped
        }
        first
    }

    private suspend fun stableFileReport(
        expected: QBittorrentReportedIdentity, sessionVersion: String,
        pinnedGeneration: Any? = null, document: RunDocument? = null,
        allowActiveDocument: Boolean = false, allowSkipped: Boolean = false, observation: Boolean = false,
        inspectExport: ((ByteArray) -> Unit)? = null
    ): PieceMapIdentity? = optionalRead {
        val versions = if (observation) reportVersions else pieceMapVersions
        if (sessionVersion !in versions) return@optionalRead null
        suspend fun read(generation: Any? = null) = pieceMapIdentity(expected.locator, sessionVersion,
            expected, generation, includeSingleFile = true, inspectExport = inspectExport, document = document,
            allowActiveDocument = allowActiveDocument, allowSkipped = allowSkipped, observation = observation)
        val first = read(pinnedGeneration) ?: return@optionalRead null
        if (first.definition != expected.identity || first.registeredAt != expected.addedSeconds ||
            first.place != expected.place || first.files.isEmpty()) return@optionalRead null
        val generation = loginGeneration
        first.takeIf { first == read(generation) && generation === loginGeneration }
    }

    /** The reviewed builds use the v2 prefix even for hybrids. Re-prove both digests around the piece-state read. */
    override suspend fun readPieceMap(hash: String, sessionVersion: String) = readPieceMap(hash, sessionVersion, null)
    suspend fun readPieceMap(
        hash: String, sessionVersion: String, expected: QBittorrentReportedIdentity?
    ): ReportedPieceMap? = optionalRead {
        if (sessionVersion !in reportVersions) return@optionalRead null
        val v1Only = sessionVersion != PIECE_MAP_VERSION && expected == null
        val exact = ClientHashes.requireHash(hash)
        val reviewed = pieceMapIdentity(exact, sessionVersion, expected, null, v1Only = v1Only, allowSkipped = expected != null, observation = true) ?: return@optionalRead null
        val generation = loginGeneration
        if (expected != null && (expected.locator != exact || expected.identity != reviewed.definition ||
                expected.addedSeconds != reviewed.registeredAt || expected.place != reviewed.place)) return@optionalRead null
        val wire = request("GET", "torrents/pieceStates?hash=$exact",
            maxResponseBytes = MAX_PIECE_RESPONSE)
        val states = ExactRpcJson.arrayBody(wire)
        if (states.length() != reviewed.pieces) return@optionalRead null
        val observed = ReportedPieceMap.group(reviewed.pieces) { index ->
            // Code 1 intentionally combines requested and downloading.
            exactWireInteger(states.opt(index))?.takeIf { it in 0L..2L }?.toInt() ?: -1
        }
        if (reviewed == pieceMapIdentity(exact, sessionVersion, expected, generation, v1Only = v1Only, allowSkipped = expected != null, observation = true) && loginGeneration === generation) observed.copy(definition = reviewed.definition) else null
    }

    private suspend fun pieceMapIdentity(
        hash: String, sessionVersion: String, expected: QBittorrentReportedIdentity?, priorGeneration: Any?,
        includeSingleFile: Boolean = false, inspectExport: ((ByteArray) -> Unit)? = null,
        v1Only: Boolean = false, document: RunDocument? = null, allowActiveDocument: Boolean = false, allowSkipped: Boolean = false,
        observation: Boolean = false
    ): PieceMapIdentity? {
        val matches = ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=$hash", maxResponseBytes = 32_768))
        val generation = loginGeneration
        if (priorGeneration != null && priorGeneration !== generation) return null
        if (matches.length() != 1) return null
        val row = matches.optJSONObject(0) ?: return null
        if (row.opt("hash") != hash) return null
        // A stale selection must not even request another job's private definition.
        if (expected != null && QBittorrentReportedIdentity.read(row, hash) != expected) return null
        val v1 = row.opt("infohash_v1") as? String ?: return null
        val v2 = row.opt("infohash_v2") as? String ?: return null
        if (v2.isEmpty()) {
            if (v1 != hash) return null
        } else if (v1Only || v2.length != 64 || !v2.startsWith(hash)) return null
        val registeredAt = row.exactFileInteger("added_on")?.takeIf { it > 0L } ?: return null
        val state = row.opt("state") as? String ?: return null
        val legacy = sessionVersion == LEGACY_TRANSFER_VERSION
        if (legacy) {
            // Active reports are qualified only for exact v1 piece reads, never document-backed operations.
            val activeMap = v1Only && v2.isEmpty() && state in setOf("stalledDL", "downloading")
            if (!observation || (state != "pausedDL" && !activeMap)) return null
        }
        if (legacy && v2.isEmpty() &&
            request("GET", "app/version", maxResponseBytes = 64).trim() != sessionVersion) return null
        if (stateOf(state) !in setOf(ClientRunState.STOPPED, ClientRunState.DOWNLOADING, ClientRunState.SEEDING))
            return null
        val size = row.exactFileInteger("total_size")?.takeIf { it > 0L } ?: return null
        val place = (row.opt("save_path") as? String)?.takeIf { it.startsWith("/") } ?: return null
        val properties = ExactRpcJson.objectBody(request("GET", "torrents/properties?hash=$hash", maxResponseBytes = 32_768))
        val checkedSize = properties.exactFileInteger("total_size")
        val pieces = properties.exactFileInteger("pieces_num")?.takeIf { it in 1..ReportedPieceMap.MAX_PIECES.toLong() }
            ?: return null
        if (size != checkedSize) return null
        val contentPath = if (v2.isEmpty()) null else
            (row.opt("content_path") as? String)?.takeIf { it.startsWith("/") && it.length > 1 } ?: return null
        var observedFiles = emptyList<ClientFile>()
        val nativePriorities = mutableListOf<Long>()
        var selectionProgress: SelectionProgress? = null
        val definition = if (v2.isEmpty()) null else {
            if (!legacy && (document == null || !allowActiveDocument) && state !in setOf("stoppedDL", "stoppedUP")) return null
            if (metadataPending(row) != false) return null
            if (document != null && (document.registration != expected ||
                    priorGeneration == null || inspectExport != null || !includeSingleFile)) return null
            if (properties.opt("infohash_v1") != v1 || properties.opt("infohash_v2") != v2 ||
                request("GET", "app/version", maxResponseBytes = 64).trim() != sessionVersion) return null
            val identity = TorrentIdentity.decode("1:$v1:$v2") ?: return null
            val bytes = if (document == null) exportDefinition(hash, generation) ?: return null else null
            RemoteWriteOwnerFence.check()
            val checked = document?.definition ?: withContext(Dispatchers.Default) {
                TorrentMetainfoReader.inspectV2(requireNotNull(bytes))
            }
            if (checked.identity != identity || checked.pieceLength != properties.exactFileInteger("piece_size") ||
                1L + (size - 1L) / checked.pieceLength != pieces) return null
            val only = checked.files.singleOrNull()
            // A pure v2 tail may count toward total_size even for a single payload.
            // Its actual length, path and range must still agree.
            val padded = only != null && only.length != size
            if (only != null) {
                if (only.offset != 0L) return null
                if (padded && (expected == null || v1.isNotEmpty() ||
                        size != pieces * checked.pieceLength || size - only.length !in 1L until checked.pieceLength)) return null
                if (includeSingleFile || padded) {
                    // Incomplete single-file jobs can live in the separate download directory.
                    val download = row.opt("download_path") as? String ?: return null
                    val folder = if ((state == "stoppedDL" || legacy) && download.isNotEmpty()) download else place
                    if (properties.opt("save_path") != place || properties.opt("download_path") != download ||
                        row.exactFileInteger("size") != only.length || !folder.startsWith("/") ||
                        folder.split('/').any { it == "." || it == ".." } ||
                        contentPath != folder.trimEnd('/') + "/" + checked.declaredBackingPath(only)) return null
                }
            } else {
                // The reviewed builds omit virtual padding from files and size, but include the
                // definition's padding in total_size. A final member may carry padding to the
                // piece boundary or none. Do not infer offsets by summing lengths.
                val last = checked.files.lastOrNull() ?: return null
                if (checked.files.size !in 2..256 ||
                    size != pieces * checked.pieceLength && size != last.offset + last.length ||
                    properties.opt("save_path") != place || contentPath != place.trimEnd('/') + "/" + checked.name) return null
            }
            if (only == null || includeSingleFile || padded) {
                RemoteWriteOwnerFence.check()
                val roster = ExactRpcJson.arrayBody(request("GET", "torrents/files?hash=$hash",
                    maxResponseBytes = 256 * 1024))
                if (roster.length() != checked.files.size) return null
                var next = 0L
                observedFiles = checked.files.mapIndexed { index, file ->
                    val actual = roster.optJSONObject(index) ?: return null
                    val range = actual.optJSONArray("piece_range") ?: return null
                    if (file.length <= 0L || file.offset != next * checked.pieceLength ||
                        actual.exactFileInteger("index") != index.toLong() ||
                        actual.opt("name") != checked.declaredBackingPath(file) ||
                        actual.exactFileInteger("size") != file.length || range.length() != 2 ||
                        exactWireInteger(range.opt(0)) != next) return null
                    next += 1L + (file.length - 1L) / checked.pieceLength
                    if (next > pieces || exactWireInteger(range.opt(1)) != next - 1L) return null
                    val rawPriority = actual.exactFileInteger("priority") ?: return null
                    nativePriorities += rawPriority
                    val priority = when (rawPriority) {
                        0L -> if (allowSkipped && only == null) ClientFilePriority.SKIP else return null
                        1L -> ClientFilePriority.NORMAL
                        6L, 7L -> ClientFilePriority.HIGH
                        else -> return null
                    }
                    ClientFile(index, checked.declaredBackingPath(file), file.length, null, priority)
                }
                val wanted = observedFiles.filter { it.priority != ClientFilePriority.SKIP }
                if (next != pieces || wanted.isEmpty() || row.exactFileInteger("size") != wanted.sumOf { it.sizeBytes })
                    return null
                if (allowSkipped && (legacy || state in setOf("stoppedDL", "stoppedUP")) && wanted.size < observedFiles.size) {
                    val completed = row.exactFileInteger("completed") ?: return null
                    val downloaded = row.exactFileInteger("downloaded") ?: return null
                    val complete = state == "stoppedUP"
                    val total = wanted.sumOf { it.sizeBytes }
                    if (complete || completed != 0L) {
                        if (completed !in 1L..total || complete != (completed == total) || downloaded <= 0L) return null
                        val progress = observedFiles.map { file ->
                            val value = exactProgressFraction(roster.getJSONObject(file.index).opt("progress")) ?: return null
                            if (file.priority == ClientFilePriority.SKIP && value != 0.0) return null
                            value
                        }
                        // A fraction cannot establish possession. Reject reports that contradict the byte counter.
                        if (wanted.none { progress[it.index] > 0.0 } || complete != wanted.all { progress[it.index] == 1.0 } ||
                            kotlin.math.abs(wanted.sumOf { it.sizeBytes * progress[it.index] } - completed) > 0.5) return null
                        selectionProgress = SelectionProgress(completed, downloaded, progress)
                    }
                }
                if (inspectExport != null) withContext(Dispatchers.Default) { inspectExport(requireNotNull(bytes)) }
            }
            identity
        }
        if (loginGeneration !== generation) return null
        return PieceMapIdentity(registeredAt, state, size, place, pieces.toInt(), definition, contentPath, observedFiles, nativePriorities, selectionProgress)
    }

    override suspend fun torrents(): List<ClientTorrent> = info(null)
    override suspend fun liveProgress(hashes: List<String>): List<ClientTorrent> =
        if (hashes.isEmpty()) emptyList() else info(hashes.joinToString("%7C") { ClientHashes.requireHash(it) })

    /** Two inconsistent observations. This is never evidence for a command or receipt. */
    internal class RegistrationAppeared : IOException(tr("rpc.q_bittorrent_client.qbittorrent_registration_appeared_during_the_read",
        "qBittorrent registration appeared during the read"))

    override suspend fun torrent(hash: String): ClientTorrent? {
        val exact = ClientHashes.requireHash(hash)
        val found = exactProtocolRow(info(exact), exact) { it.hash }
        if (found != null) return found
        // The hybrid's v1 topic need not be its WebUI locator. An empty filtered
        // reply alone cannot resolve a lost write or authorize a duplicate Add.
        val related = info(null).filter { it.hash == exact || it.reportedBep52?.identity?.v1 == exact }
        if (related.singleOrNull()?.let { it.hash == exact && it.reportedBep52 == null } == true)
            throw RegistrationAppeared()
        if (related.isNotEmpty())
            throw IOException(tr("rpc.q_bittorrent_client.the_inventory_still_contains_a_related_qbittorrent",
                "The inventory still contains a related qBittorrent registration"))
        return null
    }

    /** A read of the one job still registered as [expected], whose v2 hash [torrent] cannot name. */
    override suspend fun reportedTransfer(expected: QBittorrentReportedIdentity): ClientTorrent? =
        info(null).singleOrNull { it.reportedBep52 == expected }

    override suspend fun files(hash: String): List<ClientFile> =
        decodeFiles(fileRows(ClientHashes.requireHash(hash), null))

    override suspend fun searchFiles(hash: String, maxFiles: Int): List<ClientFile> {
        require(maxFiles in 1..10_000)
        val exact = ClientHashes.requireHash(hash)
        val rows = fileRows(exact, maxFiles)
        val files = decodeFiles(rows)
        if (files.isEmpty() || !rows.getJSONObject(0).has("index")) return files

        // Prove that this native API honors an exact index before relying on
        // its boundary response. Older clients may ignore the parameter.
        val endpoint = "torrents/files?hash=$exact&indexes="
        val last = files.single { it.index == files.lastIndex }
        val probe = ExactRpcJson.arrayBody(request("GET", endpoint + last.index, searchBounded = true))
        if (probe.length() > 1 && matchesReportedFiles(probe, files)) return files
        val tail = probe.optJSONObject(0)
        if (probe.length() != 1 || tail?.exactFileInteger("index") != last.index.toLong() ||
            tail.opt("name") != last.path || tail.exactFileInteger("size") != last.sizeBytes)
            throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_file_roster_changed_during_search",
                "qBittorrent file roster changed during search"))

        try {
            val successor = ExactRpcJson.arrayBody(request("GET", endpoint + files.size,
                searchBounded = true, classifyFileIndexEnd = true))
            // A legacy one-file roster has the same shape as a valid-index
            // probe, so recognize the ignored parameter here as well.
            if (files.size == 1 && matchesReportedFiles(successor, files)) return files
            throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_reported_a_file_beyond_the_search",
                "qBittorrent reported a file beyond the search roster or an ambiguous boundary"))
        } catch (_: FileIndexOutsideRoster) {
            return files
        }
    }

    private fun matchesReportedFiles(rows: JSONArray, files: List<ClientFile>): Boolean {
        if (rows.length() != files.size) return false
        val byIndex = files.associateBy { it.index }
        return exactIndexedFiles(rows).all { (index, row) ->
            val actual = byIndex.getValue(index)
            row.exactFileInteger("index") == index.toLong() &&
                row.opt("name") == actual.path && row.exactFileInteger("size") == actual.sizeBytes
        }
    }

    private suspend fun fileRows(exact: String, maxFiles: Int?): JSONArray {
        val rows = try { ExactRpcJson.arrayBody(request("GET", "torrents/files?hash=$exact", searchBounded = maxFiles != null)) } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (_: Exception) { throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_file_list",
            "Invalid qBittorrent file list")) }
        if (maxFiles != null && rows.length() > maxFiles) throw FileSearchLimitReached()
        return rows
    }

    /** Keep the native level for snapshots. The regular file view combines High and Maximum. */
    internal data class SnapshotFile(val index: Int, val path: String, val size: Long, val priority: Int)

    internal suspend fun snapshotFiles(hash: String, limit: Int): List<SnapshotFile> =
        exactIndexedFiles(fileRows(ClientHashes.requireHash(hash), limit)).map { (index, row) ->
            val size = row.exactFileInteger("size")?.takeIf { it >= 0 }
                ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_file_length", "Invalid qBittorrent file length"))
            val level = row.exactFileInteger("priority")?.takeIf { it in 0L..7L }
                ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_file_priority", "Invalid qBittorrent file priority"))
            SnapshotFile(index, row.exactFilePath("name"), size, level.toInt())
        }

    private fun decodeFiles(rows: JSONArray): List<ClientFile> =
        exactIndexedFiles(rows).map { (index, row) ->
            val size = row.exactFileInteger("size")?.takeIf { it >= 0 }
                ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_file_length", "Invalid qBittorrent file length"))
            val progress = exactProgressFraction(row.opt("progress"))
            ClientFile(
                index = index,
                path = row.exactFilePath("name"),
                sizeBytes = size,
                completedBytes = progress?.let { (size * it).toLong() },
                priority = when (row.exactFileInteger("priority")) {
                    0L -> ClientFilePriority.SKIP
                    1L -> ClientFilePriority.NORMAL
                    6L, 7L -> ClientFilePriority.HIGH
                    else -> throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_file_priority",
                        "Invalid qBittorrent file priority"))
                }
            )
        }

    override suspend fun add(request: ClientAddRequest) {
        val source = request.source
        postAdd(source.infoHash, (source as? ClientAddSource.Magnet)?.uri,
            (source as? ClientAddSource.TorrentFile)?.let { TorrentMetainfoReader.forNewRemoteAdd(it.bytes) },
            request.directory, request.startNow)
    }

    private suspend fun postAdd(
        expected: String, magnet: String?, document: ByteArray?, directory: String?, start: Boolean,
        reauthenticate: Boolean = true, beforeWrite: () -> Unit = {}
    ) {
        require((magnet == null) != (document == null))
        val boundary = "chunks-" + UUID.randomUUID().toString().replace("-", "")
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write(("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                .toByteArray(Charsets.UTF_8))
        }
        if (magnet != null) field("urls", magnet)
        else {
            out.write(("--$boundary\r\nContent-Disposition: form-data; name=\"torrents\"; " +
                "filename=\"$expected.torrent\"\r\nContent-Type: application/x-bittorrent\r\n\r\n")
                .toByteArray(Charsets.UTF_8))
            out.write(requireNotNull(document))
            out.write("\r\n".toByteArray())
        }
        directory?.let {
            // An explicit folder must never be overridden by category/automatic
            // torrent management, which can relocate payload files.
            field("savepath", it)
            field("autoTMM", "false")
        }
        // 4.x reads "paused"; 5.x reads "stopped". Send both, consistently.
        field("paused", (!start).toString())
        field("stopped", (!start).toString())
        out.write("--$boundary--\r\n".toByteArray())
        val reply = request("POST", "torrents/add", out.toByteArray(),
            "multipart/form-data; boundary=$boundary", mutating = true, reauthenticate = reauthenticate,
            beforeWrite = beforeWrite).trim()
        checkAddReply(reply, expected)
    }

    private fun checkAddReply(reply: String, expected: String) {
        if (reply == "Ok.") return // The legacy single-source success response.
        if (reply == "Fails.") throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_declined_the_add_duplicate_or_invalid",
            "qBittorrent declined the Add (duplicate or invalid)"))

        // The structured response can name the registered torrent. Missing,
        // pending, or conflicting evidence cannot be upgraded by inventory.
        val result = try { ExactRpcJson.objectBody(reply) } catch (_: IOException) { null }
        val added = result?.optJSONArray("added_torrent_ids")
        val pending = result?.let { exactWireInteger(it.opt("pending_count")) }
        val successes = result?.let { exactWireInteger(it.opt("success_count")) }
        val failures = result?.let { exactWireInteger(it.opt("failure_count")) }
        if (pending == 0L && successes == 0L && failures == 1L && added?.length() == 0) {
            throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_declined_the_add_duplicate_or_invalid",
                "qBittorrent declined the Add (duplicate or invalid)"))
        }
        if (pending == 0L && successes == 1L && failures == 0L && added?.length() == 1 &&
            (added.opt(0) as? String).equals(expected, ignoreCase = true)) return
        throw ClientWriteUncertainException(tr("rpc.q_bittorrent_client.qbittorrent_did_not_identify_the_add_result",
            "qBittorrent did not identify the Add result"))
    }

    /** Full roster only. A hybrid's v1 topic is not necessarily an address on the WebUI. */
    suspend fun reportedMagnet(
        identity: TorrentIdentity, afterAdd: Boolean = false, checking: QBittorrentReportedIdentity? = null,
        requireMetadata: Boolean = false, recoverHybrid: Boolean = false
    ): ClientTorrent? {
        val locator = requireNotNull(identity.v2).take(40)
        val topics = setOfNotNull(locator, identity.v1)
        suspend fun read(): ClientTorrent? {
            RemoteWriteOwnerFence.check()
            val rows = info(null, requireMetadataFor = locator.takeIf { requireMetadata || recoverHybrid },
                onlyIfHybrid = recoverHybrid && !requireMetadata, relatedTopics = topics)
            if (rows.isEmpty()) return null
            val row = rows.singleOrNull() ?: throw IOException(tr("rpc.q_bittorrent_client.related_qbittorrent_registration",
                "Related qBittorrent registration"))
            val observed = row.reportedBep52?.identity ?: throw IOException(tr("rpc.q_bittorrent_client.missing_full_identity",
                "Missing full identity"))
            // Only a resolved, stopped lookup may reveal a second topic. Preflight remains strict.
            if (observed != identity && !((requireMetadata || recoverHybrid) && identity.v1 == null && observed.v2 == identity.v2))
                throw IOException(tr("rpc.q_bittorrent_client.related_qbittorrent_registration", "Related qBittorrent registration"))
            return row
        }
        var prior = read()
        if (checking != null && prior?.reportedBep52 != checking) throw IOException(tr("rpc.q_bittorrent_client.registration_changed",
            "Registration changed"))
        val generation = loginGeneration
        // A newly acknowledged registration may appear between reads, then finish checking.
        // Only those forward transitions allow another read. Never accept a single observation.
        repeat(3) {
            val current = read()
            val previous = prior
            if (generation !== loginGeneration) throw IOException(tr("rpc.q_bittorrent_client.the_qbittorrent_session_changed",
                "The qBittorrent session changed"))
            if (previous?.reportedBep52 == current?.reportedBep52 && previous?.runState == current?.runState)
                return current
            if (!afterAdd || current == null || previous != null &&
                (previous.reportedBep52 != current.reportedBep52 || previous.runState != ClientRunState.CHECKING ||
                    current.runState != ClientRunState.STOPPED)) throw IOException(tr("common.the_qbittorrent_registration_changed",
                        "The qBittorrent registration changed"))
            prior = current
        }
        throw IOException(tr("rpc.q_bittorrent_client.the_qbittorrent_registration_did_not_settle",
            "The qBittorrent registration did not settle"))
    }

    suspend fun matchesMagnetDefault(folder: String) = request("GET", "app/defaultSavePath") == folder

    /** User-initiated readback only. A matching magnet alone cannot confirm a document. */
    suspend fun reportedDocument(identity: TorrentIdentity, folder: String): ClientTorrent? {
        require(kotlinx.coroutines.currentCoroutineContext()[RemoteWriteOwnerFence] != null)
        RemoteWriteOwnerFence.check()
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        require(version in fullIdentityVersions)
        val generation = loginGeneration
        val row = reportedMagnet(identity)
        RemoteWriteOwnerFence.check()
        require(generation === loginGeneration)
        if (row == null) return null
        require(row.runState == ClientRunState.STOPPED && ClientHashes.sameDirectory(folder, row.downloadDirectory) &&
            confirmsDocument(row, folder, version, generation))
        RemoteWriteOwnerFence.check()
        return row
    }

    private suspend fun confirmsDocument(row: ClientTorrent, folder: String, version: String, generation: Any): Boolean {
        val registration = requireNotNull(row.reportedBep52)
        val report = stableFileReport(registration, version, pinnedGeneration = generation) ?: return false
        RemoteWriteOwnerFence.check()
        return report.nativePriorities.all { it == 1L } &&
            report.contentPath?.startsWith(folder.trimEnd('/') + "/") == true
    }

    suspend fun registerStoppedDefinition(
        uri: String?, bytes: ByteArray?, identity: TorrentIdentity, folder: String, stopOnMetadata: Boolean = false,
        prepare: suspend () -> Boolean, beforeWrite: () -> Unit
    ): ClientOperationOutcome {
        val locator = requireNotNull(identity.v2).take(40)
        val hash = requireNotNull(identity.v2)
        fun refused() = ClientOperationOutcome.Refused(hash, tr("rpc.q_bittorrent_client.check_the_source_client_version_folder_and",
            "Check the source, client version, folder and existing jobs"))
        var sent = false
        return try {
            if (kotlinx.coroutines.currentCoroutineContext()[RemoteWriteOwnerFence] == null ||
                !QBittorrentMagnet.validFolder(folder) || (uri == null) == (bytes == null)) return refused()
            if (uri != null && QBittorrentMagnet.parse(uri) != identity) return refused()
            val document = bytes?.let { withContext(Dispatchers.Default) {
                TorrentMetainfoReader.checkedRemoteV2Document(it, identity)
            } }
            val version = request("GET", "app/version", maxResponseBytes = 64).trim()
            if (version !in fullIdentityVersions) return refused()
            // The 5.3.1 URL cache belongs to one WebSession. This client logs in without an
            // existing SID and never calls parseMetadata/fetchMetadata to populate that cache.
            if (stopOnMetadata && (uri == null ||
                    io.github.gamesbyian.chunks.engine.LocalPeerDefinition.forLocalReview(uri) == null)) return refused()
            val generation = loginGeneration
            if (reportedMagnet(identity) != null || generation !== loginGeneration || !prepare() ||
                reportedMagnet(identity) != null || generation !== loginGeneration) return refused()
            RemoteWriteOwnerFence.check()
            if (document != null || stopOnMetadata) {
                val prefs = ExactRpcJson.objectBody(request("GET", "app/preferences",
                    maxResponseBytes = PREFERENCES_MAX_BYTES, reauthenticate = false))
                if (prefs.opt("temp_path_enabled") != false)
                    return ClientOperationOutcome.Refused(hash, tr("rpc.q_bittorrent_client.use_a_client_without_a_separate_incomplete",
                        "Use a client without a separate incomplete folder"))
                if (stopOnMetadata && (prefs.opt("queueing_enabled") != false || prefs.opt("add_trackers_enabled") != false ||
                        prefs.opt("add_trackers_from_url_enabled") != false))
                    return ClientOperationOutcome.Refused(hash, tr("rpc.q_bittorrent_client.metadata_lookup_requires_queueing_and_automatic_tracker",
                        "Metadata lookup requires queueing and automatic tracker additions off"))
            }
            fun dispatch() {
                if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                beforeWrite()
                sent = true
            }
            try {
                if (document != null) postAdd(locator, null, document, folder, start = false,
                    reauthenticate = false, beforeWrite = ::dispatch)
                else {
                    val body = "urls=" + URLEncoder.encode(requireNotNull(uri), "UTF-8") +
                        "&savepath=" + URLEncoder.encode(folder, "UTF-8") + "&autoTMM=false" +
                        if (stopOnMetadata) "&stopped=false&stopCondition=MetadataReceived" else "&stopped=true&paused=true"
                    val reply = request("POST", "torrents/add", body.toByteArray(Charsets.UTF_8),
                        mutating = true, reauthenticate = false, beforeWrite = ::dispatch).trim()
                    checkAddReply(reply, locator)
                }
            } catch (_: ClientRefusedException) {
                return ClientOperationOutcome.Refused(hash, tr("rpc.q_bittorrent_client.qbittorrent_declined_the_registration",
                    "qBittorrent declined the registration"))
            }
            if (stopOnMetadata) {
                // During lookup the WebUI can report metaDL, checking, or no row yet.
                // Let the normal read-only observer settle these without issuing another Add.
                val row = try {
                    reportedMagnet(identity, requireMetadata = true)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: IOException) { null }
                if (row != null && generation === loginGeneration && ClientHashes.sameDirectory(folder, row.downloadDirectory))
                    return ClientOperationOutcome.Verified(hash, row)
                return ClientOperationOutcome.Pending(hash, null, tr("rpc.q_bittorrent_client.check_metadata_and_stopped_state_in_transfers",
                    "Check metadata and stopped state in Transfers without adding again"))
            }
            var checking: QBittorrentReportedIdentity? = null
            repeat(6) {
                val row = reportedMagnet(identity, afterAdd = true, checking = checking)
                if (checking != null && checking != row?.reportedBep52) throw IOException(tr("rpc.q_bittorrent_client.registration_changed",
                    "Registration changed"))
                if (row?.runState == ClientRunState.CHECKING &&
                    ClientHashes.sameDirectory(folder, row.downloadDirectory) && it < 5) {
                    checking = requireNotNull(row.reportedBep52)
                    kotlinx.coroutines.delay(500)
                    return@repeat
                }
                if (generation !== loginGeneration) throw IOException(tr("common.session_changed", "Session changed"))
                if (row != null) {
                    if (row.runState == ClientRunState.STOPPED && ClientHashes.sameDirectory(folder, row.downloadDirectory)) {
                        if (document != null) {
                            if (!confirmsDocument(row, folder, version, generation))
                                return ClientOperationOutcome.Pending(hash, row, tr("rpc.q_bittorrent_client.check_the_definition_and_file_choices",
                                    "Check the definition and file choices"))
                        }
                        return ClientOperationOutcome.Verified(hash, row)
                    }
                    return ClientOperationOutcome.Pending(hash, row, tr("rpc.q_bittorrent_client.check_the_stopped_state_and_folder",
                        "Check the stopped state and folder"))
                }
                if (it < 5) kotlinx.coroutines.delay(500)
            }
            ClientOperationOutcome.Pending(hash, null, tr("rpc.q_bittorrent_client.the_full_registration_was_not_confirmed",
                "The full registration was not confirmed"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (sent) ClientOperationOutcome.Uncertain(hash, tr("rpc.q_bittorrent_client.check_the_full_registration_without_retrying",
                "Check the full registration without retrying")) else refused()
        }
    }

    override suspend fun fullJob(identity: TorrentIdentity): FullJob? {
        requireFullJobVersion()
        return reportedMagnet(identity)?.let { row ->
            FullJob(identity, row.name, row.runState, row.downloadDirectory, requireNotNull(row.reportedBep52))
        }
    }

    private suspend fun requireFullJobVersion() {
        if (request("GET", "app/version", maxResponseBytes = 64).trim() !in fullIdentityVersions)
            throw IOException(tr("rpc.q_bittorrent_client.full_identity_jobs_need_qbittorrent",
                "Full-identity jobs need qBittorrent {fullIDENTITYVERSIONSTEXT}",
                FULL_IDENTITY_VERSIONS_TEXT))
    }

    override suspend fun fullDefinition(job: FullJob): ByteArray? {
        requireFullJobVersion()
        val generation = loginGeneration
        val bytes = exportDefinition(requireNotNull(job.identity.v2).take(40), generation) ?: return null
        // A definition that cannot be registered faithfully throws, and the Copy is refused.
        val checked = withContext(Dispatchers.Default) { TorrentMetainfoReader.checkedRemoteV2Document(bytes, job.identity) }
        return checked.takeIf { fullJob(job.identity)?.registration == job.registration && generation === loginGeneration }
    }

    override suspend fun addFullStopped(
        identity: TorrentIdentity, definition: ByteArray, approvedFolder: String?, beforeWrite: () -> Unit
    ): ClientOperationOutcome {
        val key = identity.storedIdentity()
        val folder = try { session().defaultDownloadDirectory }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
            ?: return ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.the_destinations_default_folder_could_not_be",
                "The destination's default folder could not be read"))
        if (approvedFolder != null && folder != approvedFolder)
            return ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.the_destinations_default_folder_changed_nothing_was",
                "The destination's default folder changed; nothing was added"))
        return registerStoppedDefinition(null, definition, identity, folder,
            prepare = { true }, beforeWrite = beforeWrite).under(key)
    }

    override suspend fun removeFullJob(job: FullJob, beforeWrite: () -> Unit) =
        removeFull(job, deleteFiles = false, beforeWrite)

    override val deletesFullJobFiles get() = true

    override suspend fun removeFullJobAndFiles(job: FullJob, beforeWrite: () -> Unit) =
        removeFull(job, deleteFiles = true, beforeWrite)

    private suspend fun removeFull(job: FullJob, deleteFiles: Boolean, beforeWrite: () -> Unit): ClientOperationOutcome {
        val key = job.identity.storedIdentity()
        var sent = false
        return try {
            if (kotlinx.coroutines.currentCoroutineContext()[RemoteWriteOwnerFence] == null ||
                fullJob(job.identity)?.registration != job.registration)
                return ClientOperationOutcome.Refused(key, tr("common.the_source_job_changed_source_kept",
                    "The source job changed; source kept"))
            val generation = loginGeneration
            if (deleteFiles) {
                val row = reportedTransfer(job.registration as QBittorrentReportedIdentity)
                    ?: return ClientOperationOutcome.Refused(key, tr("common.the_source_job_changed_source_kept",
                        "The source job changed; source kept"))
                ClientPayloadOverlap.refusal(this, row)?.let { return ClientOperationOutcome.Refused(key, it) }
            }
            RemoteWriteOwnerFence.check()
            form("torrents/delete", "hashes" to requireNotNull(job.identity.v2).take(40), "deleteFiles" to "$deleteFiles",
                reauthenticate = false, beforeWrite = {
                    if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                    beforeWrite()
                    sent = true
                })
            repeat(4) { attempt ->
                if (attempt > 0) kotlinx.coroutines.delay(500)
                if (reportedMagnet(job.identity) == null && generation === loginGeneration)
                    return if (deleteFiles) ClientOperationOutcome.Pending(key, null,
                        tr("common.downloaded_file_deletion_is_not_independently_verified",
                            "Downloaded-file deletion is not independently verified"), registrationAbsent = true)
                    else ClientOperationOutcome.Verified(key, null)
            }
            ClientOperationOutcome.Pending(key, null, tr("common.still_registered", "Still registered"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: ClientRefusedException) {
            ClientOperationOutcome.Refused(key, refused.message ?: tr("rpc.q_bittorrent_client.qbittorrent_declined_the_removal",
                "qBittorrent declined the removal"))
        } catch (_: Exception) {
            if (sent) ClientOperationOutcome.Uncertain(key, tr("common.check_the_original_job_without_retrying",
                "Check the original job without retrying"))
            else ClientOperationOutcome.Refused(key, tr("common.could_not_verify_the_source_before_removing",
                "Could not verify the source before removing its job"))
        }
    }

    fun ownsProfile(profileId: String) = io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
        RemoteBackendKind.QBITTORRENT, auth.endpoint, auth.username).value == profileId

    /** Reconciliation only establishes membership, never the effect of an earlier command. */
    suspend fun reportedMembership(key: String, lookup: Boolean = false): Boolean {
        val identity = if (key.length == 64) TorrentIdentity(null, key) else requireNotNull(TorrentIdentity.decode(key))
        val locator = requireNotNull(identity.v2).take(40)
        suspend fun member(): QBittorrentReportedIdentity? {
            val rows = info(null)
            val related = rows.filter { it.hash == locator || identity.v1 != null &&
                (it.hash == identity.v1 || it.reportedBep52?.identity?.v1 == identity.v1) }
            if (related.isEmpty()) return null
            // A lookup can acquire its second topic while Start or Stop is in flight. This establishes
            // membership only, never that either took effect or that another command is authorized.
            return related.singleOrNull()?.reportedBep52?.takeIf {
                it.identity == identity || lookup && identity.v1 == null && it.identity.v2 == identity.v2
            }
                ?: throw IOException(tr("rpc.q_bittorrent_client.a_related_qbittorrent_registration_needs_review",
                    "A related qBittorrent registration needs review"))
        }
        val first = member()
        val generation = loginGeneration
        if (first != member() || generation !== loginGeneration) throw IOException(tr("rpc.q_bittorrent_client.the_qbittorrent_inventory_changed",
            "The qBittorrent inventory changed"))
        return first != null
    }

    enum class CapDirection(/** Its name in a copied settings file. */ val wire: String, private val labelMessage: Message, val readPath: String, val writePath: String) {
        UPLOAD("upload", message("common.upload_2", "upload"), "torrents/uploadLimit", "torrents/setUploadLimit"),
        DOWNLOAD("download", message("common.download_2", "download"), "torrents/downloadLimit", "torrents/setDownloadLimit");
        val label: String get() = labelMessage.text
    }

    class CapReview internal constructor(val current: Long, private val change: suspend (Long) -> ClientOperationOutcome) {
        suspend fun apply(bytesPerSecond: Long) = change(bytesPerSecond)
        override fun toString() = "qBittorrent transfer limit (redacted)"
    }

    /** The scalar alone cannot identify a BEP 52 owner. Bind it to both the complete definition and roster. */
    suspend fun reviewReportedCap(expected: QBittorrentReportedIdentity, direction: CapDirection = CapDirection.UPLOAD,
        document: RunDocument? = null): CapReview? = optionalRead {
        if (kotlinx.coroutines.currentCoroutineContext()[RemoteWriteOwnerFence] == null) return@optionalRead null
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        if (version !in fullIdentityVersions) return@optionalRead null
        val generation = loginGeneration
        val locator = expected.locator
        var reviewedState: ClientRunState? = null
        suspend fun registered(): Boolean {
            val job = info(null).singleOrNull { it.reportedBep52 == expected } ?: return false
            if (document != null) {
                if (job.runState !in setOf(ClientRunState.STOPPED, ClientRunState.DOWNLOADING, ClientRunState.SEEDING) ||
                    reviewedState != null && job.runState != reviewedState) return false
                reviewedState = job.runState
            }
            return generation === loginGeneration
        }
        var reviewedFiles: PieceMapIdentity? = null
        suspend fun read(): Long? {
            if (!registered()) return null
            if (document == null) {
                val bytes = exportDefinition(locator, generation) ?: return null
                if (withContext(Dispatchers.Default) { TorrentMetainfoReader.inspectV2(bytes).identity } != expected.identity)
                    return null
            } else {
                val files = stableFileReport(expected, version, pinnedGeneration = generation, document = document,
                    allowActiveDocument = true, allowSkipped = true)
                    ?: return null
                if (stateOf(files.state) != reviewedState || reviewedFiles != null && reviewedFiles != files) return null
                reviewedFiles = files
            }
            if (!registered()) return null
            val value = readTransferCap(locator, direction) ?: return null
            return value.takeIf { registered() }
        }
        capReview(expected.receiptHash, locator, direction, generation, ::read)
    }

    class SequenceReview(val on: Boolean, val toggle: suspend () -> ClientOperationOutcome)

    // The supported versions expose only a toggle. Never replay a lost response.
    suspend fun reviewV1Sequence(hash: String, firstLast: Boolean = false): SequenceReview? = reviewSequence(hash, firstLast, null)

    /** The same review for a v2 or hybrid job, kept only while exactly this registration is listed. */
    suspend fun reviewReportedSequence(expected: QBittorrentReportedIdentity, firstLast: Boolean = false): SequenceReview? =
        reviewSequence(expected.locator, firstLast, expected)

    private suspend fun reviewSequence(hash: String, firstLast: Boolean, registration: QBittorrentReportedIdentity?): SequenceReview? = optionalRead {
        if (kotlinx.coroutines.currentCoroutineContext()[RemoteWriteOwnerFence] == null) return@optionalRead null
        val exact = ClientHashes.requireHash(hash)
        val key = registration?.receiptHash ?: exact
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        if (version !in v1TransferSettingsVersions) return@optionalRead null
        val owner = requireV1Owner(exact, fullRosterVersion = version, registration = registration)
        val before = owner.sequence ?: return@optionalRead null
        val used = java.util.concurrent.atomic.AtomicBoolean()
        suspend fun read() = requireV1Owner(exact, owner, fullRosterVersion = version, registration = registration).sequence
        val conflictingPreference = if (firstLast) before.on else before.edges
        if (conflictingPreference) return@optionalRead null
        val method = if (firstLast) "toggleFirstLastPiecePrio" else "toggleSequentialDownload"
        SequenceReview(if (firstLast) before.edges else before.on) change@{
            fun refused() = ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.check_this_stopped_transfer_and_its_piece",
                "Check this stopped transfer and its piece preference again"))
            val context = kotlinx.coroutines.currentCoroutineContext()
            val boundary = context[ClientOperationWriteBoundary] ?: return@change refused()
            if (context[RemoteWriteOwnerFence] == null || !used.compareAndSet(false, true)) return@change refused()
            var sent = false
            try {
                if (read() != before) return@change refused()
                form("torrents/$method", "hashes" to exact, reauthenticate = false) {
                    owner.requireCurrent()
                    boundary.beforeWrite()
                    sent = true
                }
                val expected = if (firstLast) before.copy(edges = !before.edges) else before.copy(on = !before.on)
                if (read() == expected && read() == expected) ClientOperationOutcome.Verified(key, null)
                else ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.refresh_the_piece_preference_before_making_another",
                    "Refresh the piece preference before making another change."))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (sent) ClientOperationOutcome.Uncertain(key, tr("rpc.q_bittorrent_client.check_the_piece_preference_without_repeating_the",
                    "Check the piece preference without repeating the toggle."))
                else refused()
            }
        }
    }

    suspend fun reviewV1Cap(hash: String, direction: CapDirection): CapReview? = optionalRead {
        if (kotlinx.coroutines.currentCoroutineContext()[RemoteWriteOwnerFence] == null) return@optionalRead null
        val exact = ClientHashes.requireHash(hash)
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        if (version !in v1TransferSettingsVersions) return@optionalRead null
        val generation = loginGeneration
        var owner: V1WriteOwner? = null
        suspend fun read(): Long? {
            owner = requireV1Owner(exact, owner, fullRosterVersion = version, anyState = true)
            if (generation !== loginGeneration) return null
            val value = readTransferCap(exact, direction) ?: return null
            requireV1Owner(exact, owner, fullRosterVersion = version, anyState = true)
            return value
        }
        capReview(exact, exact, direction, generation, ::read)
    }

    private suspend fun capReview(key: String, locator: String, direction: CapDirection, generation: Any,
        read: suspend () -> Long?): CapReview? {
        val before = read() ?: return null
        val used = java.util.concurrent.atomic.AtomicBoolean()
        return CapReview(before) change@{ target ->
            fun refused() = ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.review_the_current_qbittorrent_limit_again",
                "Review the current qBittorrent {directionLabel} limit again",
                direction.label))
            val context = kotlinx.coroutines.currentCoroutineContext()
            val boundary = context[ClientOperationWriteBoundary] ?: return@change refused()
            if (context[RemoteWriteOwnerFence] == null || target !in 0..Int.MAX_VALUE.toLong() ||
                target == before || !used.compareAndSet(false, true)) return@change refused()
            var sent = false
            try {
                if (read() != before) return@change refused()
                form(direction.writePath, "hashes" to locator,
                    "limit" to if (target == 0L) "-1" else target.toString(), reauthenticate = false) {
                    if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                    boundary.beforeWrite()
                    sent = true
                }
                if (read() == target) ClientOperationOutcome.Verified(key, null)
                else ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.the_limit_was_not_confirmed",
                    "The {directionLabel} limit was not confirmed",
                    direction.label))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (sent) ClientOperationOutcome.Uncertain(key, tr("rpc.q_bittorrent_client.check_the_limit_without_retrying",
                    "Check the {directionLabel} limit without retrying",
                    direction.label)) else refused()
            }
        }
    }

    enum class WantedPriority(val wire: Long, private val labelMessage: Message) {
        SKIP(0, message("common.skip", "Skip")), NORMAL(1, message("common.normal", "Normal")), HIGH(6, message("common.high", "High")), MAXIMUM(7, message("common.maximum", "Maximum"));
        val label: String get() = labelMessage.text
    }

    class PriorityReview internal constructor(
        val files: List<ClientFile>,
        private val levels: List<WantedPriority>,
        val canSelect: Boolean,
        val startSelected: (suspend () -> ClientOperationOutcome)?,
        val completedBytes: Long? = null,
        private val change: suspend (Set<Int>, WantedPriority) -> ClientOperationOutcome
    ) {
        fun priority(index: Int) = levels[index]
        suspend fun set(index: Int, target: WantedPriority) = change(setOf(index), target)
        /** All of [indices] in one request. Files that already have [target] are left out. */
        suspend fun set(indices: Set<Int>, target: WantedPriority) = change(indices.filterTo(LinkedHashSet()) { levels.getOrNull(it) != target }, target)

        /** Whether [indices] may take [target]: at least one file stays wanted, and Skip changes only where it can be verified. */
        fun allows(indices: Set<Int>, target: WantedPriority): Boolean {
            val changed = indices.filter { it in levels.indices && levels[it] != target }
            if (changed.isEmpty()) return false
            if (target != WantedPriority.SKIP) return canSelect || changed.none { levels[it] == WantedPriority.SKIP }
            return canSelect && levels.indices.any { levels[it] != WantedPriority.SKIP && it !in indices }
        }
        override fun toString() = "qBittorrent file priorities (redacted)"
    }

    // Changing wanted status can move existing files on some configurations.
    private suspend fun selectionReady(
        job: QBittorrentReportedIdentity, generation: Any, report: PieceMapIdentity
    ): Boolean {
        val prefs = ExactRpcJson.objectBody(request("GET", "app/preferences",
            maxResponseBytes = PREFERENCES_MAX_BYTES, reauthenticate = false))
        if (listOf("use_unwanted_folder", "temp_path_enabled", "incomplete_files_ext", "preallocate_all")
                .any { prefs.opt(it) != false }) return false
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=${job.locator}",
            maxResponseBytes = 32_768, reauthenticate = false))
        val row = rows.optJSONObject(0) ?: return false
        return rows.length() == 1 && row.opt("hash") == job.locator &&
            QBittorrentReportedIdentity.read(row, job.locator) == job && row.opt("download_path") == "" &&
            row.opt("state") == report.state && row.exactFileInteger("completed") == (report.selectionProgress?.completed ?: 0L) &&
            row.exactFileInteger("downloaded") == (report.selectionProgress?.downloaded ?: 0L) && row.opt("content_path") == report.contentPath &&
            row.exactFileInteger("total_size") == report.size && metadataPending(row) == false &&
            row.exactFileInteger("size") == report.files.filter { it.priority != ClientFilePriority.SKIP }.sumOf { it.sizeBytes } &&
            generation === loginGeneration && sameFileChoices(job, report) && generation === loginGeneration
    }

    /** The displayed paths, native levels and write are scoped to this same authenticated session. */
    suspend fun reviewReportedPriorities(expected: QBittorrentReportedIdentity, document: RunDocument? = null): PriorityReview? = optionalRead {
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        val generation = loginGeneration
        val before = stableFileReport(expected, version, pinnedGeneration = generation, document = document, allowSkipped = true) ?: return@optionalRead null
        // The shared file model folds Maximum into High. Review and verify the exact wire level.
        val levels = before.nativePriorities.map { raw ->
            WantedPriority.entries.singleOrNull { it.wire == raw } ?: return@optionalRead null
        }
        val used = java.util.concurrent.atomic.AtomicBoolean()
        val ready = before.files.size > 1 &&
            (before.state == "stoppedDL" || before.state == "stoppedUP" && before.selectionProgress != null) &&
            optionalRead { selectionReady(expected, generation, before) } == true
        val selectable = ready && before.selectionProgress == null
        val start: (suspend () -> ClientOperationOutcome)? = if (!ready || WantedPriority.SKIP !in levels) null else {
            {
                if (generation !== loginGeneration || !used.compareAndSet(false, true))
                    ClientOperationOutcome.Refused(expected.receiptHash, tr("rpc.q_bittorrent_client.review_the_file_selection_again",
                        "Review the file selection again"))
                else setReviewedStarted(expected, true, false, document, before, generation)
            }
        }
        PriorityReview(java.util.Collections.unmodifiableList(before.files), levels, selectable, start, before.selectionProgress?.completed) change@{ indices, target ->
            val key = expected.receiptHash
            fun refused() = ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.review_the_stopped_transfer_and_file_priorities",
                "Review the stopped transfer and file priorities again"))
            val context = kotlinx.coroutines.currentCoroutineContext()
            val boundary = context[ClientOperationWriteBoundary] ?: return@change refused()
            if (indices.isEmpty() || indices.any { it !in before.files.indices || levels[it] == target } || context[RemoteWriteOwnerFence] == null ||
                generation !== loginGeneration || !used.compareAndSet(false, true)) return@change refused()
            val value = target.wire
            val selection = target == WantedPriority.SKIP || indices.any { levels[it] == WantedPriority.SKIP }
            if (selection && (!selectable || target == WantedPriority.SKIP && levels.indices.none { levels[it] != WantedPriority.SKIP && it !in indices }))
                return@change refused()
            val level = when (target) {
                WantedPriority.SKIP -> ClientFilePriority.SKIP
                WantedPriority.NORMAL -> ClientFilePriority.NORMAL
                else -> ClientFilePriority.HIGH
            }
            val wanted = before.copy(
                files = before.files.mapIndexed { i, file -> if (i in indices) file.copy(priority = level) else file },
                nativePriorities = before.nativePriorities.mapIndexed { i, old -> if (i in indices) value else old })
            var dispatched = false
            try {
                suspend fun read() = stableFileReport(expected, version, pinnedGeneration = generation, document = document, allowSkipped = true)
                suspend fun stopped() = info(null).singleOrNull { it.reportedBep52 == expected }?.runState ==
                    ClientRunState.STOPPED && generation === loginGeneration
                if (read() != before || !stopped() || selection && !selectionReady(expected, generation, before)) return@change refused()
                form("torrents/filePrio", "hash" to expected.locator, "id" to indices.sorted().joinToString("|"),
                    "priority" to value.toString(), reauthenticate = false) {
                    if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                    boundary.beforeWrite()
                    dispatched = true
                }
                if (selection) {
                    val bytes = wanted.files.filter { it.priority != ClientFilePriority.SKIP }.sumOf { it.sizeBytes }
                    for (attempt in 1..6) {
                        if (info(null).singleOrNull { it.reportedBep52 == expected }?.totalBytes == bytes) break
                        kotlinx.coroutines.delay(400)
                    }
                }
                if (read() == wanted && stopped() && (!selection || selectionReady(expected, generation, wanted))) ClientOperationOutcome.Verified(key, null)
                else ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.the_complete_file_list_could_not_be",
                    "The complete file list could not be confirmed"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (dispatched) ClientOperationOutcome.Uncertain(key, tr("rpc.q_bittorrent_client.check_priorities_without_retrying",
                    "Check priorities without retrying")) else refused()
            }
        }
    }

    override suspend fun seedRefusal(folder: String, identity: TorrentIdentity, definition: ByteArray): String? {
        val document = withContext(Dispatchers.Default) {
            try {
                TorrentMetainfoReader.checkedRemoteV2Document(definition, identity)
                TorrentMetainfoReader.inspectV2(definition)
            } catch (_: IllegalArgumentException) { null }
        } ?: return tr("rpc.q_bittorrent_client.a_v2_or_hybrid_torrent_with_web",
            "A v2 or hybrid torrent with web mirrors, DHT nodes, related torrents, an empty file, more than 256 files or more than " +
            "{maxPIECES} pieces cannot be handed to qBittorrent from here.",
            ReportedPieceMap.MAX_PIECES)
        // The client may count padding after the only file of a pure v2 torrent, which its reports cannot tell from another size.
        if (identity.v1 == null && document.files.singleOrNull()?.let { it.length % document.pieceLength != 0L } == true)
            return tr("rpc.q_bittorrent_client.qbittorrents_report_cannot_confirm_a_v2_only",
                "qBittorrent's report cannot confirm a v2-only torrent of one file like this. Create it as a hybrid torrent instead.")
        if (!QBittorrentMagnet.validFolder(folder)) return tr("rpc.q_bittorrent_client.that_folders_name_cannot_be_used_with",
            "That folder's name cannot be used with this client.")
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        return when {
            version !in pieceMapVersions -> tr("rpc.q_bittorrent_client.seeding_a_v2_or_hybrid_torrent_from",
                "Seeding a v2 or hybrid torrent from qBittorrent needs version {fullIDENTITYVERSIONSTEXT}.",
                FULL_IDENTITY_VERSIONS_TEXT)
            !recoverySettingsSafe(version) -> tr("rpc.q_bittorrent_client.this_qbittorrent_has_queueing_seeding_limits_an",
                "This qBittorrent has queueing, seeding limits, an incomplete folder, file backups or a finished action turned on, so " +
                "an uploaded v2 or hybrid torrent cannot be checked safely there.")
            reportedMagnet(identity) != null -> tr("common.this_torrent_is_already_in_that_client",
                "This torrent is already in that client.")
            else -> null
        }
    }

    override suspend fun addStoppedIn(folder: String, identity: TorrentIdentity, definition: ByteArray): ClientOperationOutcome =
        registerStoppedDefinition(null, definition, identity, folder, prepare = { true }, beforeWrite = {})

    override suspend fun startReported(expected: QBittorrentReportedIdentity, definition: ByteArray): ClientOperationOutcome {
        val document = withContext(Dispatchers.Default) { RunDocument.check(expected, definition) }
        return setReviewedStarted(expected, start = true, metadataOnly = false, document, null, null, completeOnly = true)
    }

    override suspend fun reportedPeerSource(identity: TorrentIdentity, label: String, host: String): RemotePeerSource {
        val job = reportedMagnet(identity) ?: throw ClientRefusedException(tr("common.no_longer_lists_this_transfer_2",
            "{label} no longer lists this transfer.",
            label))
        val private = reportedSeedingFacts(requireNotNull(job.reportedBep52))?.isPrivate
            ?: throw ClientRefusedException(tr("common.did_not_say_whether_this_torrent_is",
                "{label} did not say whether this torrent is private.",
                label))
        val port = nativeNetwork()?.listenPort?.takeIf { it in 1L..65_535L }
            ?: throw ClientRefusedException(tr("common.did_not_report_one_exact_bittorrent_listening",
                "{label} did not report one exact BitTorrent listening port.",
                label))
        return RemotePeerSource(host, null, port, private,
            isActive = job.runState == ClientRunState.DOWNLOADING || job.runState == ClientRunState.SEEDING, client = label)
    }

    /** Reuse existing data only from a stopped, empty registration. forceRecheck temporarily starts it. */
    override suspend fun checkExistingData(expected: QBittorrentReportedIdentity): ClientOperationOutcome {
        val key = expected.receiptHash
        fun refused() = ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.check_the_empty_stopped_registration_file_paths",
            "Check the empty stopped registration, file paths and automation settings"))
        val context = kotlinx.coroutines.currentCoroutineContext()
        val boundary = context[ClientOperationWriteBoundary] ?: return refused()
        if (context[RemoteWriteOwnerFence] == null || expected.place.split('/').any { it == "." || it == ".." })
            return refused()
        var dispatched = false
        return try {
            val version = request("GET", "app/version", maxResponseBytes = 64).trim()
            if (version !in pieceMapVersions) return refused()
            val generation = loginGeneration
            suspend fun snapshot() = stableFileReport(expected, version, pinnedGeneration = generation)
            suspend fun registered() = info(null).singleOrNull { it.reportedBep52 == expected }
                ?.takeIf { generation === loginGeneration && it.runState == ClientRunState.STOPPED }
            if (registered()?.completedBytes != 0L) return refused()
            val before = snapshot() ?: return refused()
            if (before.state != "stoppedDL" ||
                before.contentPath?.startsWith(expected.place.trimEnd('/') + "/") != true ||
                !checkRecoveryPieces(expected, before, complete = false) || !recoverySettingsSafe(version) ||
                !recoveryRegistration(expected, before, complete = false) ||
                !checkRecoveryFiles(expected, before, complete = false)) return refused()
            form("torrents/recheck", "hashes" to expected.locator, reauthenticate = false) {
                if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                boundary.beforeWrite()
                dispatched = true
            }
            // Short checks can finish between polls. Require a transition from no pieces to every piece.
            val after = before.copy(state = "stoppedUP")
            repeat(12) {
                kotlinx.coroutines.delay(500)
                if (registered()?.completedBytes == before.files.sumOf { it.sizeBytes }) {
                    if (snapshot() == after && checkRecoveryPieces(expected, after, complete = true) &&
                        checkRecoveryFiles(expected, after, complete = true) &&
                        recoveryRegistration(expected, after, complete = true) && generation === loginGeneration)
                        return ClientOperationOutcome.Verified(key, null)
                    return ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.check_the_stopped_files_and_pieces_in",
                        "Check the stopped files and pieces in qBittorrent"))
                }
            }
            ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.complete_stopped_data_was_not_confirmed",
                "Complete stopped data was not confirmed"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched) ClientOperationOutcome.Uncertain(key, tr("rpc.q_bittorrent_client.check_existing_data_without_retrying",
                "Check existing data without retrying")) else refused()
        }
    }

    private suspend fun recoverySettingsSafe(version: String): Boolean {
        val prefs = ExactRpcJson.objectBody(request("GET", "app/preferences",
            maxResponseBytes = PREFERENCES_MAX_BYTES, reauthenticate = false))
        val backupsOff = when (version) {
            in fullIdentityVersions - PIECE_MAP_VERSION -> prefs.opt("export_dir_fin") == ""
            PIECE_MAP_VERSION -> prefs.opt("torrent_files_finished_backup_dir_enabled") == false &&
                prefs.opt("torrent_files_backup_enabled") == false
            else -> false
        }
        return backupsOff && listOf("queueing_enabled", "temp_path_enabled", "incomplete_files_ext", "preallocate_all",
            "autorun_enabled", "mail_notification_enabled", "use_category_paths_in_manual_mode",
            "max_ratio_enabled", "max_seeding_time_enabled", "max_inactive_seeding_time_enabled")
            .all { prefs.opt(it) == false }
    }

    private suspend fun recoveryRegistration(
        expected: QBittorrentReportedIdentity, report: PieceMapIdentity, complete: Boolean
    ): Boolean {
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info", reauthenticate = false))
        if (rows.length() > 50_000 || QBittorrentReportedIdentity.roster(rows)[expected.locator] != expected) return false
        val row = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.opt("hash") == expected.locator }
        val bytes = report.files.sumOf { it.sizeBytes }
        return row.opt("state") == report.state && metadataPending(row) == false && row.opt("auto_tmm") == false &&
            row.opt("force_start") == false && row.opt("download_path") == "" && row.opt("content_path") == report.contentPath &&
            row.exactFileInteger("total_size") == report.size && row.exactFileInteger("size") == bytes &&
            row.exactFileInteger("completed") == (if (complete) bytes else 0L) &&
            row.exactFileInteger("amount_left") == (if (complete) 0L else bytes) &&
            row.exactFileInteger("downloaded") == 0L &&
            listOf("max_ratio", "max_seeding_time", "max_inactive_seeding_time").all { row.exactFileInteger(it) == -1L } &&
            listOf("ratio_limit", "seeding_time_limit", "inactive_seeding_time_limit").all {
                row.exactFileInteger(it) in setOf(-1L, -2L)
            }
    }

    private suspend fun checkRecoveryFiles(
        expected: QBittorrentReportedIdentity, report: PieceMapIdentity, complete: Boolean
    ): Boolean {
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/files?hash=${expected.locator}",
            maxResponseBytes = 256 * 1024, reauthenticate = false))
        val fraction = if (complete) 1.0 else 0.0
        return matchesReportedFiles(rows, report.files) && report.nativePriorities.indices.all { i ->
                val row = rows.getJSONObject(i)
                row.exactFileInteger("index") == i.toLong() && row.exactFileInteger("priority") == report.nativePriorities[i] &&
                    exactProgressFraction(row.opt("progress")) == fraction
            }
    }

    private suspend fun checkRecoveryPieces(
        expected: QBittorrentReportedIdentity, report: PieceMapIdentity, complete: Boolean
    ): Boolean {
        val pieces = ExactRpcJson.arrayBody(request("GET", "torrents/pieceStates?hash=${expected.locator}",
            maxResponseBytes = MAX_PIECE_RESPONSE, reauthenticate = false))
        val code = if (complete) 2L else 0L
        return pieces.length() == report.pieces && (0 until report.pieces).all { exactWireInteger(pieces.opt(it)) == code }
    }

    /** A lookup has no exportable definition. Require the full roster and explicit zero-payload facts. */
    private suspend fun metadataRunState(expected: QBittorrentReportedIdentity): ClientRunState {
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info", reauthenticate = false))
        if (rows.length() > 50_000 || QBittorrentReportedIdentity.roster(rows)[expected.locator] != expected)
            throw IOException(tr("rpc.q_bittorrent_client.check_the_magnet_registration", "Check the magnet registration"))
        val row = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.opt("hash") == expected.locator }
        if (row.opt("has_metadata") != false || exactWireInteger(row.opt("total_size")) != -1L ||
            listOf("size", "completed", "downloaded").any { exactWireInteger(row.opt(it)) != 0L })
            throw IOException(tr("rpc.q_bittorrent_client.check_metadata_availability", "Check metadata availability"))
        return when (row.opt("state")) {
            "metaDL" -> ClientRunState.METADATA
            "stoppedDL" -> ClientRunState.STOPPED
            else -> throw IOException(tr("rpc.q_bittorrent_client.check_the_metadata_state", "Check the metadata state"))
        }
    }

    /** A started magnet by its v2 topic, because the metadata can add the v1 half of a hybrid at any moment. */
    private suspend fun startedMagnet(expected: QBittorrentReportedIdentity, generation: Any): ClientRunState {
        val row = info(null).singleOrNull { it.hash == expected.locator && it.reportedBep52?.identity?.v2 == expected.identity.v2 }
        if (row == null || generation !== loginGeneration) throw IOException(tr("rpc.q_bittorrent_client.registration_changed",
            "Registration changed"))
        return row.runState
    }

    /** Offline identity and layout evidence only. The original, its trackers and its URI stay on the device. */
    class RunDocument private constructor(val registration: QBittorrentReportedIdentity, val definition: TorrentV2Definition) {
        companion object {
            fun check(registration: QBittorrentReportedIdentity, bytes: ByteArray): RunDocument {
                val verified = TorrentMetainfoReader.checkedRemoteV2Document(bytes, registration.identity)
                return RunDocument(registration, TorrentMetainfoReader.inspectV2(verified))
            }
        }
    }

    /**
     * Only the full registration selected in Details can address this single request. With [metadataOnly], Start is for a
     * stopped magnet without metadata: qBittorrent fetches it and then downloads every file.
     */
    suspend fun setReportedStarted(expected: QBittorrentReportedIdentity, start: Boolean, metadataOnly: Boolean = false,
        document: RunDocument? = null): ClientOperationOutcome =
        setReviewedStarted(expected, start, metadataOnly, document, null, null)

    private suspend fun sameFileChoices(job: QBittorrentReportedIdentity, reviewed: PieceMapIdentity, running: Boolean = false): Boolean {
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/files?hash=${job.locator}",
            maxResponseBytes = 256 * 1024, reauthenticate = false))
        return matchesReportedFiles(rows, reviewed.files) && reviewed.nativePriorities.indices.all { i ->
            rows.getJSONObject(i).exactFileInteger("index") == i.toLong() &&
                rows.getJSONObject(i).exactFileInteger("priority") == reviewed.nativePriorities[i] &&
                (running && reviewed.files[i].priority != ClientFilePriority.SKIP ||
                    exactProgressFraction(rows.getJSONObject(i).opt("progress")) == (reviewed.selectionProgress?.progress?.get(i) ?: 0.0))
        }
    }

    private suspend fun selectionMatches(
        job: QBittorrentReportedIdentity, reviewed: PieceMapIdentity, generation: Any
    ): Boolean {
        // Progress can advance after Start. Recheck the exact selection, not its old fractions.
        val complete = reviewed.state == "stoppedUP"
        if (!sameFileChoices(job, reviewed, running = !complete)) return false
        val state = info(null).singleOrNull { it.reportedBep52 == job }?.runState
        return generation === loginGeneration && (state == ClientRunState.SEEDING ||
            !complete && state == ClientRunState.DOWNLOADING)
    }

    /** Every path, range and priority, read twice against the independent definition, inside the registered folder. */
    private suspend fun runnableReport(expected: QBittorrentReportedIdentity, version: String, generation: Any,
        document: RunDocument?, start: Boolean, selection: PieceMapIdentity?): PieceMapIdentity? =
        stableFileReport(expected, version, pinnedGeneration = generation, document = document,
            allowActiveDocument = true, allowSkipped = !start || selection != null)?.takeIf { report ->
            (selection == null || report == selection) &&
                (if (start) report.state in setOf("stoppedDL", "stoppedUP")
                    else stateOf(report.state) in setOf(ClientRunState.DOWNLOADING, ClientRunState.SEEDING)) &&
                report.contentPath?.startsWith(expected.place.trimEnd('/') + "/") == true &&
                expected.place.split('/').none { it == "." || it == ".." }
        }

    /** What a plain Start checks, for a Start that goes through a review of a full queue. */
    suspend fun readyToStart(expected: QBittorrentReportedIdentity, document: RunDocument? = null): Boolean = optionalRead {
        val version = request("GET", "app/version", maxResponseBytes = 64).trim()
        val generation = loginGeneration
        if (version !in fullIdentityVersions || document != null && document.registration != expected) null
        else runnableReport(expected, version, generation, document, start = true, selection = null)
    } != null

    /** Whether starting this stopped job could make it wait or take another job's place. Throws when unsure. */
    private suspend fun queuePressure(locator: String): Boolean {
        val limits = nativeQueue() ?: throw IOException(tr("rpc.q_bittorrent_client.queue_limits_unavailable", "Queue limits unavailable"))
        if (limits.queueing == false) return false
        return QBittorrentQueueActivity.read(ExactRpcJson.arrayBody(request("GET",
            "torrents/info?limit=${ReviewedQueueRoster.MAX_ROWS + 1}", maxResponseBytes = QBittorrentReadOnlyRpc.MAX_BODY,
            reauthenticate = false))).pressure(locator, limits)
    }

    private suspend fun setReviewedStarted(
        expected: QBittorrentReportedIdentity, start: Boolean, metadataOnly: Boolean,
        document: RunDocument?, selection: PieceMapIdentity?, reviewedGeneration: Any?, completeOnly: Boolean = false
    ): ClientOperationOutcome {
        val context = kotlinx.coroutines.currentCoroutineContext()
        val boundary = context[ClientOperationWriteBoundary]
        val key = expected.receiptHash
        fun refused() = ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.check_the_registration_and_queue_on_qbittorrent",
            "Check the registration and queue on qBittorrent {fullIDENTITYVERSIONSTEXT}",
            FULL_IDENTITY_VERSIONS_TEXT))
        if (document != null && (metadataOnly || document.registration != expected)) return refused()
        if (boundary == null || context[RemoteWriteOwnerFence] == null) return refused()
        var dispatched = false
        return try {
            val version = request("GET", "app/version", maxResponseBytes = 64).trim()
            if (version !in fullIdentityVersions) return refused()
            val generation = loginGeneration
            if (selection != null && reviewedGeneration !== generation) return refused()
            suspend fun currentRow(): ClientTorrent {
                val row = info(null).singleOrNull { it.reportedBep52 == expected }
                if (row == null || generation !== loginGeneration) throw IOException(tr("rpc.q_bittorrent_client.registration_changed",
                    "Registration changed"))
                return row
            }
            suspend fun current(): ClientRunState {
                if (metadataOnly) {
                    val state = metadataRunState(expected)
                    if (generation !== loginGeneration) throw IOException(tr("common.session_changed", "Session changed"))
                    return state
                }
                return currentRow().runState
            }
            val running = setOf(ClientRunState.DOWNLOADING, ClientRunState.SEEDING)
            suspend fun eligible() = when {
                metadataOnly -> current() == if (start) ClientRunState.STOPPED else ClientRunState.METADATA
                start -> current() == ClientRunState.STOPPED
                else -> current().let { it in running || it == ClientRunState.QUEUED && document == null }
            }
            // A plain Start never takes another job's place: with the queue on, it needs a free one.
            var full = false
            suspend fun placeFree(): Boolean = (!start || !queuePressure(expected.locator).also { full = it })
            fun noPlace() = if (full) ClientOperationOutcome.Refused(key, QUEUE_FULL) else refused()
            if (!eligible()) return refused()
            if (!placeFree()) return noPlace()
            RemoteWriteOwnerFence.check()
            if (start && !metadataOnly || document != null) {
                val report = runnableReport(expected, version, generation, document, start, selection) ?: return refused()
                if (completeOnly && report.state != "stoppedUP") return refused()
            } else if (!metadataOnly) {
                val bytes = exportDefinition(expected.locator, generation) ?: return refused()
                val identity = withContext(Dispatchers.Default) { TorrentMetainfoReader.inspectV2(bytes).identity }
                if (identity != expected.identity) return refused()
            }
            if (!eligible()) return refused()
            if (!placeFree()) return noPlace()
            if (metadataOnly && !eligible()) return refused()
            if (selection != null && !selectionReady(expected, generation, selection)) return refused()
            val method = if (start) "torrents/start" else "torrents/stop"
            form(method, "hashes" to expected.locator, reauthenticate = false) {
                if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                boundary.beforeWrite()
                dispatched = true
            }
            // The WebUI publishes cached state asynchronously. Poll only the observation.
            var waiting = false
            repeat(8) {
                val row = if (metadataOnly) null else currentRow()
                val observed = row?.runState ?: if (start) startedMagnet(expected, generation) else current()
                waiting = start && observed == ClientRunState.QUEUED
                if (if (start) observed in running || metadataOnly && observed == ClientRunState.METADATA else observed == ClientRunState.STOPPED &&
                    (!metadataOnly || current() == ClientRunState.STOPPED))
                    return if (selection == null || selectionMatches(expected, selection, generation))
                        ClientOperationOutcome.Verified(key, row.takeIf { completeOnly })
                    else ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.check_the_running_file_selection_in_qbittorrent",
                        "Check the running file selection in qBittorrent"))
                if (it < 7) kotlinx.coroutines.delay(500)
            }
            ClientOperationOutcome.Pending(key, null, if (waiting) tr("common.waiting_in_the_clients_queue",
                "Waiting in the client's queue") else tr("rpc.q_bittorrent_client.requested_state_unconfirmed",
                "Requested state unconfirmed"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched) ClientOperationOutcome.Uncertain(key, tr("rpc.q_bittorrent_client.check_the_transfer_without_retrying",
                "Check the transfer without retrying")) else refused()
        }
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        val modern = (webApi ?: session().let { webApi!! }).let { compare(it, listOf(2, 11)) >= 0 }
        val method = when {
            modern && started -> "torrents/start"
            modern -> "torrents/stop"
            started -> "torrents/resume"
            else -> "torrents/pause"
        }
        form(method, "hashes" to ClientHashes.requireHash(hash))
    }

    override suspend fun remove(hash: String, deleteData: Boolean) = removeChecked(hash, deleteData, beforeWrite = {})

    override suspend fun removeJob(hash: String, beforeWrite: () -> Unit) =
        removeChecked(hash, deleteData = false, beforeWrite = beforeWrite)

    private suspend fun removeChecked(hash: String, deleteData: Boolean, beforeWrite: () -> Unit,
        reauthenticate: Boolean = true) {
        form("torrents/delete", "hashes" to ClientHashes.requireHash(hash), "deleteFiles" to deleteData.toString(),
            reauthenticate = reauthenticate, beforeWrite = beforeWrite)
    }

    // A previously managed hash can return as a pending magnet between policy and dispatch.
    private data class SequenceState(val on: Boolean, val edges: Boolean, val left: Long, val down: Long, val up: Long)

    private class V1WriteOwner(val generation: Any, val added: Long, val place: String, val size: Long,
        val sequence: SequenceState?) {
        override fun toString() = "qBittorrent registration (redacted)"
    }

    private suspend fun requireV1Owner(hash: String, prior: V1WriteOwner? = null,
        fullRosterVersion: String? = null, registration: QBittorrentReportedIdentity? = null, anyState: Boolean = false): V1WriteOwner {
        val fullRoster = fullRosterVersion != null
        val legacy = fullRosterVersion == LEGACY_TRANSFER_VERSION
        val owner = optionalRead {
            lateinit var generation: Any
            val path = if (fullRoster) "torrents/info" else "torrents/info?hashes=$hash"
            val response = ExactRpcJson.arrayBody(request("GET", path, reauthenticate = false) {
                generation = loginGeneration
            })
            val rows = if (fullRoster) {
                val full = QBittorrentReportedIdentity.roster(response)
                val match = (0 until response.length()).map { response.getJSONObject(it) }
                    .singleOrNull { it.opt("hash") == hash && if (registration != null) full[hash] == registration
                        else it.opt("infohash_v1") == hash && it.opt("infohash_v2") == "" } ?: return@optionalRead null
                JSONArray().put(match)
            } else response
            if (rows.length() != 1 || generation !== loginGeneration) return@optionalRead null
            val row = (if (registration != null) rows.getJSONObject(0) else v1PolicyRow(rows, hash)) ?: return@optionalRead null
            if (row.opt("hash") != hash || metadataPending(row) != false) return@optionalRead null
            val size = row.exactFileInteger("total_size")?.takeIf { it > 0 } ?: return@optionalRead null
            val added = row.exactFileInteger("added_on")?.takeIf { it > 0 } ?: return@optionalRead null
            val place = (row.opt("save_path") as? String)?.takeIf { it.isNotBlank() } ?: return@optionalRead null
            // Restrict the older Web API to the verified unforced, paused download state. A speed limit does not depend on it.
            if (legacy && !anyState && (row.opt("state") != "pausedDL" || row.opt("force_start") != false))
                return@optionalRead null
            val stopped = if (legacy) "pausedDL" else "stoppedDL"
            val sequence = if (fullRoster && row.opt("state") == stopped &&
                row.opt("force_start") == false) {
                val edges = row.opt("f_l_piece_prio") as? Boolean
                val on = row.opt("seq_dl") as? Boolean
                val left = row.exactFileInteger("amount_left")
                val down = row.exactFileInteger("dl_limit")
                val up = row.exactFileInteger("up_limit")
                if (on != null && edges != null && left != null && left in 1..size && down != null && up != null)
                    SequenceState(on, edges, left, down, up) else null
            } else null
            V1WriteOwner(generation, added, place, size, sequence)
        } ?: throw ClientRefusedException(tr("rpc.q_bittorrent_client.could_not_confirm_this_registration",
            "Could not confirm this registration"))
        if (prior != null && (prior.generation !== owner.generation || prior.added != owner.added ||
                prior.place != owner.place || prior.size != owner.size))
            throw ClientRefusedException(tr("common.the_qbittorrent_registration_changed", "The qBittorrent registration changed"))
        return owner
    }

    private fun V1WriteOwner.requireCurrent() {
        if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
    }

    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) {
        val exact = ClientHashes.requireHash(hash)
        val groups = priorities.entries.groupBy({ it.value }, { it.key })
        var sent = 0
        var registration: V1WriteOwner? = null
        for ((priority, indices) in groups) {
            val value = when (priority) {
                ClientFilePriority.SKIP -> 0
                ClientFilePriority.LOW, ClientFilePriority.NORMAL -> 1
                ClientFilePriority.HIGH -> 6
            }
            try {
                val owner = requireV1Owner(exact, registration)
                registration = owner
                form("torrents/filePrio", "hash" to exact,
                    "id" to indices.sorted().joinToString("|"), "priority" to value.toString(), reauthenticate = false) { owner.requireCurrent() }
            } catch (e: ClientRefusedException) {
                // A later group's refusal after an applied group is partial.
                if (sent > 0) throw ClientWriteUncertainException(tr("common.some_file_priorities_may_have_changed",
                    "Some file priorities may have changed"))
                throw e
            }
            sent++
        }
    }

    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) {
        // qBittorrent's setLocation always relocates payload files.
        if (!moveData) throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_can_only_change_location_by_moving",
            "qBittorrent can only change location by moving files"))
        form("torrents/setLocation", "hashes" to ClientHashes.requireHash(hash),
            "location" to ClientHashes.requireDirectory(directory))
    }

    override suspend fun reannounce(hash: String) {
        form("torrents/reannounce", "hashes" to ClientHashes.requireHash(hash))
    }

    override suspend fun recheck(hash: String) {
        form("torrents/recheck", "hashes" to ClientHashes.requireHash(hash))
    }

    override suspend fun seedingFacts(hash: String): ClientSeedingFacts? {
        val exact = ClientHashes.requireHash(hash)
        return seedingFacts(exact, exact) { v1PolicyRow(it, exact) }
    }

    /** The same facts for one v2 or hybrid registration; [ClientSeedingFacts.hash] is its complete identity. */
    suspend fun reportedSeedingFacts(expected: QBittorrentReportedIdentity): ClientSeedingFacts? {
        if (request("GET", "app/version", maxResponseBytes = 64).trim() !in fullIdentityVersions) return null
        return seedingFacts(expected.locator, expected.receiptHash) { rows ->
            exactProtocolRow((0 until rows.length()).map { rows.getJSONObject(it) }, expected.locator) { it.optString("hash") }
                ?.takeIf { QBittorrentReportedIdentity.read(it, expected.locator) == expected }
        }
    }

    /** Whether this exact registration is private; null when unreported, still without metadata, or no longer the same job. */
    suspend fun reportedPrivacy(expected: QBittorrentReportedIdentity): Boolean? {
        val before = reportedRow(expected) ?: return null
        val generation = loginGeneration
        return reportedPrivate(expected.locator, before)?.takeIf { reportedRow(expected) != null && generation === loginGeneration }
    }

    /** The one row still registered as [expected], and past its metadata unless [pending] may be one that waits for it. */
    private suspend fun reportedRow(expected: QBittorrentReportedIdentity, pending: Boolean = false): JSONObject? {
        val rows = ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=${expected.locator}"))
        return exactProtocolRow((0 until rows.length()).map { rows.getJSONObject(it) }, expected.locator) { it.optString("hash") }
            ?.takeIf { QBittorrentReportedIdentity.read(it, expected.locator) == expected && (pending || metadataPending(it) != true) }
    }

    suspend fun registered(expected: QBittorrentReportedIdentity): Boolean = reportedRow(expected, pending = true) != null

    /** This registration's own upload limit; null when it is no longer the same job. */
    suspend fun reportedUploadCap(expected: QBittorrentReportedIdentity): Long? {
        val generation = loginGeneration
        suspend fun registered() = info(null).singleOrNull { it.reportedBep52 == expected } != null
        if (!registered()) return null
        val value = readTransferCap(expected.locator, CapDirection.UPLOAD)
        return value.takeIf { registered() && generation === loginGeneration }
    }

    /** This registration's files, also while it runs, between two registration reads. Null when unsure. */
    suspend fun reportedOrderFiles(expected: QBittorrentReportedIdentity): List<ClientFile>? {
        if (request("GET", "app/version", maxResponseBytes = 64).trim() !in fullIdentityVersions) return null
        val generation = loginGeneration
        suspend fun registered() = info(null).singleOrNull { it.reportedBep52 == expected } != null &&
            generation === loginGeneration
        if (!registered()) return null
        val files = decodeFiles(fileRows(expected.locator, null))
        return files.takeIf { registered() }
    }

    /**
     * Moves wanted files between Normal and High only, so the selection and the job's size never
     * change. One write per level on the reviewed registration, then a fresh read of every file.
     */
    suspend fun setReportedFileLevels(
        expected: QBittorrentReportedIdentity, changes: Map<Int, ClientFilePriority>,
        precondition: (List<ClientFile>) -> Boolean
    ): ClientOperationOutcome {
        val key = expected.receiptHash
        fun refused() = ClientOperationOutcome.Refused(key, tr("rpc.q_bittorrent_client.refresh_the_transfer_and_its_files",
            "Refresh the transfer and its files"))
        val context = kotlinx.coroutines.currentCoroutineContext()
        val boundary = context[ClientOperationWriteBoundary]
        val levels = setOf(ClientFilePriority.NORMAL, ClientFilePriority.HIGH)
        if (boundary == null || context[RemoteWriteOwnerFence] == null || changes.isEmpty() ||
            !levels.containsAll(changes.values)) return refused()
        var dispatched = false
        return try {
            val before = reportedOrderFiles(expected) ?: return refused()
            val byIndex = before.associateBy { it.index }
            if (!precondition(before) || changes.keys.any { byIndex[it]?.priority !in levels }) return refused()
            val generation = loginGeneration
            for ((level, group) in changes.entries.groupBy({ it.value }, { it.key })) {
                form("torrents/filePrio", "hash" to expected.locator, "id" to group.sorted().joinToString("|"),
                    "priority" to if (level == ClientFilePriority.HIGH) "6" else "1", reauthenticate = false) {
                    if (generation !== loginGeneration) throw ClientRefusedException(tr("common.session_changed", "Session changed"))
                    boundary.beforeWrite()
                    dispatched = true
                }
            }
            val wanted = before.associate { it.index to (changes[it.index] ?: it.priority) }
            repeat(4) { attempt ->
                if (attempt > 0) kotlinx.coroutines.delay(400)
                if (reportedOrderFiles(expected)?.associate { it.index to it.priority } == wanted)
                    return ClientOperationOutcome.Verified(key, null)
            }
            ClientOperationOutcome.Pending(key, null, tr("rpc.q_bittorrent_client.the_file_priorities_could_not_be_confirmed",
                "The file priorities could not be confirmed"))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (dispatched) ClientOperationOutcome.Uncertain(key, tr("rpc.q_bittorrent_client.check_priorities_without_retrying",
                "Check priorities without retrying")) else refused()
        }
    }

    private suspend fun seedingFacts(exact: String, owner: String, row: (JSONArray) -> JSONObject?): ClientSeedingFacts? {
        val rows = try { ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=$exact")) } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_seeding_facts", "Invalid qBittorrent seeding facts"))
        }
        val r = row(rows) ?: return null
        val generation = loginGeneration
        val pending = metadataPending(r)
        // Before metadata qBittorrent 4.x reports is_private false and the magnet's hint trackers.
        val private = if (pending == true) null else reportedPrivate(exact, r)
        // Tracker rows have no job identity or privacy flag. Recheck both before
        // releasing URLs or freezing policy from a different registration.
        val urls = if (private != null) optionalRead {
            val list = ExactRpcJson.arrayBody(request("GET", "torrents/trackers?hash=$exact"))
            (0 until list.length()).map { index ->
                val url = list.getJSONObject(index).opt("url") as? String
                requireNotNull(url?.takeIf { it.isNotBlank() })
            }
        } else null
        if (private != null) {
            // An unavailable reply must not freeze an empty tracker policy.
            if (urls == null) return null
            val fresh = optionalRead {
                row(ExactRpcJson.arrayBody(request("GET", "torrents/info?hashes=$exact")))
            } ?: return null
            if (metadataPending(fresh) != pending || fresh.has("infohash_v1") != r.has("infohash_v1") ||
                fresh.opt("added_on") != r.opt("added_on") ||
                fresh.opt("save_path") != r.opt("save_path") || reportedPrivate(exact, fresh) != private) return null
        }
        if (loginGeneration !== generation) return null
        val trackers = if (private == false) urls?.filter { it.contains("://") } else null
        val privateHosts = if (private == true) urls?.let(::trackerHostsOnly) else null
        fun count(key: String) = if (r.has(key)) r.optLong(key, -1).takeIf { it >= 0 } else null
        val state = r.optString("state")
        return ClientSeedingFacts(owner, count("uploaded"), count("downloaded"), count("seeding_time"),
            seeding = if (state.isBlank()) null else state in setOf("uploading", "stalledUP", "forcedUP"),
            isPrivate = private, publicTrackerUrls = trackers, metadataPending = pending, privateTrackerHosts = privateHosts)
    }

    // An explicit has_metadata where reported; otherwise metadata states or the -1 size qBittorrent
    // reports before metadata. Null: no signal at all.
    private fun metadataPending(row: JSONObject): Boolean? {
        if (row.optString("state") in setOf("metaDL", "forcedMetaDL")) return true
        val size = exactWireInteger(row.opt("total_size"))
        if (row.has("total_size") && (size == null || size < 0)) return true
        if (row.has("has_metadata")) return row.opt("has_metadata") != true
        return size?.let { it == 0L }
    }

    // A WebUI locator may be the prefix of a v2 digest. Neither an automated
    // v1 policy nor a hash-only magnet fallback can claim that registration.
    private fun v1PolicyRow(rows: JSONArray, exact: String): JSONObject? {
        val row = exactProtocolRow((0 until rows.length()).map { rows.getJSONObject(it) }, exact) { it.optString("hash") }
            ?: return null
        return row.takeIf { QBittorrentReportedIdentity.read(it, exact) == null }
    }

    // Newer versions include the flag in torrents/info. Only use the legacy
    // properties endpoint when the field is absent, so malformed evidence stays unknown.
    private suspend fun reportedPrivate(exact: String, row: JSONObject): Boolean? {
        if (row.has("private")) return row.opt("private") as? Boolean
        return optionalRead { ExactRpcJson.objectBody(request("GET", "torrents/properties?hash=$exact")) }
            ?.opt("is_private") as? Boolean
    }

    // Optional reads may be unavailable, but cancellation must remain cancellation.
    private suspend fun <T> optionalRead(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun info(hash: String?, requireMetadataFor: String? = null, onlyIfHybrid: Boolean = false,
                             relatedTopics: Set<String>? = null): List<ClientTorrent> {
        val body = request("GET", "torrents/info" + (hash?.let { "?hashes=$it" } ?: ""))
        val rows = ExactRpcJson.arrayBody(body)
        if (rows.length() > 50_000) throw IOException(tr("common.qbittorrent_inventory_exceeds_safety_limit",
            "qBittorrent inventory exceeds safety limit"))
        val reported = QBittorrentReportedIdentity.roster(rows)
        // This port serves legacy commands, policy and uncertain-write reconciliation.
        // An addressed BEP 52 row is neither the requested v1 owner nor proof of absence.
        if (hash != null && reported.isNotEmpty()) throw IOException(tr("rpc.q_bittorrent_client.full_identity_required_for_this_qbittorrent_job",
            "Full identity required for this qBittorrent job"))
        return buildList(if (relatedTopics == null) rows.length() else 1) {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val h = row.getString("hash").lowercase()
                if (h.length != 40 || !h.all { it in "0123456789abcdef" }) throw IOException(tr("rpc.q_bittorrent_client.ambiguous_qbittorrent_identity",
                    "Ambiguous qBittorrent identity"))
                val registration = reported[h]
                if (h == requireMetadataFor && (!onlyIfHybrid || registration?.identity?.v1 != null) &&
                    (metadataPending(row) != false || row.opt("state") != "stoppedDL" ||
                        (exactWireInteger(row.opt("size")) ?: 0L) <= 0L || exactWireInteger(row.opt("completed")) != 0L))
                    throw IOException(tr("rpc.q_bittorrent_client.stopped_metadata_registration_not_confirmed",
                        "Stopped metadata registration not confirmed"))
                // All locators and overlapping topics are checked above. Only related rows need transfer details.
                if (relatedTopics != null && h !in relatedTopics && registration?.identity?.v1 !in relatedTopics) continue
                val size = row.optLong("size", -1).takeIf { it >= 0 }
                val done = row.optLong("completed", -1).takeIf { it >= 0 }
                add(ClientTorrent(
                    hash = h,
                    reportedBep52 = registration,
                    name = row.optString("name").ifBlank { h },
                    runState = stateOf(row.optString("state")),
                    stoppedByError = row.optString("state") == "error",
                    totalBytes = size?.takeIf { it > 0 },
                    completedBytes = done?.takeIf { size != null && it <= size },
                    downloadBytesPerSecond = row.optLong("dlspeed", -1).takeIf { it >= 0 },
                    uploadBytesPerSecond = row.optLong("upspeed", -1).takeIf { it >= 0 },
                    downloadDirectory = row.optString("save_path").takeIf { it.startsWith("/") }
                ))
            }
        }
    }

    // qBittorrent stores a per-torrent upload limit in exact bytes/s (torrents/uploadLimit).
    override suspend fun uploadCapStepBytes(): Long = 1L

    override suspend fun uploadCapBytesPerSecond(hash: String): Long? {
        val exact = ClientHashes.requireHash(hash)
        // The scalar response is keyed only by a locator. Bind it to a stable v1 registration.
        suspend fun owner() = v1PolicyRow(ExactRpcJson.arrayBody(
            request("GET", "torrents/info?hashes=$exact")), exact)
        val before = owner() ?: return null
        val generation = loginGeneration
        val observed = readTransferCap(exact, CapDirection.UPLOAD)
        val after = owner() ?: return null
        if (generation != loginGeneration || before.has("infohash_v1") != after.has("infohash_v1") ||
            before.opt("added_on") != after.opt("added_on") || before.opt("save_path") != after.opt("save_path"))
            return null
        return observed
    }

    private suspend fun readTransferCap(exact: String, direction: CapDirection): Long? {
        val body = request("POST", direction.readPath, "hashes=$exact".toByteArray(Charsets.UTF_8),
            reauthenticate = false)
        val limits = ExactRpcJson.objectBody(body)
        if (limits.length() != 1) return null
        val key = limits.keys().asSequence().singleOrNull { it.equals(exact, ignoreCase = true) } ?: return null
        val value = exactWireInteger(limits.opt(key)) ?: return null
        return when {
            value == -1L || value == 0L -> 0L
            value > 0L -> value
            else -> null
        }
    }

    override suspend fun setUploadCapBytesPerSecond(hash: String, bytesPerSecond: Long) {
        require(bytesPerSecond > 0)
        val exact = ClientHashes.requireHash(hash)
        val owner = requireV1Owner(exact)
        form("torrents/setUploadLimit", "hashes" to exact, "limit" to bytesPerSecond.toString(), reauthenticate = false) { owner.requireCurrent() }
    }

    /** Inspect the settings the user's qBittorrent already owns. None of these endpoints starts a search or edits a rule. */
    suspend fun nativeDiscovery(includeFeedItems: Boolean = false, current: () -> Boolean): QBittorrentNativeDiscovery =
        withContext(RemoteWriteOwnerFence(current)) {
            RemoteWriteOwnerFence.check()
            cookie = cookie ?: login()
            suspend fun <T> read(path: String, parse: (String) -> T): T? = try {
                RemoteWriteOwnerFence.check()
                if (cookie == null) null
                else parse(request("GET", path, maxResponseBytes = 512 * 1024, reauthenticate = false))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            QBittorrentNativeDiscovery(
                read("search/plugins") { QBittorrentNativeDiscovery.parsePlugins(it) },
                read("rss/items?withData=$includeFeedItems") { QBittorrentNativeDiscovery.parseFeeds(it, includeFeedItems) },
                read("rss/rules") { QBittorrentNativeDiscovery.parseRules(it) }
            )
        }

    private suspend fun form(
        method: String, vararg fields: Pair<String, String>, reauthenticate: Boolean = true, beforeWrite: () -> Unit = {}
    ) {
        val body = fields.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
        request("POST", method, body.toByteArray(Charsets.UTF_8),
            "application/x-www-form-urlencoded", mutating = true, beforeWrite = beforeWrite, reauthenticate = reauthenticate)
    }

    private class FileIndexOutsideRoster : IOException()

    private suspend fun request(
        method: String, path: String, body: ByteArray? = null,
        contentType: String = "application/x-www-form-urlencoded", mutating: Boolean = false,
        searchBounded: Boolean = false, classifyFileIndexEnd: Boolean = false,
        maxResponseBytes: Int? = null, reauthenticate: Boolean = true, beforeWrite: () -> Unit = {}
    ): String = withContext(Dispatchers.IO) {
        var relogged = false
        while (true) {
            val session = cookie ?: login().also { cookie = it }
            if (mutating) RemoteWriteOwnerFence.check()
            beforeWrite()
            val response = try {
                wire.exchange(QBittorrentReadOnlyRpc.Request(
                    URI(webRoot.toString() + "api/v2/" + path), method, body, origin, session, contentType,
                    searchBounded, maxResponseBytes))
            } catch (e: CancellationException) {
                throw e
            } catch (limit: FileSearchLimitReached) {
                if (searchBounded && !mutating) throw limit
                if (mutating) throw ClientWriteUncertainException(tr("rpc.q_bittorrent_client.qbittorrent_reply_lost",
                    "qBittorrent reply lost"))
                throw IOException(tr("common.qbittorrent_connection_or_response_failed", "qBittorrent connection or response failed"))
            } catch (failure: Exception) {
                if (mutating) throw ClientWriteUncertainException(tr("rpc.q_bittorrent_client.qbittorrent_reply_lost",
                    "qBittorrent reply lost"))
                throw TransportFailure.wrap(tr("common.qbittorrent_connection_or_response_failed",
                    "qBittorrent connection or response failed"), failure)
            }
            when (response.status) {
                200, 204 -> {
                    if (maxResponseBytes != null &&
                        (response.raw?.size ?: response.body.toByteArray(Charsets.UTF_8).size) > maxResponseBytes)
                        throw IOException(tr("common.qbittorrent_response_exceeded_its_expected_size",
                            "qBittorrent response exceeded its expected size"))
                    if (searchBounded && (response.raw?.size ?: response.body.toByteArray(Charsets.UTF_8).size) > QBittorrentReadOnlyRpc.MAX_BODY)
                        throw FileSearchLimitReached()
                    return@withContext response.body
                }
                403 -> {
                    // Unauthenticated: rejected before the handler ran.
                    cookie = null
                    if (!reauthenticate || relogged) throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_session_was_refused",
                        "qBittorrent session was refused"))
                    relogged = true
                }
                404 -> throw ClientNotFoundException(tr("rpc.q_bittorrent_client.qbittorrent_does_not_know_this_transfer_or",
                    "qBittorrent does not know this transfer or method"))
                409 -> {
                    if (classifyFileIndexEnd) throw FileIndexOutsideRoster()
                    throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_rejected_the_request_http_409",
                        "qBittorrent rejected the request (HTTP 409)"))
                }
                400, 415 -> throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_rejected_the_request_http",
                    "qBittorrent rejected the request (HTTP {status})",
                    response.status))
                else -> {
                    // A proxy can answer with a redirect, another success or a timeout after passing the write on.
                    if (mutating && (response.status >= 500 || response.status < 400 || response.status == 408))
                        throw ClientWriteUncertainException(tr("rpc.q_bittorrent_client.qbittorrent_gave_no_clear_answer_http",
                            "qBittorrent gave no clear answer (HTTP {status})",
                            response.status))
                    throw ClientRefusedException(tr("rpc.q_bittorrent_client.qbittorrent_http",
                        "qBittorrent HTTP {status}",
                        response.status))
                }
            }
        }
        @Suppress("UNREACHABLE_CODE") ""
    }

    private suspend fun login(): String {
        if (auth.username.isBlank() || auth.password.isEmpty()) throw ClientRefusedException(tr("rpc.q_bittorrent_client.missing_qbittorrent_login",
            "Missing qBittorrent login"))
        val form = "username=" + URLEncoder.encode(auth.username, "UTF-8") +
            "&password=" + URLEncoder.encode(auth.password, "UTF-8")
        val response = try {
            wire.exchange(QBittorrentReadOnlyRpc.Request(
                URI(webRoot.toString() + "api/v2/auth/login"), "POST",
                form.toByteArray(Charsets.UTF_8), origin, null))
        } catch (e: CancellationException) { throw e } catch (failure: Exception) {
            throw TransportFailure.wrap(tr("rpc.q_bittorrent_client.qbittorrent_connection_failed", "qBittorrent connection failed"), failure)
        }
        // qBittorrent <= 5.0 answers 200 "Ok."; newer releases answer 204 No
        // Content. Either still needs exactly one valid SID cookie below.
        val accepted = (response.status == 200 && response.body.trim() == "Ok.") ||
            (response.status == 204 && response.body.isBlank())
        if (!accepted) {
            throw ClientRefusedException(tr("common.qbittorrent_authentication_refused",
                "qBittorrent authentication refused ({detail})",
                when {
                response.status == 200 -> tr("common.credentials_rejected", "credentials rejected")
                response.status == 401 -> tr("common.401_unauthorized", "401 unauthorized")
                response.status == 403 -> tr("common.403_forbidden_possibly_too_many_failed_logins",
                    "403 forbidden, possibly too many failed logins")
                else -> tr("common.http", "HTTP {status}", response.status)
            }))
        }
        val cookies = response.header("Set-Cookie").mapNotNull { header ->
            val pair = header.substringBefore(';').trim()
            val name = pair.substringBefore('=', "")
            val value = pair.substringAfter('=', "")
            if (name == "SID" || Regex("QBT_SID_[1-9][0-9]{0,4}").matches(name)) name to value else null
        }
        if (cookies.size != 1 || !QBittorrentReadOnlyRpc.SID.matches(cookies.single().second)) {
            throw ClientRefusedException(tr("common.qbittorrent_session_cookie_missing_or_invalid",
                "qBittorrent session cookie missing or invalid"))
        }
        return cookies.single().let { it.first + "=" + it.second }
    }

    private fun text(body: String, max: Int): String = body.trim().takeIf {
        it.length in 1..max && it.none { c -> c.isISOControl() }
    } ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_version_text", "Invalid qBittorrent version text"))

    private fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = (a.getOrElse(i) { 0 }).compareTo(b.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    internal companion object {
        const val LEGACY_TRANSFER_VERSION = "v4.6.3"
        const val PIECE_MAP_VERSION = "v5.3.1"
        /**
         * Versions whose v2 and hybrid registrations were reviewed. From 5.1.0 to 5.1.4 the server's changes are bug
         * fixes outside these calls, by its own change list. 5.1.2 and 5.1.4 were compared in source, and 5.1.4 runs.
         */
        val fullIdentityVersions = setOf("v5.1.0", "v5.1.2", "v5.1.4", PIECE_MAP_VERSION)
        val QUEUE_FULL: String get() = tr("rpc.q_bittorrent_client.qbittorrents_queue_is_full_so_starting_this",
            "qBittorrent's queue is full, so starting this could stop or delay another transfer. Start it from its details to choose")
        val FULL_IDENTITY_VERSIONS_TEXT by localized { "5.1.0, 5.1.2, 5.1.4 or 5.3.1" }
        val v1TransferSettingsVersions = fullIdentityVersions + LEGACY_TRANSFER_VERSION
        val pieceMapVersions = fullIdentityVersions
        val reportVersions = pieceMapVersions + LEGACY_TRANSFER_VERSION
        /** One digit and one comma for each piece, with room for spacing. */
        const val MAX_PIECE_RESPONSE = 3 * ReportedPieceMap.MAX_PIECES
        const val REVIEWED_QUEUE_VERSION = "v5.3.1"
        /** Full-queue Start can stop jobs here to make room, but never remove one. */
        val stopOnlyAdmissionVersions = setOf("v5.1.0", "v5.1.2", "v5.1.4")
        val admissionVersions = stopOnlyAdmissionVersions + REVIEWED_QUEUE_VERSION + LEGACY_TRANSFER_VERSION
        val queueOrderVersions = setOf(REVIEWED_QUEUE_VERSION, "v5.1.4", "v5.1.0", LEGACY_TRANSFER_VERSION)
        // The 5.3.1 daemon publishes the libtorrent queue through its 1500 ms default
        // refresh. Observe through that window after one ACK, without sending a second write.
        private val QUEUE_READBACK_DELAYS_MS = listOf(0L, 250L, 500L, 1000L, 1000L)

        /** 4.6.3 returned 202 preferences in a few KiB; anything far larger is not a preferences reply. */
        const val PREFERENCES_MAX_BYTES = 262_144
        val diskSettingNames = linkedMapOf(
            DiskCacheField.CACHE_SIZE to "disk_cache", DiskCacheField.CACHE_EXPIRY to "disk_cache_ttl",
            DiskCacheField.MEMORY_LIMIT to "memory_working_set_limit", DiskCacheField.ASYNC_IO_THREADS to "async_io_threads",
            DiskCacheField.HASHING_THREADS to "hashing_threads", DiskCacheField.FILE_POOL to "file_pool_size",
            DiskCacheField.CHECKING_MEMORY to "checking_memory_use", DiskCacheField.DISK_QUEUE to "disk_queue_size")

        fun stateOf(state: String): ClientRunState = when (state) {
            "pausedDL", "pausedUP", "stoppedDL", "stoppedUP" -> ClientRunState.STOPPED
            "downloading", "stalledDL", "forcedDL", "allocating" -> ClientRunState.DOWNLOADING
            "uploading", "stalledUP", "forcedUP" -> ClientRunState.SEEDING
            "checkingDL", "checkingUP", "checkingResumeData" -> ClientRunState.CHECKING
            "queuedDL", "queuedUP" -> ClientRunState.QUEUED
            "metaDL", "forcedMetaDL" -> ClientRunState.METADATA
            "moving" -> ClientRunState.MOVING
            "error", "missingFiles" -> ClientRunState.ERROR
            else -> ClientRunState.UNKNOWN
        }
    }
}

/** Parses a full `sync/torrentPeers` reply. A malformed reply is an error, never zero peers. */
internal fun qBittorrentPeerDirections(body: String): io.github.gamesbyian.chunks.model.RemotePeerDirections {
    val root = try { ExactRpcJson.objectBody(body) } catch (_: Exception) { throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_peer_list",
        "Invalid qBittorrent peer list")) }
    val peers = root.opt("peers") as? JSONObject ?: throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_did_not_report_a_peer_list",
        "qBittorrent did not report a peer list"))
    val builder = io.github.gamesbyian.chunks.model.RemotePeerDirections.Builder()
    if (peers.length() > io.github.gamesbyian.chunks.model.RemotePeerDirections.MAX_PEERS)
        throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_reported_too_many_peers", "qBittorrent reported too many peers"))
    for (key in peers.keys()) {
        val peer = peers.opt(key) as? JSONObject ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_peer_entry",
            "Invalid qBittorrent peer entry"))
        val flags = peer.opt("flags") as? String
        builder.peer(incoming = flags?.split(' ')?.let { "I" in it }, address = peer.opt("ip") as? String)
    }
    return builder.build()
}

/**
 * A full `sync/torrentPeers` reply as connected peers. A malformed reply is an error, never zero peers. qBittorrent
 * also lists addresses it is still dialling; those have no client name until the peer has answered, and are left out.
 */
internal fun qBittorrentConnectedPeers(body: String): List<io.github.gamesbyian.chunks.model.RemoteConnectedPeer> {
    val root = try { ExactRpcJson.objectBody(body) } catch (_: Exception) { throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_peer_list",
        "Invalid qBittorrent peer list")) }
    val peers = root.opt("peers") as? JSONObject ?: throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_did_not_report_a_peer_list",
        "qBittorrent did not report a peer list"))
    if (peers.length() > io.github.gamesbyian.chunks.model.RemoteConnectedPeer.MAX_PEERS)
        throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_reported_too_many_peers", "qBittorrent reported too many peers"))
    return peers.keys().asSequence().mapNotNull { key ->
        val peer = peers.opt(key) as? JSONObject ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_peer_entry",
            "Invalid qBittorrent peer entry"))
        if (peer.opt("client") == "") return@mapNotNull null
        fun rate(name: String) = (peer.opt(name) as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        io.github.gamesbyian.chunks.model.RemoteConnectedPeer(
            address = (peer.opt("ip") as? String)?.let(io.github.gamesbyian.chunks.engine.LocalPeerAddress::canonical),
            port = (peer.opt("port") as? Number)?.toInt()?.takeIf { it in 1..65535 },
            client = (peer.opt("client") as? String).orEmpty().take(64),
            downBytesPerSecond = rate("dl_speed"), upBytesPerSecond = rate("up_speed"),
            incoming = (peer.opt("flags") as? String)?.split(' ')?.let { "I" in it })
    }.toList()
}

/** One canonical address and port as every client here writes it. */
internal fun exactPeerEndpoint(address: String, port: Int): String {
    require(port in 1..65535 && io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical(address) == address) { tr("rpc.q_bittorrent_client.not_one_exact_peer",
        "Not one exact peer") }
    return if (':' in address) "[$address]:$port" else "$address:$port"
}

/** `banned_IPs` text to canonical exact addresses; anything else on a line (a range, a name) is not one address. */
internal fun qBittorrentBannedAddresses(text: String): Set<String> =
    text.split('\n').mapNotNull(io.github.gamesbyian.chunks.engine.LocalPeerAddress::canonical).toSet()

/**
 * One exact `torrents/trackers` reply. The DHT, PeX and LSD pseudo rows (`** [DHT] **` and so on) are not trackers
 * and are skipped; the address is read only to recognise them and is never kept. Status: 0 disabled and 1 not
 * contacted yet, 2 working, 3 updating, 4 not working. Any other or missing status is an error, never zero.
 */
internal fun qBittorrentTrackerStatus(body: String): io.github.gamesbyian.chunks.model.TrackerFacts {
    val rows = try { ExactRpcJson.arrayBody(body) } catch (_: Exception) { throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_tracker_list",
        "Invalid qBittorrent tracker list")) }
    if (rows.length() > io.github.gamesbyian.chunks.model.RemoteTrackerStatus.MAX_TRACKERS + 3)
        throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_reported_too_many_trackers", "qBittorrent reported too many trackers"))
    val builder = io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Builder()
    var real = 0
    for (i in 0 until rows.length()) {
        val row = rows.opt(i) as? JSONObject ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_tracker_entry",
            "Invalid qBittorrent tracker entry"))
        val url = row.opt("url") as? String ?: throw IOException(tr("rpc.q_bittorrent_client.invalid_qbittorrent_tracker_entry",
            "Invalid qBittorrent tracker entry"))
        if (url.startsWith("** [") && url.endsWith("] **")) continue
        if (++real > io.github.gamesbyian.chunks.model.RemoteTrackerStatus.MAX_TRACKERS)
            throw IOException(tr("rpc.q_bittorrent_client.qbittorrent_reported_too_many_trackers", "qBittorrent reported too many trackers"))
        val status = (row.opt("status") as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt()
        builder.tracker(when (status) {
            0, 1 -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.NOT_CONTACTED
            2 -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.WORKING
            3 -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.UPDATING
            4 -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.FAILING
            else -> throw IOException(tr("rpc.q_bittorrent_client.unrecognized_qbittorrent_tracker_status",
                "Unrecognized qBittorrent tracker status"))
        })
    }
    return builder.build()
}

internal fun qBittorrentPeerOrigins(rows: JSONArray): Map<io.github.gamesbyian.chunks.model.PeerOrigins.Origin, Int> {
    val names = io.github.gamesbyian.chunks.model.PeerOrigins.qBittorrentRows
    return (0 until minOf(rows.length(), io.github.gamesbyian.chunks.model.RemoteTrackerStatus.MAX_TRACKERS)).mapNotNull { index ->
        val row = rows.opt(index) as? JSONObject
        val origin = names[row?.opt("url")] ?: return@mapNotNull null
        exactWireInteger(row?.opt("num_peers"))?.takeIf { it in 0..io.github.gamesbyian.chunks.model.PeerOrigins.MAX_PEERS }?.let { origin to it.toInt() }
    }.toMap()
}
