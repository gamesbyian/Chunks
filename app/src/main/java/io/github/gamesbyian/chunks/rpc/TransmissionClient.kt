package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.RemotePaths
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.IOException
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Authenticated Transmission client over its documented JSON RPC.
 *
 * Uses the legacy request scheme, which Transmission 4.1+ deliberately keeps
 * for compatibility, so one tested dialect covers 2.x-4.x. Torrents are
 * always addressed by hash string, never by the server's ephemeral integer.
 *
 * Retry policy: only the protocol-defined pre-execution rejections (409
 * session renewal, 401 challenge) are answered and resent, once each. Any
 * transport failure on a mutator is [ClientWriteUncertainException].
 */
internal class TransmissionClient(
    credentials: RemoteCredentials,
    private val wire: TransmissionReadOnlyRpc.Wire = TransmissionReadOnlyRpc.HttpWire(credentials.username, credentials.transmissionHeaders)
) : TorrentClient, NumberedQueueClient, ReviewedAdmissionClient, PieceMapClient, TransferSettingsClient, PeerFilterClient, PeerBindingClient, AdvancedSettingsClient, AssignedClientLabels {
    override val kind = TorrentClientKind.TRANSMISSION
    override fun reviewsStarts(version: String?) = version in admissionVersions
    override fun ordersQueue(version: String?) = true
    override fun reportsPieces(version: String?) = version in pieceMapVersions
    override fun changesTransferSettings(version: String?) = version in transferLimitVersions
    private val auth = credentials
    override val actionEnvironment by lazy { actionEnvironment(io.github.gamesbyian.chunks.model.RemoteBackendKind.TRANSMISSION, credentials) }
    private val endpoint: URI = TransmissionReadOnlyRpc.validateEndpoint(credentials.endpoint)
    private class RpcSession(val header: String) { val generation = Any() }
    @Volatile private var csrfSession: RpcSession? = null
    private var authorization: String? = null

    override suspend fun session(): ClientSessionInfo {
        val args = call("session-get", JSONObject(), mutating = false)
        val version = args.optString("version").takeIf { it.isNotBlank() && it.length <= 128 }
            ?: throw IOException(tr("rpc.transmission_client.transmission_version_unavailable", "Transmission version unavailable"))
        val dir = args.optString("download-dir").takeIf { it.startsWith("/") }
        return ClientSessionInfo(kind, version, dir, ClientCapability.entries.toSet() - ClientCapability.ADD_WITH_FILE_CHOICES)
    }

    override suspend fun nativeBandwidth(): NativeBandwidth? = readNativeBandwidth(requireChallenge = false)

    /** Transmission's cumulative statistics, kept across daemon restarts. */
    override suspend fun trafficTotals(): ClientTrafficTotals? {
        val stats = call("session-stats", JSONObject(), mutating = false).optJSONObject("cumulative-stats") ?: return null
        val down = exactWireInteger(stats.opt("downloadedBytes"))?.takeIf { it >= 0 } ?: return null
        val up = exactWireInteger(stats.opt("uploadedBytes"))?.takeIf { it >= 0 } ?: return null
        return ClientTrafficTotals(down, up, ClientTrafficTotals.Scope.ALL_TIME)
    }

    override val portTestService = "portcheck.transmissionbt.com"

    // Transmission may test a mapped port other than its configured one, so no number is claimed.
    override suspend fun testIncomingPort(): ClientPortTest? =
        (call("port-test", JSONObject(), mutating = false, exactResponse = true).opt("port-is-open") as? Boolean)
            ?.let { ClientPortTest(it, null) }

    suspend fun authenticatedNativeBandwidth(): NativeBandwidth? = readNativeBandwidth(requireChallenge = true)

    private suspend fun readNativeBandwidth(requireChallenge: Boolean): NativeBandwidth? {
        // Request just these client-wide fields. Keep units and values in one
        // session observation, excluding unrelated and secret-bearing settings.
        val fields = JSONArray(listOf("units", "speed-limit-down", "speed-limit-down-enabled",
            "speed-limit-up", "speed-limit-up-enabled", "alt-speed-enabled", "alt-speed-down", "alt-speed-up"))
        val args = call("session-get", JSONObject().put("fields", fields), mutating = false,
            requireChallenge = requireChallenge)
        val step = speedUnit(args) ?: return null
        fun rate(field: String): Long? {
            // Transmission 4.1 reports normal limits as decimals even at whole native units.
            val units = exactWireDecimal(args.opt(field)) ?: return null
            return try {
                Math.multiplyExact(units.longValueExact(), step).takeIf { it >= 0 }
            } catch (_: ArithmeticException) {
                null
            }
        }
        val download = rate("speed-limit-down") ?: return null
        val upload = rate("speed-limit-up") ?: return null
        val altDownload = rate("alt-speed-down") ?: return null
        val altUpload = rate("alt-speed-up") ?: return null
        return NativeBandwidth(
            NativeBandwidth.Limit(args.opt("speed-limit-down-enabled") as? Boolean ?: return null, download),
            NativeBandwidth.Limit(args.opt("speed-limit-up-enabled") as? Boolean ?: return null, upload),
            NativeBandwidth.Alternate(args.opt("alt-speed-enabled") as? Boolean ?: return null, altDownload, altUpload),
            step, canStoreDisabledRate = true
        )
    }

    /**
     * One `session-set` of only the changed keys of one field. Unlimited turns the normal limit
     * off and keeps its saved value; enabling sends the flag only when it was off.
     */
    override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
        val step = reviewed.nativeStepBytes ?: throw ClientRefusedException(tr("rpc.transmission_client.transmission_speed_unit_unknown",
            "Transmission speed unit unknown"))
        fun units(bytes: Long): Long = bytes.takeIf { it > 0 && it % step == 0L }?.div(step)
            ?: throw ClientRefusedException(tr("rpc.transmission_client.transmission_stores_limits_in_whole_speed_units",
                "Transmission stores limits in whole speed units"))
        val args = JSONObject()
        when (field) {
            BandwidthField.DOWNLOAD, BandwidthField.UPLOAD -> {
                val prefix = if (field == BandwidthField.DOWNLOAD) "speed-limit-down" else "speed-limit-up"
                val current = if (field == BandwidthField.DOWNLOAD) reviewed.download else reviewed.upload
                when (target) {
                    is BandwidthTarget.Stored -> {
                        if (ClientBandwidthEditor.representable(reviewed, field, target) != null)
                            throw ClientRefusedException(tr("rpc.transmission_client.the_saved_rate_cannot_be_changed_while",
                                "The saved rate cannot be changed while enabled or unsupported"))
                        args.put(prefix, target.bytesPerSecond / step)
                    }
                    BandwidthTarget.Unlimited -> args.put("$prefix-enabled", false)
                    is BandwidthTarget.Limit -> {
                        args.put(prefix, units(target.bytesPerSecond))
                        if (!current.enabled) args.put("$prefix-enabled", true)
                    }
                }
            }
            BandwidthField.ALTERNATE_DOWNLOAD, BandwidthField.ALTERNATE_UPLOAD -> {
                val limit = target as? BandwidthTarget.Limit
                    ?: throw ClientRefusedException(tr("rpc.transmission_client.transmission_alternative_limits_cannot_be_unlimited",
                        "Transmission alternative limits cannot be unlimited"))
                args.put(if (field == BandwidthField.ALTERNATE_DOWNLOAD) "alt-speed-down" else "alt-speed-up",
                    units(limit.bytesPerSecond))
            }
        }
        call("session-set", args, mutating = true)
    }

    /** The alternative-speed schedule from one projected `session-get`. */
    override suspend fun nativeSchedule(): NativeSchedule? {
        val fields = JSONArray(listOf("alt-speed-time-enabled", "alt-speed-time-begin", "alt-speed-time-end", "alt-speed-time-day"))
        val args = call("session-get", JSONObject().put("fields", fields), mutating = false, exactResponse = true)
        fun minute(key: String) = exactWireInteger(args.opt(key))?.takeIf { it in 0..1439 }?.toInt()
        return NativeSchedule(
            args.opt("alt-speed-time-enabled") as? Boolean ?: return null,
            minute("alt-speed-time-begin") ?: return null, minute("alt-speed-time-end") ?: return null,
            exactWireInteger(args.opt("alt-speed-time-day"))?.let(NativeSchedule::transmissionDays) ?: return null)
    }

    /** One `session-set` of `alt-speed-enabled`: an exact set, so a repeat cannot land on the other mode. */
    override suspend fun setAlternativeLimitsActive(reviewed: NativeBandwidth, active: Boolean) {
        call("session-set", JSONObject().put("alt-speed-enabled", active), mutating = true)
    }

    /** One `session-set` of exactly one schedule key. */
    override suspend fun setNativeSchedule(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) {
        val args = when (field) {
            ScheduleField.ENABLED -> JSONObject().put("alt-speed-time-enabled",
                (target as? ScheduleTarget.Switch)?.on ?: throw ClientRefusedException(tr("common.choose_on_or_off", "Choose on or off")))
            ScheduleField.START, ScheduleField.END -> {
                val minute = (target as? ScheduleTarget.Minute)?.minute?.takeIf { it in 0..1439 }
                    ?: throw ClientRefusedException(tr("common.choose_a_time_of_day", "Choose a time of day"))
                JSONObject().put(if (field == ScheduleField.START) "alt-speed-time-begin" else "alt-speed-time-end", minute)
            }
            ScheduleField.DAYS -> JSONObject().put("alt-speed-time-day", ClientScheduleEditor.transmissionMask(
                (target as? ScheduleTarget.Days)?.days ?: throw ClientRefusedException(tr("common.choose_days", "Choose days"))))
        }
        // A new session requires another schedule review, even after a pre-execution rejection.
        call("session-set", args, mutating = true, allowNegotiation = false)
    }

    /** Download defaults from one projected `session-get` (Transmission has no preallocation switch here). */
    override suspend fun nativeDownloads(): NativeDownloads? {
        val fields = JSONArray(listOf("download-dir", "incomplete-dir", "incomplete-dir-enabled",
            "start-added-torrents", "rename-partial-files"))
        val args = call("session-get", JSONObject().put("fields", fields), mutating = false)
        fun flag(key: String) = args.opt(key) as? Boolean
        fun path(key: String) = (args.opt(key) as? String)?.takeIf { it.startsWith("/") && it.length <= 4096 }
        return NativeDownloads(
            path("download-dir"),
            path("incomplete-dir")?.let { dir -> flag("incomplete-dir-enabled")?.let { NativeDownloads.Directory(it, dir) } },
            flag("start-added-torrents")?.not() ?: return null,
            null,
            flag("rename-partial-files") ?: return null)
    }

    /** One `session-set` of exactly one download-default key. */
    override suspend fun setNativeDownloads(reviewed: NativeDownloads, field: DownloadsField, on: Boolean) {
        val args = when (field) {
            DownloadsField.ADD_PAUSED -> JSONObject().put("start-added-torrents", !on)
            DownloadsField.PARTIAL_SUFFIX -> JSONObject().put("rename-partial-files", on)
            DownloadsField.QUEUE_NEW_FIRST -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_does_not_offer_this_queue_default",
                "Transmission does not offer this queue default"))
            DownloadsField.PREALLOCATE -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_preallocation_is_not_offered_here",
                "Transmission preallocation is not offered here"))
        }
        call("session-set", args, mutating = true, allowNegotiation = false)
    }

    override suspend fun setNativeDefaultDirectory(reviewed: NativeDownloads, directory: String) {
        call("session-set", JSONObject().put("download-dir", ClientHashes.requireDirectory(directory)),
            mutating = true, allowNegotiation = false)
    }

    /** Transmission finds an unfinished transfer's files through this setting, so none may be unfinished. */
    override suspend fun setNativeSecondDirectory(reviewed: NativeDownloads, target: NativeDownloads.Directory) {
        val folder = ClientHashes.requireDirectory(target.path)
        val unfinished = try {
            val rows = call("torrent-get", JSONObject().put("fields",
                JSONArray(listOf("leftUntilDone", "metadataPercentComplete"))), mutating = false).getJSONArray("torrents")
            (0 until rows.length()).count {
                val row = rows.getJSONObject(it)
                row.getLong("leftUntilDone") != 0L || row.getDouble("metadataPercentComplete") < 1.0
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw ClientRefusedException(tr("rpc.transmission_client.could_not_check_for_unfinished_transfers_on",
                "Could not check for unfinished transfers on Transmission"))
        }
        if (unfinished > 0) throw ClientRefusedException(
            tr("rpc.transmission_client.transmission_has_unfinished_transfer_s_whose_files",
                "Transmission has {unfinished} unfinished transfer(s) whose files it could lose track of. Finish them first",
                unfinished))
        call("session-set", JSONObject().put("incomplete-dir", folder).put("incomplete-dir-enabled", target.enabled),
            mutating = true, allowNegotiation = false)
    }

    /** Transmission's only RPC disk setting: `cache-size-mb` (MiB, 0 = off). */
    override suspend fun nativeDiskCache(): NativeDiskCache? {
        val args = call("session-get", JSONObject().put("fields", JSONArray(listOf("cache-size-mb"))), mutating = false)
        val mib = exactWireInteger(args.opt("cache-size-mb"))?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
        return NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to mib * 1024), sizeStepKiB = 1024)
    }

    /** One `session-set` of `cache-size-mb`. */
    override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
        val kib = (target as? DiskCacheTarget.Value)?.value?.takeIf { field == DiskCacheField.CACHE_SIZE }
            ?: throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_only_a_cache_size",
                "Transmission has only a cache size"))
        call("session-set", JSONObject().put("cache-size-mb", kib / 1024), mutating = true)
    }

    override val advancedSettings get() = AdvancedSetting.transmission
    override suspend fun advancedValues() = ClientAdvancedSettings(AdvancedSetting.read(advancedSettings,
        call("session-get", JSONObject().put("fields", JSONArray(advancedSettings.map { it.key })), mutating = false)))
    override suspend fun setAdvanced(setting: AdvancedSetting, value: Any) {
        if (setting !in advancedSettings || !setting.accepts(value)) throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_such_setting",
            "Transmission has no such setting"))
        call("session-set", JSONObject().put(setting.key, value), mutating = true)
    }

    override suspend fun peerBinding(): ClientPeerBinding? {
        val args = call("session-get", JSONObject().put("fields",
            JSONArray(listOf("peer-port", "peer-port-random-on-start", "encryption"))), mutating = false)
        val port = exactWireInteger(args.opt("peer-port"))?.takeIf { it in 0..65_535 } ?: return null
        return ClientPeerBinding(port..port, args.opt("peer-port-random-on-start") as? Boolean, randomIsNow = false,
            encryptionOf(args.opt("encryption")), listOf(NativeNetwork.Encryption.REQUIRED,
                NativeNetwork.Encryption.PREFERRED, NativeNetwork.Encryption.ALLOWED))
    }

    /** One `session-set` of exactly one key. */
    override suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget) {
        val change = JSONObject()
        when {
            field == PeerBindingField.PORT && target is PeerBindingTarget.Port -> change.put("peer-port", target.port)
            field == PeerBindingField.RANDOM && target is PeerBindingTarget.Switch -> change.put("peer-port-random-on-start", target.on)
            field == PeerBindingField.ENCRYPTION && target is PeerBindingTarget.Rule -> change.put("encryption", when (target.encryption) {
                NativeNetwork.Encryption.REQUIRED -> "required"
                NativeNetwork.Encryption.PREFERRED -> "preferred"
                NativeNetwork.Encryption.ALLOWED -> "tolerated"
                else -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_such_encryption_rule",
                    "Transmission has no such encryption rule"))
            })
            else -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_such_setting",
                "Transmission has no such setting"))
        }
        call("session-set", change, mutating = true)
    }

    private fun encryptionOf(value: Any?) = when (value) {
        "required" -> NativeNetwork.Encryption.REQUIRED
        "preferred" -> NativeNetwork.Encryption.PREFERRED
        "tolerated" -> NativeNetwork.Encryption.ALLOWED
        else -> NativeNetwork.Encryption.UNKNOWN
    }

    override suspend fun peerFilter(): ClientPeerFilter? {
        val args = call("session-get", JSONObject().put("fields",
            JSONArray(listOf("blocklist-enabled", "blocklist-url", "blocklist-size"))), mutating = false)
        return ClientPeerFilter(args.opt("blocklist-enabled") as? Boolean ?: return null,
            args.opt("blocklist-url") as? String ?: return null, sourceIsFile = false, updates = true)
            .loaded(exactWireInteger(args.opt("blocklist-size"))?.takeIf { it >= 0 })
    }

    /** One `session-set` of exactly one blocklist key. */
    override suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget) {
        val change = JSONObject()
        when {
            field == PeerFilterField.ON && target is PeerFilterTarget.Switch -> change.put("blocklist-enabled", target.on)
            field == PeerFilterField.SOURCE && target is PeerFilterTarget.Source -> change.put("blocklist-url", target.value)
            else -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_such_setting",
                "Transmission has no such setting"))
        }
        call("session-set", change, mutating = true)
    }

    /** Transmission answers when the download has ended, with the number of rules it now has. */
    override suspend fun updatePeerFilter(reviewed: ClientPeerFilter): (ClientPeerFilter) -> Boolean {
        val rules = exactWireInteger(call("blocklist-update", JSONObject(), mutating = true).opt("blocklist-size"))
        return { it.rules != null && it.rules == rules }
    }

    /** Network settings from one projected `session-get`; Transmission peer limits are always numbers. */
    override suspend fun nativeNetwork(): NativeNetwork? {
        val fields = JSONArray(listOf("peer-port", "peer-port-random-on-start",
            "encryption", "dht-enabled", "pex-enabled", "lpd-enabled",
            "port-forwarding-enabled", "peer-limit-global", "peer-limit-per-torrent"))
        val args = call("session-get", JSONObject().put("fields", fields), mutating = false)
        fun flag(key: String) = args.opt(key) as? Boolean
        fun peers(key: String) = exactWireInteger(args.opt(key))?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
            ?.let { NativeNetwork.Limit(true, it) }
        return NativeNetwork(
            exactWireInteger(args.opt("peer-port"))?.takeIf { it in 0..65_535 },
            encryptionOf(args.opt("encryption")),
            flag("dht-enabled") ?: return null, flag("pex-enabled") ?: return null,
            flag("lpd-enabled") ?: return null, flag("port-forwarding-enabled") ?: return null,
            peers("peer-limit-global") ?: return null, peers("peer-limit-per-torrent") ?: return null,
            unlimitedPeersExpressible = false, randomPortOnRestart = flag("peer-port-random-on-start"))
    }

    /** One `session-set` of exactly one network key. */
    override suspend fun setNativeNetwork(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) {
        val key = when (field) {
            NetworkField.DHT -> "dht-enabled"
            NetworkField.PEX -> "pex-enabled"
            NetworkField.LSD -> "lpd-enabled"
            NetworkField.PORT_FORWARDING -> "port-forwarding-enabled"
            NetworkField.GLOBAL_UPLOAD_CEILING, NetworkField.GLOBAL_DOWNLOAD_CEILING,
            NetworkField.MIN_UPLOAD_SLOTS, NetworkField.MIN_DOWNLOAD_SLOTS,
            NetworkField.NORMAL_MINIMUM, NetworkField.SEED_MINIMUM, NetworkField.SEED_PEERS, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> throw ClientRefusedException(tr("common.rtorrent_default_only",
                "rTorrent default only"))
            NetworkField.PEERS_GLOBAL -> "peer-limit-global"
            NetworkField.PEERS_PER_TORRENT -> "peer-limit-per-torrent"
            NetworkField.ATTEMPTS_PER_SECOND -> throw ClientRefusedException(tr("rpc.transmission_client.no_connection_attempt_rate_over_rpc",
                "No connection attempt rate over RPC"))
            NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT ->
                throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_upload_slot_setting_over",
                    "Transmission has no upload-slot setting over RPC"))
        }
        val args = JSONObject()
        when (target) {
            is NetworkTarget.Switch -> args.put(key, target.on)
            is NetworkTarget.Count -> args.put(key, target.count.takeIf { it in 1..Int.MAX_VALUE.toLong() }
                ?: throw ClientRefusedException(tr("rpc.transmission_client.invalid_transmission_peer_limit",
                    "Invalid Transmission peer limit")))
            NetworkTarget.Inherit -> throw ClientRefusedException(tr("common.no_inherited_peer_limit_here", "No inherited peer limit here"))
            NetworkTarget.Unlimited -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_needs_a_peer_limit",
                "Transmission needs a peer limit"))
        }
        call("session-set", args, mutating = true)
    }

    /** Ratio and idle limits, each with its own switch; Transmission stops a transfer at a limit. */
    override suspend fun nativeSeedingLimits(): NativeSeedingLimits? {
        val fields = JSONArray(listOf("seedRatioLimit", "seedRatioLimited", "idle-seeding-limit", "idle-seeding-limit-enabled"))
        val args = call("session-get", JSONObject().put("fields", fields), mutating = false, exactDecimals = true)
        val ratio = exactWireDecimal(args.opt("seedRatioLimit"))?.takeIf { it.signum() >= 0 } ?: return null
        val idle = exactWireInteger(args.opt("idle-seeding-limit"))?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
        return NativeSeedingLimits(
            NativeSeedingLimits.Ratio(args.opt("seedRatioLimited") as? Boolean ?: return null, ratio),
            null,
            NativeSeedingLimits.Minutes(args.opt("idle-seeding-limit-enabled") as? Boolean ?: return null, idle),
            SeedLimitAction.STOP, storesDisabledLimits = true)
    }

    /** One `session-set` of only the changed keys; turning a limit off keeps its saved value. */
    override suspend fun setNativeSeedingLimit(reviewed: NativeSeedingLimits, field: SeedingLimitField, target: SeedingLimitTarget) {
        if (target.keepOff && ClientSeedingLimitEditor.representable(reviewed, field, target) != null)
            throw ClientRefusedException(tr("common.review_this_inactive_seeding_limit_again", "Review this inactive seeding limit again"))
        val args = JSONObject()
        when (field) {
            SeedingLimitField.RATIO -> {
                val current = reviewed.ratio ?: throw ClientRefusedException(tr("rpc.transmission_client.no_transmission_ratio_limit",
                    "No Transmission ratio limit"))
                when (target) {
                    SeedingLimitTarget.Off -> args.put("seedRatioLimited", false)
                    is SeedingLimitTarget.Ratio -> {
                        args.put("seedRatioLimit", target.value.toDouble())
                        if (!current.enabled && !target.keepOff) args.put("seedRatioLimited", true)
                    }
                    else -> throw ClientRefusedException(tr("common.choose_a_ratio", "Choose a ratio"))
                }
            }
            SeedingLimitField.IDLE_TIME -> {
                val current = reviewed.idleMinutes ?: throw ClientRefusedException(tr("rpc.transmission_client.no_transmission_idle_limit",
                    "No Transmission idle limit"))
                when (target) {
                    SeedingLimitTarget.Off -> args.put("idle-seeding-limit-enabled", false)
                    is SeedingLimitTarget.Minutes -> {
                        args.put("idle-seeding-limit", target.minutes)
                        if (!current.enabled && !target.keepOff) args.put("idle-seeding-limit-enabled", true)
                    }
                    else -> throw ClientRefusedException(tr("rpc.transmission_client.choose_minutes", "Choose minutes"))
                }
            }
            SeedingLimitField.SEEDING_TIME -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_total_seeding_time_limit",
                "Transmission has no total seeding-time limit"))
        }
        call("session-set", args, mutating = true, allowNegotiation = !target.keepOff)
    }

    /** Download and seed queues: each has its own switch and keeps its size while off. */
    override suspend fun nativeQueue(): NativeQueue? {
        val fields = JSONArray(listOf("download-queue-enabled", "download-queue-size",
            "seed-queue-enabled", "seed-queue-size", "queue-stalled-enabled", "queue-stalled-minutes"))
        val args = call("session-get", JSONObject().put("fields", fields), mutating = false)
        return queueLimits(args)
    }

    private fun queueLimits(args: JSONObject): NativeQueue? {
        fun limit(prefix: String): NativeQueue.Limit? {
            val enabled = args.opt("$prefix-enabled") as? Boolean ?: return null
            val size = exactWireInteger(args.opt("$prefix-size"))?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
            return NativeQueue.Limit(enabled, size)
        }
        val minutes = args.exactFileInteger("queue-stalled-minutes")?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
        return NativeQueue(null, limit("download-queue") ?: return null, limit("seed-queue") ?: return null, null,
            exemptSlow = minutes?.let { args.opt("queue-stalled-enabled") as? Boolean }, stalledMinutes = minutes)
    }

    private suspend fun admissionSnapshot(hash: String, pressureOnly: Boolean): RemoteAdmission? {
        val fields = listOf("version", "download-queue-enabled", "download-queue-size",
            "seed-queue-enabled", "seed-queue-size", "queue-stalled-enabled", "queue-stalled-minutes")
        val settings = call("session-get", JSONObject().put("fields", JSONArray(fields)), mutating = false,
            exactResponse = true, requireChallenge = pressureOnly)
        val version = settings.opt("version") as? String
        val generation = requireNotNull(csrfSession).generation
        val limits = requireNotNull(queueLimits(settings))
        if (pressureOnly && !limits.downloads.limited && !limits.seeds.limited) return null
        val stalled = if (requireNotNull(settings.opt("queue-stalled-enabled") as? Boolean))
            requireNotNull(settings.exactFileInteger("queue-stalled-minutes")).also { require(it > 0) } else null
        val columns = TransmissionQueueActivity.fields + listOf("addedDate", "totalSize", "downloadDir", "error",
            "metadataPercentComplete", "leftUntilDone", "sizeWhenDone", "haveValid", "haveUnchecked", "isStalled", "rateDownload", "rateUpload", "uploadRatio")
        val response = call("torrent-get", JSONObject().put("fields", JSONArray(columns)), mutating = false,
            searchBounded = true, exactResponse = true)
        require(generation === csrfSession?.generation)
        return RemoteAdmission.transmission(this, generation, hash, limits,
            response.getJSONArray("torrents"), pressureOnly, stalled, version)?.also {
            if (version !in admissionVersions) throw UnqualifiedAdmissionVersion()
        }
    }

    override suspend fun reviewAdmission(hash: String): RemoteAdmission? {
        val first = admissionSnapshot(ClientHashes.requireHash(hash), true) ?: return null
        require(first.matches(admissionSnapshot(hash, false), emptySet()))
        return first
    }

    override suspend fun applyAdmissionStep(review: RemoteAdmission, mode: RemoteAdmission.Mode,
        selected: Set<String>, stopped: Set<String>, removals: Set<String>): ClientOperationOutcome =
        applyReviewedAdmissionStep(review, mode, selected, stopped, removals,
            { admissionSnapshot(review.target.hash, false) }) { hash, victim, remove, dispatch ->
            val method = when {
                remove -> "torrent-remove"
                victim -> "torrent-stop"
                mode == RemoteAdmission.Mode.FORCE -> "torrent-start-now"
                else -> "torrent-start"
            }
            val args = ids(hash)
            if (remove) args.put("delete-local-data", false)
            var requested = false
            call(method, args, mutating = true, beforeWrite = {
                if (requested || !review.boundTo(this, requireNotNull(csrfSession).generation))
                    throw ClientRefusedException(tr("rpc.transmission_client.review_this_connection_again", "Review this connection again"))
                dispatch()
                requested = true
            })
        }

    /** One `session-set` of only the changed keys of one queue; turning it off keeps the saved size. */
    override suspend fun setNativeQueue(reviewed: NativeQueue, field: QueueField, target: QueueTarget) {
        val (prefix, current) = when (field) {
            QueueField.DOWNLOADS -> "download-queue" to reviewed.downloads
            QueueField.SEEDS -> "seed-queue" to reviewed.seeds
            QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS -> throw ClientRefusedException(tr("common.qbittorrent_setting_only",
                "qBittorrent setting only"))
            QueueField.STALLED_MINUTES -> {
                if (target !is QueueTarget.Minutes || ClientQueueEditor.representable(reviewed, field, target) != null)
                    throw ClientRefusedException(tr("rpc.transmission_client.review_a_positive_stalled_interval_first",
                        "Review a positive stalled interval first"))
                call("session-set", JSONObject().put("queue-stalled-minutes", target.count), mutating = true, allowNegotiation = false)
                return
            }
            QueueField.EXEMPT_SLOW -> {
                if (reviewed.exemptSlow == null || reviewed.stalledMinutes == null || target !is QueueTarget.Switch)
                    throw ClientRefusedException(tr("rpc.transmission_client.review_the_stalled_queue_interval_first",
                        "Review the stalled queue interval first"))
                call("session-set", JSONObject().put("queue-stalled-enabled", target.on), mutating = true, allowNegotiation = false)
                return
            }
            QueueField.TOTAL -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_overall_active_limit",
                "Transmission has no overall active limit"))
            QueueField.QUEUEING -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_single_queueing_switch",
                "Transmission has no single queueing switch"))
            QueueField.CHECKING -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_has_no_checking_limit",
                "Transmission has no checking limit"))
        }
        val args = JSONObject()
        when (target) {
            is QueueTarget.StoredSlots -> {
                if (ClientQueueEditor.representable(reviewed, field, target) != null)
                    throw ClientRefusedException(tr("rpc.transmission_client.review_the_disabled_queue_and_its_saved",
                        "Review the disabled queue and its saved count"))
                args.put("$prefix-size", target.count)
            }
            QueueTarget.Unlimited -> args.put("$prefix-enabled", false)
            is QueueTarget.Slots -> {
                args.put("$prefix-size", target.count.takeIf { it in 1..Int.MAX_VALUE.toLong() }
                    ?: throw ClientRefusedException(tr("rpc.transmission_client.transmission_queues_need_at_least_one_slot",
                        "Transmission queues need at least one slot")))
                if (!current.limited) args.put("$prefix-enabled", true)
            }
            is QueueTarget.Threshold, is QueueTarget.Minutes, is QueueTarget.Switch -> throw ClientRefusedException(tr("common.choose_a_number_of_transfers",
                "Choose a number of transfers"))
        }
        call("session-set", args, mutating = true)
    }

    override suspend fun transferSource(hash: String): ClientAddSource? {
        val exact = ClientHashes.requireHash(hash)
        val rows = call("torrent-get", JSONObject().put("ids", JSONArray().put(exact))
            .put("fields", JSONArray(listOf("hashString", "magnetLink", "isPrivate", "metadataPercentComplete"))),
            mutating = false, exactDecimals = true)
            .optJSONArray("torrents") ?: throw IOException(tr("rpc.transmission_client.transmission_source_unavailable",
                "Transmission source unavailable"))
        val row = exactProtocolRow((0 until rows.length()).map {
            rows.optJSONObject(it) ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_source_row",
                "Invalid Transmission source row"))
        }, exact) { it.optString("hashString") } ?: return null
        // A pending magnet reports isPrivate=false even though its tracker privacy is unknown.
        if (row.opt("isPrivate") != false ||
            exactWireDecimal(row.opt("metadataPercentComplete"))?.compareTo(java.math.BigDecimal.ONE) != 0) return null
        val magnet = (row.opt("magnetLink") as? String)?.takeIf { it.startsWith("magnet:?") } ?: return null
        if (!ReviewedQueueRoster.hasOnlyReportedV1Topic(exact, magnet)) return null
        // Transmission's own magnet carries this job's trackers and name.
        return runCatching { ClientAddSource.Magnet(magnet) }.getOrNull()?.takeIf { it.infoHash == exact }
    }

    override suspend fun provenV1(hashes: List<String>, progress: (Int) -> Unit): Set<String> {
        val exact = hashes.map(ClientHashes::requireHash)
        if (exact.isEmpty()) return emptySet()
        val rows = call("torrent-get", JSONObject().put("ids", JSONArray(exact))
            .put("fields", JSONArray(listOf("hashString", "magnetLink", "metadataPercentComplete"))),
            mutating = false, exactDecimals = true)
            .optJSONArray("torrents") ?: throw IOException(tr("rpc.transmission_client.transmission_identities_unavailable",
                "Transmission identities unavailable"))
        val proven = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_identity_row",
                "Invalid Transmission identity row"))
            val hash = row.opt("hashString") as? String
            val magnet = row.opt("magnetLink") as? String
            // Until its metadata arrives, a hybrid job added by its v1 hash looks like a plain one.
            val described = exactWireDecimal(row.opt("metadataPercentComplete"))?.compareTo(java.math.BigDecimal.ONE) == 0
            hash?.takeIf { described && it in exact && magnet != null && ReviewedQueueRoster.hasOnlyReportedV1Topic(it, magnet) }
        }
        progress(exact.size)
        return proven.toSet()
    }

    override suspend fun torrents(): List<ClientTorrent> = get(null).map(::torrentOf)
    override suspend fun liveProgress(hashes: List<String>): List<ClientTorrent> =
        if (hashes.isEmpty()) emptyList() else get(hashes.map(ClientHashes::requireHash)).map(::torrentOf)

    override suspend fun torrent(hash: String): ClientTorrent? {
        val exact = ClientHashes.requireHash(hash)
        return exactProtocolRow(get(listOf(exact)), exact) { it.optString("hashString") }?.let(::torrentOf)
    }

    internal data class RecoveryState(
        val status: Long, val directory: String, val name: String, val files: List<Pair<String, Long>>,
        private val id: Long, private val addedAt: Long, val session: Any
    )

    internal suspend fun admitsRecovery(): Boolean {
        val args = call("session-get", JSONObject().put("fields",
            JSONArray(listOf("version", "rpc-version", "incomplete-dir-enabled"))), mutating = false)
        return args.opt("version") == TransmissionPieceStates.VERSION &&
            exactWireInteger(args.opt("rpc-version")) == 17L && args.opt("incomplete-dir-enabled") == false
    }

    internal suspend fun recoveryStatus(hash: String, expected: RecoveryState): Long? {
        val observed = readRecoveryState(hash, unchangedFiles = expected.files) ?: return null
        return observed.status.takeIf { observed.copy(status = expected.status) == expected }
    }

    internal suspend fun recoveryState(hash: String): RecoveryState? = readRecoveryState(hash, unchangedFiles = null)

    private suspend fun readRecoveryState(hash: String, unchangedFiles: List<Pair<String, Long>>?): RecoveryState? {
        val fields = if (unchangedFiles == null) RECOVERY_FIELDS else RECOVERY_FIELDS - "files"
        val row = readFileRow(ClientHashes.requireHash(hash), fields, searchBounded = true, exactDecimals = true)
        val session = csrfSession?.generation ?: return null
        val state = row.exactFileInteger("status") ?: return null
        val dir = row.opt("downloadDir") as? String ?: return null
        val name = (row.opt("name") as? String)?.takeIf { RemotePaths.safeSegment(it) && '/' !in it } ?: return null
        val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: return null
        val added = row.exactFileInteger("addedDate")?.takeIf { it > 0 } ?: return null
        if (RemotePaths.normalRoot(dir) != dir ||
            exactWireDecimal(row.opt("metadataPercentComplete"))?.compareTo(java.math.BigDecimal.ONE) != 0) return null
        return RecoveryState(state, dir, name, unchangedFiles ?: recoveryFiles(row) ?: return null, id, added, session)
    }

    internal suspend fun rebindRecovery(hash: String, expected: RecoveryState, target: String) =
        recoveryWrite("torrent-set-location", ids(hash).put("location", ClientHashes.requireDirectory(target))
            .put("move", false), expected)

    internal suspend fun recheckRecovery(hash: String, expected: RecoveryState) =
        recoveryWrite("torrent-verify", ids(hash), expected)

    internal suspend fun startRecovered(hash: String, expected: RecoveryState) =
        recoveryWrite("torrent-start", ids(hash), expected)

    private suspend fun recoveryWrite(method: String, args: JSONObject, expected: RecoveryState) {
        call(method, args, mutating = true, allowNegotiation = false, beforeWrite = {
            if (csrfSession?.generation !== expected.session) throw ClientRefusedException(tr("rpc.transmission_client.the_transmission_session_changed",
                "The Transmission session changed"))
        })
    }

    private fun recoveryFiles(row: JSONObject): List<Pair<String, Long>>? {
        val files = row.optJSONArray("files")?.takeIf { it.length() in 1..1024 } ?: return null
        return (0 until files.length()).map { index ->
            val file = files.optJSONObject(index) ?: return null
            val name = file.exactFilePath("name")
            if (RemotePaths.segments("/$name").isNullOrEmpty()) return null
            name to (file.exactFileInteger("length")?.takeIf { it >= 0 } ?: return null)
        }
    }

    internal suspend fun recoveryPathIsIndependent(hash: String, path: String): Boolean {
        val fields = JSONArray(listOf("hashString", "downloadDir"))
        val rows = call("torrent-get", JSONObject().put("fields", fields),
            mutating = false, searchBounded = true).optJSONArray("torrents") ?: return false
        val seen = hashSetOf<String>()
        var inspections = 0
        for (index in 0 until rows.length()) {
            val candidate = rows.optJSONObject(index) ?: return false
            val other = ClientHashes.requireHash(candidate.getString("hashString"))
            if (!seen.add(other)) return false
            if (other == hash) continue
            val dir = (candidate.opt("downloadDir") as? String)?.trimEnd('/') ?: return false
            if (RemotePaths.segments(dir.ifEmpty { "/" }) == null) return false
            if (dir.isNotEmpty() && !RemotePaths.overlaps(dir, path)) continue
            if (++inspections > 64) return false
            val witnessed = readFileRow(other, listOf("hashString", "downloadDir", "files"), searchBounded = true)
            if (witnessed.optString("downloadDir").trimEnd('/') != dir) return false
            val files = recoveryFiles(witnessed) ?: return false
            if (files.any { (name, _) -> RemotePaths.overlaps("$dir/$name", path) }) return false
        }
        return hash in seen
    }

    /** Read only. The native ID corroborates the exact hash across both reports. */
    override suspend fun readPieceMap(hash: String, sessionVersion: String): ReportedPieceMap? {
        if (sessionVersion !in pieceMapVersions) return null
        return try {
            val exact = ClientHashes.requireHash(hash)
            suspend fun read() = TransmissionPieceStates.read(readFileRow(exact, TransmissionPieceStates.fields,
                searchBounded = true, exactDecimals = true))
            val snapshot = read() ?: return null
            val map = snapshot.map() ?: return null
            if (snapshot == read()) map else null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    /** One exact torrent-get read. Transmission reports zero-based global queue positions. */
    suspend fun queuePosition(hash: String): Int? {
        val exact = ClientHashes.requireHash(hash)
        val row = readFileRow(exact, listOf("hashString", "queuePosition"), searchBounded = true)
        return exactWireInteger(row.opt("queuePosition"))?.takeIf { it in 0 until Int.MAX_VALUE.toLong() }
            ?.toInt()?.plus(1)
    }

    override suspend fun queueRoster(): ReviewedQueueRoster {
        val args = call("torrent-get", JSONObject().put("fields", JSONArray(
            listOf("hashString", "queuePosition", "id", "status", "downloadDir"))),
            mutating = false, searchBounded = true, exactResponse = true)
        return ReviewedQueueRoster.transmission(this, args.optJSONArray("torrents")
            ?: throw IOException(tr("rpc.transmission_client.transmission_queue_unavailable", "Transmission queue unavailable")))
    }

    /** Confirm exact active/waiting categories and order through two complete observations. */
    suspend fun queueLimitActivity(): TransmissionQueueActivity? {
        suspend fun read(): TransmissionQueueActivity {
            val reply = call("torrent-get", JSONObject().put("fields", JSONArray(TransmissionQueueActivity.fields)),
                mutating = false, searchBounded = true, exactResponse = true)
            return TransmissionQueueActivity.read(reply.optJSONArray("torrents")
                ?: throw IOException(tr("rpc.transmission_client.transmission_did_not_report_a_complete_queue",
                    "Transmission did not report a complete queue")))
        }
        val first = read()
        return read().takeIf { it == first }
    }

    /** One native zero-based move after the same stopped-roster and journal checks as an edge move. */
    override suspend fun moveToStoppedPosition(
        hash: String, reviewed: ReviewedQueueRoster, target: QueuePositionTarget
    ): ClientOperationOutcome = moveReviewedStoppedQueue(hash, reviewed, target) { exact, beforeWrite ->
        call("torrent-set", ids(exact).put("queuePosition", target.position - 1),
            mutating = true, beforeWrite = beforeWrite)
    }

    override suspend fun moveInStoppedQueue(
        hash: String, reviewed: ReviewedQueueRoster, direction: QueueOrderMove
    ): ClientOperationOutcome = moveReviewedStoppedQueue(hash, reviewed, direction) { exact, beforeWrite ->
        val method = when (direction) {
            QueueOrderMove.FRONT -> "queue-move-top"
            QueueOrderMove.EARLIER -> "queue-move-up"
            QueueOrderMove.LATER -> "queue-move-down"
            QueueOrderMove.BACK -> "queue-move-bottom"
        }
        call(method, JSONObject().put("ids", JSONArray().put(exact)), mutating = true, beforeWrite = beforeWrite)
    }

    override val reportsPeerDirections: Boolean get() = true

    /** Transmission's `peers` field for one exact transfer; each peer reports `isIncoming`. */
    override suspend fun peerDirections(hash: String): io.github.gamesbyian.chunks.model.RemotePeerDirections? {
        val exact = ClientHashes.requireHash(hash)
        val row = readFileRow(exact, listOf("hashString", "peers"), searchBounded = false)
        return transmissionPeerDirections(row)
    }

    override val reportsPeerOrigins: Boolean get() = true
    override suspend fun peerOrigins(hash: String) = transmissionPeerOrigins(readFileRow(ClientHashes.requireHash(hash),
        listOf("hashString", "peersFrom", "haveValid", "haveUnchecked"), searchBounded = false))

    override val reportsTrackerStatus: Boolean get() = true
    override val supportsAnnounce: Boolean get() = true

    /** Transmission's `trackerStats` for one exact transfer; only the announce state and outcome flags are read. */
    override suspend fun trackerStatus(hash: String): io.github.gamesbyian.chunks.model.TrackerFacts? {
        val exact = ClientHashes.requireHash(hash)
        val row = readFileRow(exact, listOf("hashString", "trackerStats"), searchBounded = false)
        return transmissionTrackerStatus(row)
    }

    override val reportsLabels: Boolean get() = true

    /** `labels` exists since Transmission 3.00. */
    override suspend fun assignedLabelValues(hash: String, word: String): List<String>? {
        if (word != "label") return null
        val row = readFileRow(ClientHashes.requireHash(hash), listOf("hashString", "labels"), searchBounded = false)
        return row.optJSONArray("labels")?.let(ClientLabelText::strings)
    }

    override suspend fun labels(hash: String): List<ClientLabelField>? {
        val values = assignedLabelValues(hash, "label") ?: return null
        val rows = call("torrent-get", JSONObject().put("fields", JSONArray().put("labels")), mutating = false).getJSONArray("torrents")
        val known = (0 until rows.length()).flatMap { ClientLabelText.strings(rows.getJSONObject(it).getJSONArray("labels")) }
        return listOf(ClientLabelField("label", single = false, values, ClientLabelText.known(known)))
    }

    /** Transmission takes only the whole list, so [fresh] is written back with this one difference. */
    override suspend fun changeLabel(hash: String, fresh: ClientLabelField, label: String, on: Boolean) {
        call("torrent-set", ids(ClientHashes.requireHash(hash)).put("labels", JSONArray(fresh.with(label, on))), mutating = true)
    }

    override val sourceKinds: Set<ClientSourceKind> get() = ClientSourceKind.entries.toSet()

    /** Transmission reports web seeds but has no way to change them. */
    override suspend fun sources(hash: String, kind: ClientSourceKind): ClientSources? {
        val field = if (kind == ClientSourceKind.TRACKER) "trackers" else "webseeds"
        // `trackerList` exists since Transmission 4.0, and only it can give the tiers another order.
        val reply = readFileRow(ClientHashes.requireHash(hash),
            listOfNotNull("hashString", field, "trackerList".takeIf { kind == ClientSourceKind.TRACKER }), searchBounded = false)
        val rows = reply.optJSONArray(field) ?: return null
        fun invalid(): Nothing = throw IOException(tr("rpc.transmission_client.invalid_transmission_source_row",
            "Invalid Transmission source row"))
        return if (kind == ClientSourceKind.WEB_SEED)
            ClientSourceText.list(ClientSourceText.rows(rows) { ClientSource(it as? String ?: invalid()) }, adds = false, removes = false)
        else ClientSourceText.list(ClientSourceText.rows(rows) { row ->
            val value = row as? JSONObject ?: invalid()
            ClientSource(value.opt("announce") as? String ?: invalid(), (value.opt("tier") as? Number)?.toInt() ?: invalid(),
                (value.opt("id") as? Number)?.toLong() ?: invalid())
        }, adds = true, removes = true, orders = reply.opt("trackerList") is String)
    }

    /** One address per line, with an empty line between tiers. */
    override suspend fun orderTrackers(hash: String, tiers: List<List<ClientSource>>) {
        if (tiers.flatten().any { source -> source.address.any { it <= ' ' } }) throw ClientRefusedException(tr("rpc.transmission_client.an_address_cannot_be_sent_in_a",
            "An address cannot be sent in a list"))
        call("torrent-set", ids(ClientHashes.requireHash(hash))
            .put("trackerList", tiers.joinToString("\n\n") { tier -> tier.joinToString("\n") { it.address } }), mutating = true)
    }

    /** `trackerAdd` and `trackerRemove` name one entry each, so the rest of the list is never rewritten. */
    override suspend fun changeSource(
        hash: String, kind: ClientSourceKind, fresh: ClientSources, add: String?, remove: ClientSource?
    ) {
        if (kind != ClientSourceKind.TRACKER) throw ClientRefusedException(tr("rpc.transmission_client.transmission_does_not_change_web_seeds",
            "Transmission does not change web seeds"))
        require((add == null) != (remove == null))
        val args = ids(ClientHashes.requireHash(hash))
        if (add != null) args.put("trackerAdd", JSONArray().put(add))
        else args.put("trackerRemove", JSONArray().put(requireNotNull(remove?.nativeId)))
        call("torrent-set", args, mutating = true)
    }

    override suspend fun files(hash: String): List<ClientFile> = readFiles(hash, null)

    override suspend fun searchFiles(hash: String, maxFiles: Int): List<ClientFile> {
        require(maxFiles in 1..10_000)
        return readFiles(hash, maxFiles)
    }

    private suspend fun readFiles(hash: String, maxFiles: Int?): List<ClientFile> {
        val exact = ClientHashes.requireHash(hash)
        val searchStamp = maxFiles?.let {
            fileRosterStamp(readFileRow(exact, FILE_ROSTER_IDENTITY, searchBounded = true)).also { stamp ->
                if (stamp.count != null && stamp.count > maxFiles) throw FileSearchLimitReached()
            }
        }
        val fields = (if (searchStamp == null) listOf("hashString") else FILE_ROSTER_IDENTITY) +
            listOf("files", "fileStats")
        val row = readFileRow(exact, fields, searchBounded = searchStamp != null)
        val files = row.optJSONArray("files") ?: throw IOException(tr("rpc.transmission_client.transmission_file_list_unavailable",
            "Transmission file list unavailable"))
        val stats = row.optJSONArray("fileStats") ?: throw IOException(tr("rpc.transmission_client.transmission_file_list_unavailable",
            "Transmission file list unavailable"))
        if (files.length() != stats.length()) throw IOException(tr("rpc.transmission_client.inconsistent_transmission_file_list",
            "Inconsistent Transmission file list"))
        if (maxFiles != null && files.length() > maxFiles) throw FileSearchLimitReached()
        if (searchStamp != null) verifyFileRoster(searchStamp, fileRosterStamp(row), files.length())
        return (0 until files.length()).map { i ->
            val file = files.getJSONObject(i)
            val stat = stats.getJSONObject(i)
            val size = file.exactFileInteger("length")?.takeIf { it >= 0 }
                ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_file_length", "Invalid Transmission file length"))
            val wanted = stat.opt("wanted") as? Boolean ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_file_selection",
                "Invalid Transmission file selection"))
            val priority = when (stat.exactFileInteger("priority")) {
                -1L -> ClientFilePriority.LOW
                0L -> ClientFilePriority.NORMAL
                1L -> ClientFilePriority.HIGH
                else -> throw IOException(tr("rpc.transmission_client.invalid_transmission_file_priority",
                    "Invalid Transmission file priority"))
            }
            ClientFile(
                index = i,
                path = file.exactFilePath("name"),
                sizeBytes = size,
                completedBytes = file.exactFileInteger("bytesCompleted")?.takeIf { it in 0L..size },
                priority = if (wanted) priority else ClientFilePriority.SKIP
            )
        }
    }

    private suspend fun readFileRow(exact: String, fields: List<String>, searchBounded: Boolean,
        exactDecimals: Boolean = false): JSONObject {
        val args = call("torrent-get", JSONObject()
            .put("ids", JSONArray().put(exact))
            .put("fields", JSONArray(fields)), mutating = false, searchBounded = searchBounded,
            exactDecimals = exactDecimals)
        val rows = args.optJSONArray("torrents") ?: throw IOException(tr("rpc.transmission_client.transmission_file_list_unavailable",
            "Transmission file list unavailable"))
        return exactProtocolRow((0 until rows.length()).map { rows.getJSONObject(it) }, exact) { it.optString("hashString") }
            ?: throw IOException(tr("rpc.transmission_client.transmission_transfer_not_found", "Transmission transfer not found"))
    }

    private val RECOVERY_FIELDS = listOf("hashString", "id", "addedDate", "downloadDir", "status",
        "metadataPercentComplete", "name", "files")

    private data class FileRosterStamp(val nativeId: Long, val count: Long?)

    private fun fileRosterStamp(row: JSONObject): FileRosterStamp {
        // The exact hash still addresses both calls. The transient numeric ID
        // only rejects replacement of the same hash during this observation.
        val id = row.exactFileInteger("id")?.takeIf { it > 0 }
            ?: throw IOException(tr("rpc.transmission_client.transmission_file_roster_lacks_a_native_id",
                "Transmission file roster lacks a native ID"))
        // Check the actual RPC version before treating zero or an omitted
        // count as unsupported. Transmission 3.00 can report a zero placeholder.
        val count = if (row.has("file-count")) row.exactFileInteger("file-count")?.takeIf { it >= 0 }
            ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_file_count", "Invalid Transmission file count")) else null
        return FileRosterStamp(id, count)
    }

    private suspend fun verifyFileRoster(before: FileRosterStamp, current: FileRosterStamp, observedCount: Int) {
        if (before == current) {
            if (before.count == observedCount.toLong()) return
            if (before.count == null || before.count == 0L) {
                val session = call("session-get",
                    JSONObject().put("fields", JSONArray().put("rpc-version")), mutating = false, searchBounded = true)
                val version = session.exactFileInteger("rpc-version")
                if (version != null && version in 1L..16L) return
            }
        }
        throw IOException(tr("rpc.transmission_client.transmission_file_roster_changed_or_was_incomplete",
            "Transmission file roster changed or was incomplete"))
    }

    override suspend fun add(request: ClientAddRequest) {
        val args = JSONObject().put("paused", !request.startNow)
        when (val source = request.source) {
            is ClientAddSource.TorrentFile -> args.put("metainfo",
                Base64.getEncoder().encodeToString(TorrentMetainfoReader.forNewRemoteAdd(source.bytes)))
            is ClientAddSource.Magnet -> args.put("filename", source.uri)
        }
        request.directory?.let { args.put("download-dir", it) }
        val result = call("torrent-add", args, mutating = true)
        val added = result.has("torrent-added")
        val duplicate = result.has("torrent-duplicate")
        if (added == duplicate) throw ClientWriteUncertainException(tr("rpc.transmission_client.transmission_did_not_identify_the_add_result",
            "Transmission did not identify the Add result"))
        val row = result.optJSONObject(if (added) "torrent-added" else "torrent-duplicate")
        if (!(row?.opt("hashString") as? String).equals(request.source.infoHash, true))
            throw ClientWriteUncertainException(tr("rpc.transmission_client.transmission_replied_with_a_different_or_missing",
                "Transmission replied with a different or missing transfer identity"))
        if (duplicate) throw ClientAlreadyHasException()
    }

    override suspend fun setStarted(hash: String, started: Boolean) {
        call(if (started) "torrent-start" else "torrent-stop", ids(hash), mutating = true)
    }

    override suspend fun remove(hash: String, deleteData: Boolean) = removeChecked(hash, deleteData) {}

    override suspend fun removeJob(hash: String, beforeWrite: () -> Unit) =
        removeChecked(hash, deleteData = false, beforeWrite = beforeWrite)

    private suspend fun removeChecked(hash: String, deleteData: Boolean, beforeWrite: () -> Unit) {
        call("torrent-remove", ids(hash).put("delete-local-data", deleteData), mutating = true, beforeWrite = beforeWrite)
    }

    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) {
        val args = ids(hash)
        fun indices(p: (ClientFilePriority) -> Boolean) =
            JSONArray(priorities.filterValues(p).keys.sorted())
        val wanted = indices { it != ClientFilePriority.SKIP }
        val unwanted = indices { it == ClientFilePriority.SKIP }
        if (wanted.length() > 0) args.put("files-wanted", wanted)
        if (unwanted.length() > 0) args.put("files-unwanted", unwanted)
        indices { it == ClientFilePriority.HIGH }.takeIf { it.length() > 0 }?.let { args.put("priority-high", it) }
        indices { it == ClientFilePriority.LOW }.takeIf { it.length() > 0 }?.let { args.put("priority-low", it) }
        indices { it == ClientFilePriority.NORMAL }.takeIf { it.length() > 0 }?.let { args.put("priority-normal", it) }
        call("torrent-set", args, mutating = true)
    }

    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) {
        call("torrent-set-location", ids(hash)
            .put("location", ClientHashes.requireDirectory(directory)).put("move", moveData), mutating = true)
    }

    override val renamesFiles: Boolean get() = true
    override suspend fun renameProblem(): String? = null

    /** The smaller of the job's folder and the separate incomplete folder, when that one is in use. */
    override suspend fun freeSpaceFor(hash: String): Long? {
        val folder = torrent(hash)?.downloadDirectory ?: return null
        val incomplete = nativeDownloads()?.incompleteDirectory?.takeIf { it.enabled }?.path
        return listOfNotNull(folder, incomplete).distinct().map { path ->
            (call("free-space", JSONObject().put("path", ClientHashes.requireDirectory(path)), mutating = false, exactResponse = true)
                .opt("size-bytes") as? Number)?.toLong()?.takeIf { it >= 0 } ?: return null
        }.min()
    }

    /** The system error `free-space` reports for [path], or null when it answers with a size. */
    private suspend fun pathProblem(path: String): String? = try {
        val size = call("free-space", JSONObject().put("path", ClientHashes.requireDirectory(path)),
            mutating = false, exactResponse = true).opt("size-bytes") as? Number
        if (size == null || size.toLong() < 0) throw IOException(tr("rpc.transmission_client.transmission_did_not_report_this_path",
            "Transmission did not report this path"))
        null
    } catch (missing: ClientNotFoundException) { missing.message.orEmpty() }

    /**
     * Some versions answer for a file, and others report that it is not a folder. That error differs from the one for
     * a name nobody uses in the same folder, whatever language the server reports it in.
     */
    override suspend fun showsOnlyFirst(existing: String, absent: String): Boolean {
        suspend fun shown(path: String): Boolean {
            val problem = pathProblem(path) ?: return true
            val unused = pathProblem(path.substringBeforeLast('/') + "/.chunks-" + java.util.UUID.randomUUID())
                ?: throw IOException(tr("rpc.transmission_client.transmission_did_not_report_this_path",
                    "Transmission did not report this path"))
            return problem != unused
        }
        return shown(existing) && !shown(absent)
    }

    override suspend fun rename(hash: String, change: ClientRename) {
        call("torrent-rename-path", ids(hash).put("path", change.from).put("name", change.name), mutating = true)
    }

    override suspend fun reannounce(hash: String) {
        call("torrent-reannounce", ids(hash), mutating = true)
    }

    override suspend fun recheck(hash: String) {
        call("torrent-verify", ids(hash), mutating = true)
    }

    override suspend fun seedingFacts(hash: String): ClientSeedingFacts? {
        val exact = ClientHashes.requireHash(hash)
        suspend fun row(fields: List<String>): JSONObject? {
            val rows = call("torrent-get", JSONObject().put("fields", JSONArray(fields + "hashString"))
                .put("ids", JSONArray().put(exact)), mutating = false).optJSONArray("torrents")
                ?: throw IOException(tr("rpc.transmission_client.transmission_seeding_facts_unavailable",
                    "Transmission seeding facts unavailable"))
            return exactProtocolRow((0 until rows.length()).map { rows.getJSONObject(it) }, exact) { it.optString("hashString") }
        }
        val r = row(listOf("uploadedEver", "downloadedEver", "secondsSeeding", "status", "leftUntilDone", "isPrivate",
            "metadataPercentComplete")) ?: return null
        // Before metadata Transmission reports isPrivate false and only the magnet's hint trackers.
        val pending = if (r.has("metadataPercentComplete")) exactProgressFraction(r.opt("metadataPercentComplete")) != 1.0 else null
        val private = if (pending == true) null else r.opt("isPrivate") as? Boolean
        // Tracker URLs only for a reported-public transfer, re-checked after the read.
        val trackers = if (private == false) row(listOf("trackers", "isPrivate"))?.let { t ->
            if ((t.opt("isPrivate") as? Boolean) != false) null
            else t.optJSONArray("trackers")?.let { a ->
                (0 until a.length()).mapNotNull { (a.optJSONObject(it)?.opt("announce") as? String)?.takeIf(String::isNotBlank) }
            }
        } else null
        // A private transfer's tracker hosts only, re-checked as still private after the read.
        val privateHosts = if (private == true) row(listOf("trackers", "isPrivate"))?.let { t ->
            if ((t.opt("isPrivate") as? Boolean) != true) null
            else t.optJSONArray("trackers")?.let { a ->
                trackerHostsOnly((0 until a.length()).mapNotNull { a.optJSONObject(it)?.opt("announce") as? String })
            }
        } else null
        fun count(key: String) = if (r.has(key)) r.optLong(key, -1).takeIf { it >= 0 } else null
        return ClientSeedingFacts(exact, count("uploadedEver"), count("downloadedEver"), count("secondsSeeding"),
            seeding = if (r.has("status")) r.optInt("status") == 6 && r.optLong("leftUntilDone", 1) == 0L else null,
            isPrivate = private, publicTrackerUrls = trackers, metadataPending = pending, privateTrackerHosts = privateHosts)
    }

    private fun ids(hash: String) = JSONObject().put("ids", JSONArray().put(ClientHashes.requireHash(hash)))

    /** The own limits of one v1 transfer. [review] is the one being changed: a running one stays readable when its run state moves. */
    override suspend fun transferLimits(hash: String) = transferLimits(hash, null)
    private suspend fun transferLimits(hash: String, review: ClientTransferLimits?): ClientTransferLimits {
        val exact = ClientHashes.requireHash(hash)
        val session = call("session-get", JSONObject().put("fields", JSONArray(listOf("units", "version"))),
            mutating = false, exactResponse = true)
        val version = session.opt("version") as String
        require(version in transferLimitVersions && speedUnit(session) == 1000L)
        val generation = requireNotNull(csrfSession).generation
        val fields = listOf("hashString", "id", "magnetLink", "status", "downloadDir", "addedDate", "totalSize",
            "honorsSessionLimits", "bandwidthPriority", "peer-limit", "pieceCount", "leftUntilDone",
            "sequential_download", "sequential_download_from_piece", "downloadLimit", "downloadLimited", "uploadLimit", "uploadLimited")
        val rows = call("torrent-get", ids(exact).put("fields", JSONArray(fields)), mutating = false,
            exactResponse = true, allowNegotiation = false).getJSONArray("torrents")
        require(rows.length() == 1 && csrfSession?.generation === generation)
        val row = rows.getJSONObject(0)
        fun number(key: String) = requireNotNull(row.exactFileInteger(key))
        require(row.opt("hashString") == exact && number("status") in 0..6 && number("id") > 0 &&
            ReviewedQueueRoster.hasOnlyReportedV1Topic(exact, row.opt("magnetLink") as String))
        val running = review?.running ?: (number("status") != 0L)
        require(running || number("status") == 0L)
        val values = buildMap {
            for (direction in listOf("download", "upload")) {
                val stored = number(direction + "Limit")
                require(stored in 0..Int.MAX_VALUE / 1000L)
                put("stored-$direction", stored * 1000)
                val limited = row.opt(direction + "Limited") as Boolean
                require(!limited || stored > 0)
                put(direction, if (limited) stored * 1000 else 0L)
            }
        }
        return ClientTransferLimits(generation, exact, number("addedDate"), row.opt("downloadDir") as String,
            number("totalSize"), values, number("id"), row.opt("honorsSessionLimits") as Boolean,
            bandwidthPriority = row.exactFileInteger("bandwidthPriority")?.takeIf { it in -1L..1L },
            counts = row.exactFileInteger("peer-limit")?.takeIf { it in 1..ClientNetworkEditor.MAX_PEERS }
                ?.let { mapOf("peers" to it) }.orEmpty(),
            settingsVersion = version, running = running,
            sequentialFlag = (row.opt("sequential_download") as? Boolean)?.takeIf {
                !running && version in sequentialVersions &&
                (row.exactFileInteger("pieceCount") ?: 0L) > 1L &&
                    (row.exactFileInteger("leftUntilDone") ?: 0L) in 1..number("totalSize") &&
                    row.exactFileInteger("sequential_download_from_piece") == 0L
            })
    }

    override suspend fun changeTransferLimit(before: ClientTransferLimits, field: String, target: Long) =
        before.change(field, target, { transferLimits(before.hash, before) }) { dispatch ->
            val args = ids(before.hash)
            if (field == "sequential") args.put("sequential_download", target == 1L)
            else if (field == "session-limits") args.put("honorsSessionLimits", target == 1L)
            else if (field == "bandwidth-priority") args.put("bandwidthPriority", target)
            else if (field == "peers") args.put("peer-limit", target)
            else {
                val direction = field.removePrefix("stored-")
                if (field == direction) args.put(direction + "Limited", target > 0)
                if (field != direction || target > 0) args.put(direction + "Limit", target / 1000)
            }
            call("torrent-set", args, mutating = true, allowNegotiation = false) {
                require(csrfSession?.generation === before.generation)
                dispatch()
            }
        }

    // Transmission's per-torrent uploadLimit is in its speed unit ("units"."speed-bytes",
    // 1000 by default), enabled by uploadLimited.
    override suspend fun uploadCapStepBytes(): Long? {
        val units = call("session-get", JSONObject().put("fields", JSONArray().put("units")), mutating = false)
        return speedUnit(units)
    }

    private fun speedUnit(session: JSONObject): Long? =
        exactWireInteger(session.optJSONObject("units")?.opt("speed-bytes"))
            ?.takeIf { it == 1000L || it == 1024L }

    override suspend fun uploadCapBytesPerSecond(hash: String): Long? {
        val exact = ClientHashes.requireHash(hash)
        val step = uploadCapStepBytes() ?: return null
        val rows = call("torrent-get", JSONObject().put("fields", JSONArray(listOf("hashString", "uploadLimit", "uploadLimited")))
            .put("ids", JSONArray().put(exact)), mutating = false).optJSONArray("torrents") ?: return null
        if (rows.length() != 1) return null
        val r = rows.optJSONObject(0)?.takeIf {
            (it.opt("hashString") as? String).equals(exact, ignoreCase = true)
        } ?: return null
        val limited = r.opt("uploadLimited") as? Boolean ?: return null
        val limit = exactWireInteger(r.opt("uploadLimit"))?.takeIf { it >= 0L } ?: return null
        if (!limited) return 0L
        // Zero here is not proof of an explicitly disabled cap.
        if (limit == 0L || limit > Long.MAX_VALUE / step) return null
        return limit * step
    }

    override suspend fun setUploadCapBytesPerSecond(hash: String, bytesPerSecond: Long) {
        val step = uploadCapStepBytes() ?: throw ClientRefusedException(tr("rpc.transmission_client.transmission_speed_unit_unknown",
            "Transmission speed unit unknown"))
        require(bytesPerSecond > 0 && bytesPerSecond % step == 0L)
        call("torrent-set", ids(hash).put("uploadLimit", bytesPerSecond / step).put("uploadLimited", true), mutating = true)
    }

    private suspend fun get(hashes: List<String>?): List<JSONObject> {
        val args = JSONObject().put("fields", JSONArray(FIELDS))
        hashes?.let { args.put("ids", JSONArray(it)) }
        val rows = call("torrent-get", args, mutating = false).optJSONArray("torrents")
            ?: throw IOException(tr("common.transmission_inventory_was_incomplete", "Transmission inventory was incomplete"))
        if (rows.length() > 50_000) throw IOException(tr("common.transmission_inventory_exceeded_safety_limit",
            "Transmission inventory exceeded safety limit"))
        val list = (0 until rows.length()).map {
            rows.optJSONObject(it) ?: throw IOException(tr("common.invalid_transmission_inventory_row",
                "Invalid Transmission inventory row"))
        }
        val seen = HashSet<String>()
        list.forEach {
            val h = it.optString("hashString").lowercase()
            if (h.length != 40 || !seen.add(h)) throw IOException(tr("rpc.transmission_client.ambiguous_transmission_identities",
                "Ambiguous Transmission identities"))
        }
        return list
    }

    private fun torrentOf(row: JSONObject): ClientTorrent {
        val total = row.optLong("totalSize", -1).takeIf { it >= 0 }
        val left = row.optLong("leftUntilDone", -1).takeIf { it >= 0 }
        val metadataDone = row.optDouble("metadataPercentComplete", 1.0) >= 1.0
        val state = when (exactWireInteger(row.opt("status"))) {
            0L -> ClientRunState.STOPPED
            1L, 2L -> ClientRunState.CHECKING
            3L, 5L -> ClientRunState.QUEUED
            4L -> if (metadataDone) ClientRunState.DOWNLOADING else ClientRunState.METADATA
            6L -> ClientRunState.SEEDING
            else -> ClientRunState.UNKNOWN
        }
        return ClientTorrent(
            hash = row.getString("hashString").lowercase(),
            name = row.optString("name").ifBlank { row.getString("hashString") },
            runState = if (row.optInt("error", 0) == 3 && state != ClientRunState.STOPPED)
                ClientRunState.ERROR else state,
            totalBytes = total?.takeIf { metadataDone },
            completedBytes = if (total != null && left != null && left <= total && metadataDone) total - left else null,
            downloadBytesPerSecond = row.optLong("rateDownload", -1).takeIf { it >= 0 },
            uploadBytesPerSecond = row.optLong("rateUpload", -1).takeIf { it >= 0 },
            downloadDirectory = row.optString("downloadDir").takeIf { it.startsWith("/") },
            stoppedByError = state == ClientRunState.STOPPED && exactWireInteger(row.opt("error")) == 3L
        )
    }

    /**
     * One logical request. Pre-execution 401/409 are answered once each;
     * a mutator's transport failure or unparseable 2xx is uncertain.
     */
    private suspend fun call(
        method: String, args: JSONObject, mutating: Boolean, searchBounded: Boolean = false,
        requireChallenge: Boolean = false, exactResponse: Boolean = false, exactDecimals: Boolean = false,
        allowNegotiation: Boolean = true, beforeWrite: () -> Unit = {}
    ): JSONObject =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("method", method).put("arguments", args)
                .toString().toByteArray(Charsets.UTF_8)
            var answeredAuth = false
            var answeredSession = false
            while (true) {
                coroutineContext.ensureActive()
                if (mutating) RemoteWriteOwnerFence.check()
                val csrf = csrfSession
                beforeWrite()
                val response = try {
                    wire.exchange(TransmissionReadOnlyRpc.Request(endpoint, body,
                        authorization.takeIf { !requireChallenge || answeredAuth }, csrf?.header, searchBounded))
                } catch (e: CancellationException) {
                    throw e
                } catch (limit: FileSearchLimitReached) {
                    if (searchBounded && !mutating) throw limit
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.transmission_client.transmission_reply_lost",
                        "Transmission reply lost"))
                    throw IOException(tr("rpc.transmission_client.transmission_rpc_transport_failed", "Transmission RPC transport failed"))
                } catch (e: Exception) {
                    if (mutating) throw ClientWriteUncertainException(tr("rpc.transmission_client.transmission_reply_lost",
                        "Transmission reply lost"))
                    throw TransportFailure.wrap(tr("rpc.transmission_client.transmission_rpc_transport_failed",
                        "Transmission RPC transport failed"), e)
                }
                when (response.status) {
                    409 -> {
                        if (!allowNegotiation || answeredSession) throw ClientRefusedException(tr("common.transmission_session_negotiation_failed",
                            "Transmission session negotiation failed"))
                        val token = response.header("X-Transmission-Session-Id").singleOrNull()
                        if (token == null || token.length !in 1..256 || token.any { it.code !in 33..126 })
                            throw ClientRefusedException(tr("common.invalid_transmission_session_challenge",
                                "Invalid Transmission session challenge"))
                        csrfSession = RpcSession(token)
                        answeredSession = true
                    }
                    401 -> {
                        if (!allowNegotiation || answeredAuth || auth.username.isEmpty()) throw ClientRefusedException(tr("rpc.transmission_client.transmission_login_refused",
                            "Transmission login refused"))
                        authorization = try {
                            HttpRpcAuthorization.fromChallenge(
                                response.header("WWW-Authenticate"), auth, "POST", endpoint.rawPath)
                        } catch (_: IOException) {
                            throw ClientRefusedException(tr("rpc.transmission_client.transmission_login_refused",
                                "Transmission login refused"))
                        }
                        answeredAuth = true
                    }
                    in 200..299 -> {
                        if (requireChallenge && !answeredAuth)
                            throw ClientRefusedException(tr("rpc.transmission_client.transmission_did_not_authenticate_this_profile",
                                "Transmission did not authenticate this profile"))
                        if (searchBounded && response.body.toByteArray(Charsets.UTF_8).size > TransmissionReadOnlyRpc.MAX_BODY)
                            throw FileSearchLimitReached()
                        val observesSpeedUnits = method == "session-get" && args.optJSONArray("fields")?.opt(0) == "units"
                        val root = try {
                            if (mutating || exactResponse || (method == "torrent-get" && args.has("ids")) ||
                                observesSpeedUnits || exactDecimals)
                                ExactRpcJson.objectBody(response.body, preserveDecimals = observesSpeedUnits || exactDecimals)
                            else JSONObject(response.body)
                        } catch (_: Exception) {
                            if (mutating) throw ClientWriteUncertainException(tr("rpc.transmission_client.invalid_transmission_reply",
                                "Invalid Transmission reply"))
                            throw IOException(tr("common.invalid_transmission_rpc_response", "Invalid Transmission RPC response"))
                        }
                        val result = (root.opt("result") as? String)?.takeIf { it.isNotBlank() }
                        if (result == null) {
                            if (mutating) throw ClientWriteUncertainException(tr("rpc.transmission_client.invalid_transmission_reply",
                                "Invalid Transmission reply"))
                            throw IOException(tr("common.invalid_transmission_rpc_response", "Invalid Transmission RPC response"))
                        }
                        if (result != "success") {
                            // The server parsed and executed the request and
                            // reported a definite refusal (e.g. invalid metainfo).
                            throw if (method == "free-space") ClientNotFoundException(result.take(200))
                                else ClientRefusedException(tr("rpc.transmission_client.transmission_refused_this_request",
                                    "Transmission refused this request"))
                        }
                        return@withContext root.optJSONObject("arguments") ?: JSONObject()
                    }
                    403 -> throw ClientRefusedException(tr("rpc.transmission_client.transmission_denied_this_request",
                        "Transmission denied this request"))
                    else -> {
                        if (mutating && response.status >= 500)
                            throw ClientWriteUncertainException(tr("rpc.transmission_client.transmission_client_returned_an_http_server_error",
                                "Transmission client returned an HTTP server error"))
                        throw ClientRefusedException(tr("rpc.transmission_client.transmission_http",
                            "Transmission HTTP {status}",
                            response.status))
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE") JSONObject()
        }

    companion object {
        const val NON_REMOVAL_ADMISSION_VERSION = "4.1.5 (004527f8d1)"
        private const val BETA_VERSION = "4.1.0-beta.2 (ac5c9e082d)"
        private const val VERSION_405 = TransmissionPieceStates.VERSION
        private const val VERSION_411 = "4.1.1 (56442e2929)"
        private val sequentialVersions = setOf(NON_REMOVAL_ADMISSION_VERSION, VERSION_411)
        val pieceMapVersions = setOf(VERSION_405, BETA_VERSION, VERSION_411, NON_REMOVAL_ADMISSION_VERSION)
        val transferLimitVersions = setOf(NON_REMOVAL_ADMISSION_VERSION, BETA_VERSION, VERSION_405, VERSION_411)
        val admissionVersions = setOf(NON_REMOVAL_ADMISSION_VERSION, VERSION_405, BETA_VERSION, VERSION_411)
        private val FILE_ROSTER_IDENTITY = listOf("hashString", "id", "file-count")
        private val FIELDS = listOf(
            "hashString", "name", "status", "error", "totalSize", "leftUntilDone",
            "metadataPercentComplete", "rateDownload", "rateUpload", "downloadDir"
        )
    }
}

