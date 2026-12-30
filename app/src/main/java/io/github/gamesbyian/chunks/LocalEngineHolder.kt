package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.engine.recordedFlag
import io.github.gamesbyian.chunks.engine.deviceCommand
import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalAnnouncePolicy
import io.github.gamesbyian.chunks.engine.LocalPeerTuning
import io.github.gamesbyian.chunks.engine.LocalSeedRotation
import io.github.gamesbyian.chunks.engine.LocalPeerTransports
import io.github.gamesbyian.chunks.engine.LocalHandshake
import io.github.gamesbyian.chunks.engine.LocalWebSeedLimit
import io.github.gamesbyian.chunks.engine.LocalDiskIoMode
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalPeerProxy
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalQueuePolicy
import io.github.gamesbyian.chunks.engine.LocalSlot
import io.github.gamesbyian.chunks.engine.LocalRequiredRoute
import io.github.gamesbyian.chunks.engine.LocalRestoreDiscovery
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File
import java.time.Instant

/** Owns the process's native engine and its persisted startup settings. */
internal object LocalEngineHolder {
    @Volatile private var engine: LocalTorrentEngine? = null
    private val speedEnforcement = LocalSpeedCalendarEnforcement()

    /** The running engine, if the user has added anything; never starts networking. */
    fun current(): LocalTorrentEngine? = engine

    /**
     * Starts the engine (and its listening socket) on first explicit use, or to
     * restore transfers saved earlier. Restored transfers always come back stopped.
     */
    @Synchronized
    fun get(context: Context, requireSpeedReadback: Boolean = false): LocalTorrentEngine {
        engine?.let {
            if (requireSpeedReadback) check(refreshSpeedCalendar(context)) {
                "The running engine's speed limits could not be verified"
            }
            return it
        }
        val savedCalendar = checkNotNull(LocalSpeedCalendarStore.shared(context).read()) { "Local speed calendar is unreadable" }
        val startupLimits = checkNotNull(effectiveSpeed(context, savedCalendar, rateLimitsPreferred(context), Instant.now())) {
            "Local limits by network are unreadable"
        }
        // The upstream portable backend avoids the reproduced Android 15 FUSE
        // NodeTracker abort during memory-mapped writes. Paths and file policy stay unchanged.
        // F13.01: a saved peer proxy is part of the start settings, so the session never runs direct first.
        val savedProxy = LocalPeerProxySettings.startProxy(LocalPeerProxyStore(context))
        // O074: a saved VPN requirement is part of the start settings too, bound or held before anything connects.
        val route = LocalVpnRequiredSettings.startRoute(LocalVpnRequiredStore(context)) {
            LocalVpnRouteSource.read(context.applicationContext)
        }
        // The two are never saved together; if both somehow are, hold (nothing connects) rather than combine them.
        val proxy = savedProxy.takeIf { route == null }
        val listenPort = checkNotNull(LocalPeerListenPortStore(context).read()) { "Local listening port is unreadable" }
        val policy = savedAnnouncePolicy(context)
        val tuning = savedPeerTuning(context)
        val queuePolicy = savedQueuePolicy(context)
        val webLimit = savedWebSeedLimit(context)
        val sslStore = LocalSslCredentialStore.open(context.applicationContext)
        val candidate = LocalTorrentEngine(
            LocalEngineConfig(
                stateDirectory = stateDirectory(context),
                fileRenameRoots = { LocalDownloadPlaces.fileRenameRoots(context.applicationContext) },
                diskIoMode = LocalDiskIoMode.POSIX,
                peerProxy = proxy,
                requiredRoute = if (route != null && savedProxy != null) LocalRequiredRoute.HELD else route,
                listenInterfaces = LocalPeerListenPortStore.interfaces(listenPort),
                allowListenPortFallback = listenPort == 0,
                startHold = { localConditionStartHold(context.applicationContext) },
                // O224: in force from the first native setting, before any handshake or announce.
                anonymousMode = anonymousModePreferred(context),
                announcePolicy = policy,
                transports = savedTransports(context),
                blockPeerExchange = blockExchange(context),
                peerTuning = tuning,
                queuePolicy = queuePolicy,
                countSlowTransfers = countsSlow(context),
                webSeedLimit = webLimit,
                // O223: SSL listening from the start only when a certificate is stored; the engine asks for
                // each one when an SSL torrent needs it.
                sslListen = sslStore.any(),
                sslCredentials = { key -> sslStore.read(key) }
            )
        )
        val verified = LocalEngineStartupSettings.open(
            candidate = candidate,
            savedDht = dhtPreferred(context) && proxy == null,
            savedLimits = startupLimits,
            start = { live ->
                live.start()
                check(live.webSeedLimit() == webLimit) { "Web seed connection limit could not be verified" }
                check(live.announcePolicy() == policy) { "Tracker policy could not be verified" }
                val preferences = prefs(context)
                live.restoreQueueLimits(LocalSlot.entries.filter { preferences.contains(it.key) }
                    .associateWith { preferences.getInt(it.key, Int.MIN_VALUE) })
            },
            setDht = { running, desired -> running.setDhtEnabled(desired) },
            setLimits = { running, desired -> running.setRateLimits(desired) },
            close = { it.close() }
        )
        // F13.09, F04.12 and F04.11: the person's allow overrides, chosen blocklist and exact-address blocks are in
        // place before any transfer can run.
        try { LocalPeerOverrides.apply(verified, LocalPeerAllowStore(context)) }
        catch (_: Exception) {}
        // F05.09: only a connection preset the engine already read back once is applied again.
        try { LocalConnectionTuning.apply(verified, LocalConnectionPresetStore(context)) }
        catch (_: Exception) {}
        try { LocalPeerBlocklists.apply(verified, LocalBlocklistStore(context)) }
        catch (_: Exception) {}
        try { LocalPeerBlocks.apply(verified, LocalPeerBlockStore(context), System.currentTimeMillis()) }
        catch (_: Exception) {}
        // Never expose a partially started engine as the live singleton.
        speedEnforcement.confirm(startupLimits)
        engine = verified
        startRouteMonitor(context)
        return verified
    }