/** One exact `torrent-get` row with `peers`. A missing or malformed list is an error, never zero peers. */
internal fun transmissionPeerDirections(row: JSONObject): io.github.gamesbyian.chunks.model.RemotePeerDirections {
    val peers = row.opt("peers") as? JSONArray ?: throw IOException(tr("rpc.transmission_client.transmission_did_not_report_a_peer_list",
        "Transmission did not report a peer list"))
    if (peers.length() > io.github.gamesbyian.chunks.model.RemotePeerDirections.MAX_PEERS)
        throw IOException(tr("rpc.transmission_client.transmission_reported_too_many_peers", "Transmission reported too many peers"))
    val builder = io.github.gamesbyian.chunks.model.RemotePeerDirections.Builder()
    for (i in 0 until peers.length()) {
        val peer = peers.opt(i) as? JSONObject ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_peer_entry",
            "Invalid Transmission peer entry"))
        builder.peer(incoming = peer.opt("isIncoming") as? Boolean, address = peer.opt("address") as? String)
    }
    return builder.build()
}

/**
 * One exact `torrent-get` row with `trackerStats`. Announce state 3 is announcing now; otherwise a tracker that has
 * announced either succeeded or failed, and one that has not is not contacted yet (a backup tracker included). The
 * announce and scrape addresses in each row are never read. A missing or malformed list is an error, never zero.
 */