    private fun prefs(context: Context) = context.getSharedPreferences("local-engine", Context.MODE_PRIVATE)
    fun dhtPreferred(context: Context) = prefs(context).getBoolean("dht", false)

    private fun savedPeerTuning(context: Context) = with(prefs(context)) {
        val defaults = LocalPeerTuning()
        LocalPeerTuning(getInt("peer-attempts", defaults.attempts),
            getInt("peer-connect-timeout", defaults.connectSeconds),
            getInt("peer-idle-timeout", defaults.idleSeconds),
            getBoolean("peer-balance", defaults.balance),
            getBoolean("peer-partial-first", defaults.partialFirst),
            getBoolean("peer-rate-slots", defaults.rateBased),
            LocalSeedRotation.from(getInt("peer-seed-rotation", defaults.rotation.code)),
            getBoolean("peer-strict-end-game", defaults.strictEndGame),
            getBoolean("peer-piece-grouping", defaults.groupPieces),
            getInt("peer-request-window", defaults.queueSeconds),
            getInt("peer-whole-window", defaults.wholeSeconds),
            getInt("peer-list-running", defaults.knownPeers),
            getInt("peer-list-paused", defaults.pausedPeers),
            getInt("peer-max_allowed_in_request_queue", defaults.incomingRequests),
            getInt("peer-max_out_request_queue", defaults.outgoingRequests),
            getInt("peer-piece_timeout", defaults.pieceSeconds),
            getInt("peer-request_timeout", defaults.requestSeconds),
            getInt("peer-handshake_timeout", defaults.handshakeSeconds),
            getInt("peer-inactivity_timeout", defaults.inactiveSeconds),
            getInt("peer-unchoke_interval", defaults.unchokeSeconds),
            getInt("peer-optimistic_unchoke_interval", defaults.optimisticSeconds),
            getInt("peer-minimumKiB", defaults.minimumKiB),
            getInt("peer-maximumKiB", defaults.maximumKiB),
            getInt("peer-bufferFactor", defaults.bufferFactor),
            getInt("peer-reconnectSeconds", defaults.reconnectSeconds),
            getInt("peer-failureLimit", defaults.failureLimit),
            getInt("peer-portFirst", defaults.portFirst),
            getInt("peer-portLast", defaults.portLast),
            getInt("peer-dscp", defaults.dscp),
            getInt("peer-dhtBytes", defaults.dhtBytes),
            getBoolean("peer-countOverhead", defaults.countOverhead),
            getBoolean("peer-limitLan", defaults.limitLan))
    }

    @Synchronized
    fun peerTuningReview(context: Context) =
        PeerTuningReview(savedPeerTuning(context), engine, engine?.peerTuning())

    @Synchronized
    fun savePeerTuning(context: Context, before: PeerTuningReview, target: LocalPeerTuning): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { savePeerTuningNow(context, before, target) }

    private fun savePeerTuningNow(context: Context, before: PeerTuningReview, target: LocalPeerTuning): Boolean {
        if (before != peerTuningReview(context) || before.saved == target ||
            before.engine != null && before.running == null) return false
        fun save(value: LocalPeerTuning) = prefs(context).edit()
            .putInt("peer-attempts", value.attempts)
            .putInt("peer-connect-timeout", value.connectSeconds)
            .putInt("peer-idle-timeout", value.idleSeconds)
            .putBoolean("peer-balance", value.balance)
            .putBoolean("peer-partial-first", value.partialFirst)
            .putBoolean("peer-rate-slots", value.rateBased)
            .putInt("peer-seed-rotation", value.rotation.code)
            .putBoolean("peer-strict-end-game", value.strictEndGame)
            .putBoolean("peer-piece-grouping", value.groupPieces)
            .putInt("peer-request-window", value.queueSeconds)
            .putInt("peer-whole-window", value.wholeSeconds)
            .putInt("peer-list-running", value.knownPeers)
            .putInt("peer-list-paused", value.pausedPeers)
            .putInt("peer-max_allowed_in_request_queue", value.incomingRequests)
            .putInt("peer-max_out_request_queue", value.outgoingRequests)
            .putInt("peer-piece_timeout", value.pieceSeconds)
            .putInt("peer-request_timeout", value.requestSeconds)
            .putInt("peer-handshake_timeout", value.handshakeSeconds)
            .putInt("peer-inactivity_timeout", value.inactiveSeconds)
            .putInt("peer-unchoke_interval", value.unchokeSeconds)
            .putInt("peer-optimistic_unchoke_interval", value.optimisticSeconds)
            .putInt("peer-minimumKiB", value.minimumKiB)
            .putInt("peer-maximumKiB", value.maximumKiB)
            .putInt("peer-bufferFactor", value.bufferFactor)
            .putInt("peer-reconnectSeconds", value.reconnectSeconds)
            .putInt("peer-failureLimit", value.failureLimit)
            .putInt("peer-portFirst", value.portFirst)
            .putInt("peer-portLast", value.portLast)
            .putInt("peer-dscp", value.dscp)
            .putInt("peer-dhtBytes", value.dhtBytes)
            .putBoolean("peer-countOverhead", value.countOverhead)
            .putBoolean("peer-limitLan", value.limitLan).commit()
        if (runCatching { save(target) }.getOrDefault(false)) return true
        save(before.saved)
        return false
    }

    private fun savedQueuePolicy(context: Context) = with(prefs(context)) {
        val defaults = LocalQueuePolicy()
        LocalQueuePolicy(getBoolean("queue-prefer-seeds", defaults.preferSeeds),
            getInt("queue-inactive-down", defaults.downloadBytes),
            getInt("queue-inactive-up", defaults.uploadBytes),
            getInt("queue-inactive-delay", defaults.delaySeconds),
            getInt("queue-manage-interval", defaults.intervalSeconds),
            getInt("checking-blocks", defaults.checkingBlocks))
    }

    /** Saved slot counts; a missing one leaves libtorrent's own default. */
    @Synchronized
    fun savedQueueSlots(context: Context): Map<LocalSlot, Int> = prefs(context).let { saved ->
        LocalSlot.entries.filter { saved.contains(it.key) }.associateWith { saved.getInt(it.key, 0) }
    }

    /** For the next engine start only: changing a running queue stays with its own reviewed control. */
    @Synchronized
    fun saveQueueSlots(context: Context, reviewed: Map<LocalSlot, Int>, target: Map<LocalSlot, Int>): Boolean =
        deviceCommand(TransferActionKind.CLIENT_QUEUE, ::recordedFlag) { saveQueueSlotsNow(context, reviewed, target) }