internal fun transmissionTrackerStatus(row: JSONObject): io.github.gamesbyian.chunks.model.TrackerFacts {
    val stats = row.opt("trackerStats") as? JSONArray ?: throw IOException(tr("rpc.transmission_client.transmission_did_not_report_tracker_stats",
        "Transmission did not report tracker stats"))
    if (stats.length() > io.github.gamesbyian.chunks.model.RemoteTrackerStatus.MAX_TRACKERS)
        throw IOException(tr("rpc.transmission_client.transmission_reported_too_many_trackers", "Transmission reported too many trackers"))
    val builder = io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Builder()
    for (i in 0 until stats.length()) {
        val stat = stats.opt(i) as? JSONObject ?: throw IOException(tr("rpc.transmission_client.invalid_transmission_tracker_entry",
            "Invalid Transmission tracker entry"))
        val state = (stat.opt("announceState") as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt()
        val announced = stat.opt("hasAnnounced") as? Boolean
        val succeeded = stat.opt("lastAnnounceSucceeded") as? Boolean
        if (state == null || state !in 0..3 || announced == null || succeeded == null)
            throw IOException(tr("rpc.transmission_client.invalid_transmission_tracker_entry", "Invalid Transmission tracker entry"))
        builder.tracker(when {
            state == 3 -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.UPDATING
            !announced -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.NOT_CONTACTED
            succeeded -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.WORKING
            else -> io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome.FAILING
        })
    }
    return builder.build()
}

/** Transmission's `peersFrom` counts each connected peer once. BiglyBT's plugin sends the same reply without any origin. */
internal fun transmissionPeerOrigins(row: JSONObject): io.github.gamesbyian.chunks.model.PeerOrigins {
    val from = row.optJSONObject("peersFrom")
    val found = io.github.gamesbyian.chunks.model.PeerOrigins.transmissionKeys.mapNotNull { (key, origin) ->
        from?.exactFileInteger(key)?.takeIf { it in 0..io.github.gamesbyian.chunks.model.PeerOrigins.MAX_PEERS }?.let { origin to it.toInt() }
    }.toMap()
    return io.github.gamesbyian.chunks.model.PeerOrigins(found.takeIf { it.isNotEmpty() },
        verifiedBytes = row.exactFileInteger("haveValid")?.takeIf { it >= 0 },
        uncheckedBytes = row.exactFileInteger("haveUnchecked")?.takeIf { it >= 0 })
}