    private fun saveQueueSlotsNow(context: Context, reviewed: Map<LocalSlot, Int>, target: Map<LocalSlot, Int>): Boolean {
        if (savedQueueSlots(context) != reviewed || target.any { (slot, count) -> !slot.accepts(count) }) return false
        fun save(counts: Map<LocalSlot, Int>) = prefs(context).edit().also { edit ->
            LocalSlot.entries.forEach { slot -> counts[slot]?.let { edit.putInt(slot.key, it) } ?: edit.remove(slot.key) }
        }.commit()
        if (runCatching { save(target) }.getOrDefault(false)) return true
        // Android keeps a value in memory even when it could not be written to disk.
        runCatching { save(reviewed) }
        return false
    }

    @Synchronized
    fun queuePolicyReview(context: Context) =
        QueuePolicyReview(savedQueuePolicy(context), countsSlow(context), engine, engine?.queuePolicy())

    @Synchronized
    fun saveQueuePolicy(context: Context, before: QueuePolicyReview, target: LocalQueuePolicy): Boolean =
        deviceCommand(TransferActionKind.CLIENT_QUEUE, ::recordedFlag) { saveQueuePolicyNow(context, before, target) }

    private fun saveQueuePolicyNow(context: Context, before: QueuePolicyReview, target: LocalQueuePolicy): Boolean {
        if (!LocalPayloadAccess.available(context) || before != queuePolicyReview(context) ||
            before.engine != null && before.running == null || before.saved == target) return false
        fun save(policy: LocalQueuePolicy) = prefs(context).edit()
            .putBoolean("queue-prefer-seeds", policy.preferSeeds)
            .putInt("queue-inactive-down", policy.downloadBytes)
            .putInt("queue-inactive-up", policy.uploadBytes)
            .putInt("queue-inactive-delay", policy.delaySeconds)
            .putInt("queue-manage-interval", policy.intervalSeconds)
            .putInt("checking-blocks", policy.checkingBlocks).commit()
        if (runCatching { save(target) }.getOrDefault(false)) return true
        save(before.saved)
        return false
    }

    private const val COUNT_SLOW = "queue-count-slow"
    private fun countsSlow(context: Context) = prefs(context).getBoolean(COUNT_SLOW, false)

    @Synchronized
    fun slowQueueReview(context: Context) = SlowQueueReview(countsSlow(context), engine)

    @Synchronized
    fun changeSlowQueue(context: Context, before: SlowQueueReview): Boolean =
        deviceCommand(TransferActionKind.CLIENT_QUEUE, ::recordedFlag) { changeSlowQueueNow(context, before) }

    private fun changeSlowQueueNow(context: Context, before: SlowQueueReview): Boolean {
        if (!LocalPayloadAccess.available(context) || slowQueueReview(context) != before) return false
        fun save(count: Boolean) = prefs(context).edit().putBoolean(COUNT_SLOW, count).commit()
        if (runCatching { save(!before.count) }.getOrDefault(false)) return true
        save(before.count)
        return false
    }

    private const val BLOCK_EXCHANGE = "block-peer-exchange"
    private fun blockExchange(context: Context) = prefs(context).getBoolean(BLOCK_EXCHANGE, false)

    @Synchronized
    fun exchangeReview(context: Context) = PeerExchangeReview(blockExchange(context), engine, engine?.blocksPeerExchange)

    @Synchronized
    fun changeExchange(context: Context, before: PeerExchangeReview): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { changeExchangeNow(context, before) }

    private fun changeExchangeNow(context: Context, before: PeerExchangeReview): Boolean {
        if (exchangeReview(context) != before) return false
        fun save(block: Boolean) = prefs(context).edit().putBoolean(BLOCK_EXCHANGE, block).commit()
        if (runCatching { save(!before.blocked) }.getOrDefault(false)) return true
        save(before.blocked)
        return false
    }

    private const val PEER_TRANSPORTS = "peer-transports-v1"

    private const val PEER_HANDSHAKE = "peer-handshake-mode"

    private fun savedTransports(context: Context) = with(prefs(context)) {
        val mode = LocalHandshake.valueOf(requireNotNull(getString(PEER_HANDSHAKE, LocalHandshake.ALLOW.name)))
        LocalPeerTransports.saved(getInt(PEER_TRANSPORTS, LocalPeerTransports().bits)).copy(handshake = mode)
    }

    @Synchronized
    fun transportReview(context: Context) = LocalTransportReview(savedTransports(context), engine, engine?.transportStatus())

    @Synchronized
    fun saveTransports(context: Context, before: LocalTransportReview, target: LocalPeerTransports): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { saveTransportsNow(context, before, target) }

    private fun saveTransportsNow(context: Context, before: LocalTransportReview, target: LocalPeerTransports): Boolean {
        if (!before.editable || target == before.saved || target.bits !in 4..15 ||
            transportReview(context) != before) return false
        val store = prefs(context)
        fun persist(value: LocalPeerTransports) = store.edit().putInt(PEER_TRANSPORTS, value.bits)
            .putString(PEER_HANDSHAKE, value.handshake.name).commit()
        if (runCatching { persist(target) }.getOrDefault(false)) return true
        persist(before.saved)
        return false
    }

    private const val WEB_SEED_LIMIT = "web-seed-connections-per-transfer"

    private fun savedWebSeedLimit(context: Context) =
        prefs(context).getInt(WEB_SEED_LIMIT, LocalWebSeedLimit.DEFAULT).also { require(it in LocalWebSeedLimit.range) }

    @Synchronized
    fun webSeedReview(context: Context): WebSeedLimitReview {
        val running = engine
        return WebSeedLimitReview(savedWebSeedLimit(context), running, running?.webSeedLimit())
    }

    @Synchronized
    fun changeWebSeedLimit(context: Context, reviewed: WebSeedLimitReview, limit: Int): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { changeWebSeedLimitNow(context, reviewed, limit) }

    private fun changeWebSeedLimitNow(context: Context, reviewed: WebSeedLimitReview, limit: Int): Boolean {
        if (limit !in LocalWebSeedLimit.range || limit == reviewed.saved || !reviewed.editable ||
            webSeedReview(context) != reviewed) return false
        val running = engine
        val store = prefs(context)
        var applied = false
        try {
            if (running != null && !running.setWebSeedLimit(limit)) return false
            applied = store.edit().putInt(WEB_SEED_LIMIT, limit).commit()
            return applied
        } finally {
            if (!applied) {
                // A failed disk commit can still update Android's in-memory preference.
                try { store.edit().putInt(WEB_SEED_LIMIT, reviewed.saved).commit() }
                finally { running?.setWebSeedLimit(reviewed.saved) }
            }
        }
    }

    private const val ANNOUNCE_POLICY = "tracker-announce-policy"

    private const val DHT_BOOTSTRAP = "tracker-dht-bootstrap-v1"

    private fun savedAnnouncePolicy(context: Context) = with(prefs(context)) {
        LocalAnnouncePolicy.decode(getInt(ANNOUNCE_POLICY, LocalAnnouncePolicy().bits))
            .copy(bootstrap = getString(DHT_BOOTSTRAP, "").orEmpty())
    }

    @Synchronized
    fun trackerPolicy(context: Context): LocalTrackerReview {
        val running = engine
        return LocalTrackerReview(savedAnnouncePolicy(context), running != null, running?.announcePolicy())
    }

    @Synchronized
    fun changeTrackerPolicy(context: Context, reviewed: LocalTrackerReview, target: LocalAnnouncePolicy): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { changeTrackerPolicyNow(context, reviewed, target) }

    private fun changeTrackerPolicyNow(context: Context, reviewed: LocalTrackerReview, target: LocalAnnouncePolicy): Boolean {
        if (trackerPolicy(context) != reviewed || !reviewed.editable || target == reviewed.saved) return false
        val running = engine
        val effective = reviewed.effective
        if (running != null && effective == null) return false
        val live = target.copy(bootstrap = effective?.bootstrap.orEmpty())
        if (running != null && live != effective && !running.setAnnouncePolicy(live)) {
            running.setAnnouncePolicy(requireNotNull(effective))
            return false
        }
        val store = prefs(context)
        fun persist(policy: LocalAnnouncePolicy) = store.edit().putInt(ANNOUNCE_POLICY, policy.bits)
            .putString(DHT_BOOTSTRAP, policy.bootstrap).commit()
        if (runCatching { persist(target) }.getOrDefault(false)) return true
        // A failed Android commit may already have updated the process-local preference.
        if (running != null && live != effective) running.setAnnouncePolicy(requireNotNull(effective))
        persist(reviewed.saved)
        return false
    }

    /** O224: the saved anonymous-mode choice; off by default. */
    fun anonymousModePreferred(context: Context) = prefs(context).getBoolean("anonymous-mode", false)

    /**
     * O224: a running engine must read the requested value back before it is saved; with no engine
     * the choice is only saved, for the next start. If saving fails after the engine changed, the
     * engine is set back to the saved value, so the two never silently disagree.
     */
    @Synchronized
    fun setAnonymousModePreferred(context: Context, enabled: Boolean): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { setAnonymousModePreferredNow(context, enabled) }

    private fun setAnonymousModePreferredNow(context: Context, enabled: Boolean): Boolean {
        val running = engine
        val previous = anonymousModePreferred(context)
        if (running != null && !running.setAnonymousMode(enabled)) {
            runCatching { running.setAnonymousMode(previous) }
            return false
        }
        if (prefs(context).edit().putBoolean("anonymous-mode", enabled).commit()) return true
        if (running != null) runCatching { running.setAnonymousMode(previous) }
        return false
    }

    /**
     * No optimistic DHT setting: do not claim/persist a change that the running
     * engine could not read back. A commit failure is also unconfirmed.
     * This never starts an engine merely to toggle a future preference.
     */
    @Synchronized
    fun setDhtPreferred(context: Context, enabled: Boolean): Boolean =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recordedFlag) { setDhtPreferredNow(context, enabled) }

    private fun setDhtPreferredNow(context: Context, enabled: Boolean): Boolean {
        // F13.01: DHT cannot go through the peer proxy, so it cannot be turned on while one is saved.
        if (enabled && peerProxySaved(context)) return false
        val running = engine
        return saveAfterLocalReadback(
            requested = enabled,
            applyToRunningEngine = running?.let { live -> { requested -> live.setDhtEnabled(requested) } },
            savePreference = { prefs(context).edit().putBoolean("dht", enabled).commit() }
        )
    }

    @Synchronized
    fun setQueueLimit(context: Context, live: LocalTorrentEngine, reviewed: LocalQueueActivity,
        field: LocalSlot, count: Int): Boolean =
        deviceCommand(TransferActionKind.CLIENT_QUEUE, ::recordedFlag) { setQueueLimitNow(context, live, reviewed, field, count) }

    private fun setQueueLimitNow(context: Context, live: LocalTorrentEngine, reviewed: LocalQueueActivity,
        field: LocalSlot, count: Int): Boolean {
        if (reviewed.jobs.any { it.managed } && (engine !== live || !live.capacityStartAllowed() ||
                !LocalPayloadAccess.available(context) || !verifySpeedForStart(context, live))) return false
        if (engine !== live || !live.setQueueLimit(reviewed, field, count)) return false
        check(prefs(context).edit().putInt(field.key, count).commit()) {
            "Native limit changed but persistence could not be confirmed"
        }
        return true
    }

    fun rateLimitsPreferred(context: Context) = prefs(context).let {
        LocalRateLimits(it.getInt("download-limit", 0).coerceAtLeast(0), it.getInt("upload-limit", 0).coerceAtLeast(0))
    }

    /**
     * Save a future-start preference only if no engine exists; otherwise demand
     * an exact native readback before the durable commit. Failed/uncertain
     * application must not overwrite the previous saved speed limits.
     */
    @Synchronized
    fun setRateLimitsPreferred(context: Context, limits: LocalRateLimits): Boolean =
        deviceCommand(TransferActionKind.CLIENT_SPEED, ::recordedFlag) { setRateLimitsPreferredNow(context, limits) }

    private fun setRateLimitsPreferredNow(context: Context, limits: LocalRateLimits): Boolean {
        val calendar = LocalSpeedCalendarStore.shared(context).read() ?: return false
        val desired = effectiveSpeed(context, calendar, limits, Instant.now()) ?: return false
        val running = engine
        return saveAfterLocalReadback(
            requested = desired,
            applyToRunningEngine = running?.let { live ->
                { requested -> speedEnforcement.applyReviewed(requested, live::setRateLimits) }
            },
            savePreference = {
                prefs(context).edit()
                    .putInt("download-limit", limits.downloadBytesPerSecond)
                    .putInt("upload-limit", limits.uploadBytesPerSecond)
                    .commit()
            }
        )
    }

    @Synchronized
    fun refreshSpeedCalendar(context: Context, now: Instant = Instant.now()): Boolean {
        val live = engine ?: return true
        val store = LocalSpeedCalendarStore.shared(context)
        val state = store.read() ?: return false
        if (state.overrideWindow?.let { now >= it.end } == true) store.save(state.copy(overrideWindow = null))
        val desired = effectiveSpeed(context, state, rateLimitsPreferred(context), now) ?: return false
        return speedEnforcement.reconcile(desired, read = live::rateLimits, apply = live::setRateLimits)
    }

    @Synchronized
    fun verifySpeedForStart(context: Context, live: LocalTorrentEngine): Boolean =
        engine === live && try { refreshSpeedCalendar(context) } catch (_: Exception) { false }

    /** One sample for both settings panels. The displayed network is also the one used to lower the cap. */
    @Synchronized
    fun readSpeedStatus(context: Context, showNetwork: Boolean = false): LocalSpeedStatus {
        val now = Instant.now()
        val calendar = LocalSpeedCalendarStore.shared(context).read()
        val limits = LocalNetworkSpeedLimitStore(context).read()
        val networks = if (showNetwork || (calendar != null && limits?.caps?.isNotEmpty() == true))
            LocalNetworkKind.observe(context) else null
        val expected = calendar?.let {
            effectiveSpeed(context, it, rateLimitsPreferred(context), now, limits) { networks }
        }
        val live = engine
        return LocalSpeedStatus(calendar, limits, networks, now, expected, live != null,
            live?.let { runCatching { it.rateLimits() }.getOrNull() })
    }

    @Synchronized
    fun saveSpeedCalendar(context: Context, expected: LocalSpeedCalendarState?, proposed: LocalSpeedCalendarState): Boolean =
        deviceCommand(TransferActionKind.CLIENT_SCHEDULE, ::recordedFlag) { saveSpeedCalendarNow(context, expected, proposed) }

    private fun saveSpeedCalendarNow(context: Context, expected: LocalSpeedCalendarState?, proposed: LocalSpeedCalendarState): Boolean {
        val store = LocalSpeedCalendarStore.shared(context)
        if (store.read() != expected || (expected == null && proposed.calendar != null)) return false
        val now = Instant.now()
        if (proposed.overrideWindow != null && (proposed.calendar != expected?.calendar ||
                proposed.calendar?.windowAt(now) != proposed.overrideWindow)) return false
        val desired = effectiveSpeed(context, proposed, rateLimitsPreferred(context), now) ?: return false
        val live = engine
        if (live != null && !speedEnforcement.reconcile(desired, explicit = true,
                read = live::rateLimits, apply = live::setRateLimits)) return false
        return store.save(proposed)
    }

    /** The one limit the engine should have now: normal or calendar, lowered for the current network. */
    private fun effectiveSpeed(context: Context, calendar: LocalSpeedCalendarState, normal: LocalRateLimits, now: Instant,
        network: LocalNetworkSpeedLimits? = LocalNetworkSpeedLimitStore(context).read(),
        observeNetwork: () -> Set<LocalNetworkKind>? = { LocalNetworkKind.observe(context) }): LocalRateLimits? =
        network?.cap(calendar.effective(normal, now), observeNetwork)

    /** As with the calendar: a running engine confirms the new effective limit before anything is saved. */
    @Synchronized
    fun saveNetworkSpeed(context: Context, expected: LocalNetworkSpeedLimits?, proposed: LocalNetworkSpeedLimits): Boolean =
        deviceCommand(TransferActionKind.CLIENT_SPEED, ::recordedFlag) { saveNetworkSpeedNow(context, expected, proposed) }

    private fun saveNetworkSpeedNow(context: Context, expected: LocalNetworkSpeedLimits?, proposed: LocalNetworkSpeedLimits): Boolean {
        val store = LocalNetworkSpeedLimitStore(context)
        if (store.read() != expected || (expected == null && proposed.caps.isNotEmpty())) return false
        val calendar = LocalSpeedCalendarStore.shared(context).read() ?: return false
        val desired = effectiveSpeed(context, calendar, rateLimitsPreferred(context), Instant.now(), proposed) ?: return false
        val live = engine
        if (live != null && !speedEnforcement.reconcile(desired, explicit = true,
                read = live::rateLimits, apply = live::setRateLimits)) return false
        return store.save(proposed)
    }

    @Volatile private var routeMonitor: LocalVpnRouteMonitor? = null

    /** O074: follows Android's default network for the life of the process once an engine exists. */
    private fun startRouteMonitor(context: Context) {
        if (routeMonitor != null) return
        val app = context.applicationContext
        routeMonitor = LocalVpnRouteMonitor(app) { observed -> followVpnRoute(app, observed) }
            .also { if (it.start()) it.refresh() }
    }

    @Synchronized
    private fun followVpnRoute(context: Context, observed: LocalRequiredRoute) {
        LocalVpnRequiredSettings.follow(engine?.requiredRouteAccess(), LocalVpnRequiredStore(context), observed)
    }

    fun vpnRequiredSaved(context: Context) = runCatching { LocalVpnRequiredStore(context).read() != false }.getOrDefault(true)

    /** O074: saved first; a running engine is bound to the VPN observed now, or held. */
    @Synchronized
    fun requireVpn(context: Context): LocalVpnRequiredSettings.Result =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::vpnRecorded) { requireVpnNow(context) }

    private fun vpnRecorded(result: LocalVpnRequiredSettings.Result) =
        if (result is LocalVpnRequiredSettings.Result.Applied) TransferActionResult.VERIFIED else TransferActionResult.UNCERTAIN

    private fun requireVpnNow(context: Context): LocalVpnRequiredSettings.Result {
        val live = engine
        val result = LocalVpnRequiredSettings.require(live?.requiredRouteAccess(), LocalVpnRequiredStore(context),
            proxySaved = live?.peerProxy() != null || peerProxySaved(context),
            observed = LocalVpnRouteSource.read(context.applicationContext))
        if (engine != null) startRouteMonitor(context)
        return result
    }

    @Synchronized
    fun stopRequiringVpn(context: Context) = deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::vpnRecorded) {
        LocalVpnRequiredSettings.stop(engine?.requiredRouteAccess(), LocalVpnRequiredStore(context))
    }

    fun peerProxySaved(context: Context) = runCatching { LocalPeerProxyStore(context).read() != null }.getOrDefault(true)

    /** F13.01: refused while DHT is preferred; applied to a running engine with readback before it is saved. */
    @Synchronized
    fun usePeerProxy(context: Context, proxy: LocalPeerProxy) = if (vpnRequiredSaved(context))
        LocalPeerProxySettings.Result.Refused("Stop requiring a VPN first: VPN required and a peer proxy are not combined.")
    else deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::proxyRecorded) {
        LocalPeerProxySettings.use(
            engine?.peerProxyAccess(), LocalPeerProxyStore(context), proxy, dhtOn = dhtPreferred(context))
    }

    private fun proxyRecorded(result: LocalPeerProxySettings.Result) =
        if (result is LocalPeerProxySettings.Result.Applied) TransferActionResult.VERIFIED else TransferActionResult.UNCERTAIN

    @Synchronized
    fun stopPeerProxy(context: Context) = deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::proxyRecorded) {
        LocalPeerProxySettings.stop(engine?.peerProxyAccess(), LocalPeerProxyStore(context))
    }

    /** Start only if an earlier session left transfers to restore. */
    @Synchronized
    fun restoreIfSaved(context: Context): LocalTorrentEngine? = engine
        ?: if (LocalRestoreDiscovery.shouldAttemptRestore(stateDirectory(context))) get(context) else null

    private fun stateDirectory(context: Context) = File(context.filesDir, "local-engine")
}
