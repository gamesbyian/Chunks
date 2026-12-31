package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalAnnouncePolicy
import io.github.gamesbyian.chunks.engine.LocalHandshake
import io.github.gamesbyian.chunks.engine.LocalPeerTransports
import io.github.gamesbyian.chunks.engine.LocalPeerTuning
import io.github.gamesbyian.chunks.engine.LocalQueuePolicy
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalSlot
import io.github.gamesbyian.chunks.engine.LocalSeedRotation
import io.github.gamesbyian.chunks.engine.LocalWebSeedLimit
import io.github.gamesbyian.chunks.media.ChunksMedia
import io.github.gamesbyian.chunks.media.MediaPrivacySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The one text form of a value. [read] accepts exactly what [write] produces for a value in range.
 * [form] says that in words, for the settings kit an assistant reads. It is reference text, never shown in the app.
 */
internal class PreferenceCodec<V : Any>(val form: String, val write: (V) -> String, private val parse: (String) -> V?) {
    fun read(text: String): V? = try { parse(text)?.takeIf { write(it) == text } } catch (_: IllegalArgumentException) { null }

    companion object {
        val switch = PreferenceCodec<Boolean>("`on` or `off`", { if (it) "on" else "off" }, { text -> when (text) { "on" -> true; "off" -> false; else -> null } })
        fun number(range: IntRange) = PreferenceCodec<Int>("whole number ${range.first} to ${range.last}", { it.toString() }, { text -> text.toIntOrNull()?.takeIf { it in range } })
        fun <E : Any> choice(values: List<E>, name: (E) -> String) =
            PreferenceCodec<E>("one of " + values.joinToString { "`${name(it)}`" }, name, { text -> values.singleOrNull { name(it) == text } })
    }
}

/**
 * The existing store behind a family of settings. [save] is that store's own reviewed write: it refuses when the
 * saved value is no longer the reviewed one, and it alone decides how a running engine is handled.
 */
internal class PreferenceOwner<P : Any>(
    val effect: String,
    private val read: suspend (Context) -> P?,
    /** The save also reaches a running engine, so a failed one may still have had an effect. */
    val live: Boolean = false,
    /** A known reason why [target] is not even tried. */
    val refuses: (Context, target: P) -> Boolean = { _, _ -> false },
    private val save: suspend (Context, reviewed: P, target: P) -> Boolean
) {
    suspend fun open(context: Context): P? = try { withContext(Dispatchers.IO) { read(context) } }
        catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }

    suspend fun write(context: Context, reviewed: P, target: P): Boolean =
        try { withContext(Dispatchers.IO) { save(context, reviewed, target) } }
        catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { false }
}

/** A registered setting bound to one typed field of its owner. It keeps no value of its own. */
internal class DevicePreference<P : Any, V : Any>(
    val owner: PreferenceOwner<P>,
    val setting: SettingDescriptor,
    default: V,
    private val codec: PreferenceCodec<V>,
    private val get: (P) -> V,
    private val set: (P, V) -> P,
    val label: String = setting.label,
    /** Another registered setting that only makes sense together with this one. */
    val includes: SettingDescriptor? = null,
    private val show: (V) -> String = { value -> when (value) { true -> tr("common.on", "On"); false -> tr("common.off", "Off"); else -> value.toString() } }
) {
    val id get() = setting.id
    val default: String = codec.write(default)
    /** What a settings file may hold for this setting. */
    val form: String get() = codec.form

    fun current(state: P): String? = codec.write(get(state)).takeIf { codec.read(it) != null }
    fun accepts(text: String) = codec.read(text) != null
    fun describe(text: String): String? = codec.read(text)?.let(show)

    /** Null when the value cannot stand beside the owner's other values. */
    fun changed(state: P, text: String): P? = codec.read(text)?.let { value ->
        try { set(state, value) } catch (_: IllegalArgumentException) { null }
    }
}

internal object DevicePreferences {
    private val NEXT_START: String get() = tr("device_preferences.applies_when_the_engine_on_this_device",
        "Applies when the engine on this device next starts.")
    private val NOW: String get() = tr("device_preferences.applies_now", "Applies now.")
    private val NOW_AND_LATER: String get() = tr("device_preferences.applies_now_if_the_engine_on_this",
        "Applies now if the engine on this device is running, and at each later start.")

    private val theme = PreferenceOwner(NOW, { AppThemePreference.current }) { context, reviewed, target ->
        withContext(Dispatchers.Main.immediate) { AppThemePreference.choose(context, target, reviewed) }
    }
    private val interfaceColours = PreferenceOwner(NOW, { ColourChoices.state }) { context, reviewed, target ->
        withContext(Dispatchers.Main.immediate) { ColourChoices.choose(context, target, reviewed) }
    }
    private fun display(option: DisplayOption) = DevicePreference(
        PreferenceOwner(NOW, { option.on }) { context, reviewed, target ->
            withContext(Dispatchers.Main.immediate) { InterfaceDisplay.choose(context, option, target, reviewed) }
        }, option.setting, option.usual, PreferenceCodec.switch, { it }, { _, value -> value })
    private val refresh = PreferenceOwner(NOW, { RemoteInventoryRefreshStore(it).read() }) { context, reviewed, target ->
        RemoteInventoryRefreshStore(context).saveReviewed(reviewed, target)
    }
    private val media = PreferenceOwner(NOW, { ChunksMedia.get(it).loadSettings() }) { context, reviewed, target ->
        ChunksMedia.get(context).updateReviewedSettings(reviewed, target)
    }
    private val tuning = PreferenceOwner(NEXT_START, LocalEngineHolder::savedPeerTuning) { context, reviewed, target ->
        LocalEngineHolder.peerTuningReview(context).let {
            it.saved == reviewed && LocalEngineHolder.savePeerTuning(context, it, target)
        }
    }
    private val queue = PreferenceOwner(NEXT_START, LocalEngineHolder::savedQueuePolicy) { context, reviewed, target ->
        LocalEngineHolder.queuePolicyReview(context).let {
            it.saved == reviewed && LocalEngineHolder.saveQueuePolicy(context, it, target)
        }
    }
    private val slow = PreferenceOwner(NEXT_START, LocalEngineHolder::countsSlow) { context, reviewed, target ->
        LocalEngineHolder.slowQueueReview(context).let {
            it.count == reviewed && target != reviewed && LocalEngineHolder.changeSlowQueue(context, it)
        }
    }
    private val exchange = PreferenceOwner(NEXT_START, LocalEngineHolder::blockExchange) { context, reviewed, target ->
        LocalEngineHolder.exchangeReview(context).let {
            it.blocked == reviewed && target != reviewed && LocalEngineHolder.changeExchange(context, it)
        }
    }
    private val transports = PreferenceOwner(NEXT_START, LocalEngineHolder::savedTransports) { context, reviewed, target ->
        LocalEngineHolder.transportReview(context).let {
            it.saved == reviewed && LocalEngineHolder.saveTransports(context, it, target)
        }
    }
    private val webSeeds = PreferenceOwner(NOW_AND_LATER, LocalEngineHolder::savedWebSeedLimit, live = true) { context, reviewed, target ->
        LocalEngineHolder.webSeedReview(context).let {
            it.saved == reviewed && LocalEngineHolder.changeWebSeedLimit(context, it, target)
        }
    }
    private val trackers = PreferenceOwner(NOW_AND_LATER, LocalEngineHolder::savedAnnouncePolicy, live = true) { context, reviewed, target ->
        LocalEngineHolder.trackerPolicy(context).let {
            it.saved == reviewed && LocalEngineHolder.changeTrackerPolicy(context, it, target)
        }
    }
    private val listenPort = PreferenceOwner(NEXT_START, { LocalPeerListenPortStore(it).read() }) { context, reviewed, target ->
        LocalPeerListenPortStore(context).save(reviewed, target)
    }
    private val dht by localized { PreferenceOwner(tr("device_preferences.it_cannot_be_turned_on_while_a",
        "{nowANDLATER} It cannot be turned on while a peer proxy is saved.",
        NOW_AND_LATER),
        { LocalEngineHolder.dhtPreferred(it) }, live = true, refuses = { context, on -> on && LocalEngineHolder.peerProxySaved(context) }) { context, reviewed, target ->
        LocalEngineHolder.dhtPreferred(context) == reviewed && LocalEngineHolder.setDhtPreferred(context, target)
    } }
    private val anonymous = PreferenceOwner(NOW_AND_LATER, { LocalEngineHolder.anonymousModePreferred(it) }, live = true) { context, reviewed, target ->
        LocalEngineHolder.anonymousModePreferred(context) == reviewed && LocalEngineHolder.setAnonymousModePreferred(context, target)
    }
    /** An import or reset can only turn this on: turning protection off stays with its own control. */
    private val vpn by localized { PreferenceOwner(tr("device_preferences.it_can_only_be_turned_on_here",
        "{nowANDLATER} It can only be turned on here, and not while a peer proxy is saved.",
        NOW_AND_LATER),
        { LocalEngineHolder.vpnRequiredSaved(it) }, live = true,
        refuses = { context, on -> !on && LocalEngineHolder.vpnRequiredSaved(context) }) { context, reviewed, target ->
        target && LocalEngineHolder.vpnRequiredSaved(context) == reviewed &&
            LocalEngineHolder.requireVpn(context) is LocalVpnRequiredSettings.Result.Applied
    } }
    private val rates by localized { PreferenceOwner(tr("device_preferences.a_speed_calendar_or_network_limit_can",
        "{nowANDLATER} A speed calendar or network limit can still set a lower speed.",
        NOW_AND_LATER),
        { LocalEngineHolder.rateLimitsPreferred(it) }, live = true) { context, reviewed, target ->
        LocalEngineHolder.rateLimitsPreferred(context) == reviewed && LocalEngineHolder.setRateLimitsPreferred(context, target)
    } }

    private val networkRates by localized { PreferenceOwner(tr("device_preferences.these_only_lower_the_normal_or_calendar",
        "{nowANDLATER} These only lower the normal or calendar limits.",
        NOW_AND_LATER),
        { LocalNetworkSpeedLimitStore(it).read() }, live = true) { context, reviewed, target ->
        LocalEngineHolder.saveNetworkSpeed(context, reviewed, target)
    } }

    private fun networkRate(setting: SettingDescriptor, kind: LocalNetworkKind, upload: Boolean) =
        DevicePreference(networkRates, setting, 0, PreferenceCodec<Int>(BYTE_RATE, { it.toString() }, { text ->
            text.toIntOrNull()?.takeIf { it >= 0 && it % 1024 == 0 }
        }), { all -> (all.caps[kind] ?: LocalRateLimits()).let {
            if (upload) it.uploadBytesPerSecond else it.downloadBytesPerSecond
        } }, { all, value ->
            val old = all.caps[kind] ?: LocalRateLimits()
            val next = if (upload) old.copy(uploadBytesPerSecond = value) else old.copy(downloadBytesPerSecond = value)
            LocalNetworkSpeedLimits(if (next == LocalRateLimits()) all.caps - kind else all.caps + (kind to next))
        }, show = { if (it == 0) tr("common.no_limit", "No limit") else "${it / 1024} KiB/s" })

    private val calendar by localized { PreferenceOwner(tr("device_preferences.a_temporary_override_is_cleared",
        "{nowANDLATER} A temporary override is cleared.",
        NOW_AND_LATER),
        { LocalSpeedCalendarStore.shared(it).read() }, live = true) { context, reviewed, target ->
        LocalEngineHolder.saveSpeedCalendar(context, reviewed, target)
    } }

    private const val NO_CALENDAR = "off"
    private const val BYTE_RATE = "bytes per second as a multiple of 1024, or 0 for no limit"
    private const val WEEK = "days adds 1 Monday, 2 Tuesday, 4 Wednesday, 8 Thursday, 16 Friday, 32 Saturday, 64 Sunday; " +
        "start and end `HH:MM` and different, an end before the start is the next morning; zone an IANA name such as `Europe/London`"

    /** Enabled, day bits, start, end, zone, limits, then the person's name for it. */
    private fun calendarText(value: LocalSpeedCalendar?): String = if (value == null) NO_CALENDAR else
        listOf(if (value.enabled) "on" else "off", value.days.sumOf { 1 shl it.ordinal }, value.start, value.end,
            value.zone.id, value.limits.downloadBytesPerSecond, value.limits.uploadBytesPerSecond, value.name)
            .joinToString("|")

    /** Null unless [text] is exactly what [calendarText] writes, on one line. */
    private fun speedCalendar(text: String): LocalSpeedCalendar? = try {
        val parts = text.split('|', limit = 8)
        val days = parts[1].toInt()
        require(parts.size == 8 && parts[0] in setOf("on", "off") && days in 1..127 && text.none { it in "\r\n" })
        LocalSpeedCalendar(parts[0] == "on", parts[7], java.time.ZoneId.of(parts[4]),
            java.time.DayOfWeek.entries.filter { days and (1 shl it.ordinal) != 0 }.toSet(),
            java.time.LocalTime.parse(parts[2]), java.time.LocalTime.parse(parts[3]),
            LocalRateLimits(parts[5].toInt(), parts[6].toInt())).takeIf { calendarText(it) == text }
    } catch (_: RuntimeException) { null }

    private val originalHandling = PreferenceOwner(NOW, { OriginalTorrentHandlingStore(it).default }) { context, reviewed, target ->
        OriginalTorrentHandlingStore(context).let { it.default == reviewed && it.setDefault(target) }
    }
    private val order = PreferenceOwner(NOW, { FinishInOrderStore(it).defaultForNewAdds() }) { context, reviewed, target ->
        FinishInOrderStore(context).let { it.defaultForNewAdds() == reviewed && it.setDefaultForNewAdds(target) }
    }
    private val spaceGuard = PreferenceOwner(NOW, { LocalSpaceGuardStore(it).read().settings }) { context, reviewed, target ->
        LocalSpaceGuardStore(context).let { it.read().settings == reviewed && it.setSettings(target) }
    }
    private val dataBudget = PreferenceOwner(NOW, { LocalDataBudgetStore(it).read().settings }) { context, reviewed, target ->
        LocalDataBudgetStore(context).updateSettings { current -> target.takeIf { current == reviewed } }
    }

    private val conditions = PreferenceOwner(NOW, { LocalTransferConditionStore(it).read() }) { context, reviewed, target ->
        LocalTransferConditionStore(context).save(reviewed, target)
    }

    private val colours = PreferenceOwner(NOW, { EnvironmentColourStore(it).showEnvironmentColours() }) { context, reviewed, target ->
        EnvironmentColourStore(context).let { it.showEnvironmentColours() == reviewed && it.setShowEnvironmentColours(target) }
    }
    private val rolling by localized { PreferenceOwner(tr("device_preferences.turning_it_off_or_changing_which_networks",
        "{now} Turning it off, or changing which networks it counts, clears its history.",
        NOW),
        { LocalRollingBudget.readSettings(it) }) { context, reviewed, target ->
        LocalRollingBudget.saveReviewed(context, reviewed, target)
    } }
    private val slotCounts = PreferenceOwner(NEXT_START, { LocalEngineHolder.savedQueueSlots(it) }) { context, reviewed, target ->
        LocalEngineHolder.saveQueueSlots(context, reviewed, target)
    }

    private fun slot(setting: SettingDescriptor, slot: LocalSlot) = DevicePreference(slotCounts, setting, UNSET,
        PreferenceCodec<Int>("`default`, `-1` for unlimited, or a whole number ${if (slot.accepts(0)) 0 else 1} to 10000", { if (it == UNSET) "default" else it.toString() },
            { text -> if (text == "default") UNSET else text.toIntOrNull()?.takeIf(slot::accepts) }),
        { it[slot] ?: UNSET }, { all, count -> if (count == UNSET) all - slot else all + (slot to count) },
        show = { when (it) { UNSET -> tr("device_preferences.engine_default", "Engine default"); -1 -> tr("common.unlimited", "Unlimited"); else -> it.toString() } })

    private val orderCategories = PreferenceOwner(NOW, { FinishInOrderStore(it).categoryDefaults() }) { context, reviewed, target ->
        FinishInOrderStore(context).saveCategoryDefaults(reviewed, target)
    }

    private fun orderKind(setting: SettingDescriptor, kind: FinishOrderCategory) = DevicePreference(
        orderCategories, setting, "general", PreferenceCodec.choice(listOf("general", "on", "off")) { it },
        { saved -> when (saved[kind]) { true -> "on"; false -> "off"; null -> "general" } },
        { saved, text -> if (text == "general") saved - kind else saved + (kind to (text == "on")) },
        show = { when (it) { "on" -> tr("common.on", "On"); "off" -> tr("common.off", "Off"); else -> tr("device_preferences.use_the_general_default",
            "Use the general default") } })

    private const val UNSET = Int.MIN_VALUE
    private const val NO_WINDOW = "off"

    /** Day bits from Monday, start, end and zone. */
    private fun windowText(window: LocalActivityWindow?): String = if (window == null) NO_WINDOW else
        "${window.days.sumOf { 1 shl it.ordinal }}|${window.start}|${window.end}|${window.zone.id}"

    /** Null unless [text] is exactly what [windowText] writes. */
    private fun activityWindow(text: String): LocalActivityWindow? = try {
        val parts = text.split('|')
        val days = parts[0].toInt()
        require(parts.size == 4 && days in 1..127)
        LocalActivityWindow(java.time.ZoneId.of(parts[3]),
            java.time.DayOfWeek.entries.filter { days and (1 shl it.ordinal) != 0 }.toSet(),
            java.time.LocalTime.parse(parts[1]), java.time.LocalTime.parse(parts[2])).takeIf { windowText(it) == text }
    } catch (_: RuntimeException) { null }

    /** A byte count within what its store keeps unchanged. */
    private val meteredCodec = PreferenceCodec<Boolean>("`metered` or `all`", { if (it) "metered" else "all" },
        { text -> when (text) { "metered" -> true; "all" -> false; else -> null } })
    private fun meteredText(only: Boolean) = if (only) tr("common.mobile_and_other_metered_data", "Mobile and other metered data") else tr("common.all_networks", "All networks")
    private fun bytes(range: LongRange) = PreferenceCodec<Long>("whole number of bytes ${range.first} to ${range.last}", { it.toString() },
        { text -> text.toLongOrNull()?.takeIf { it in range } })
    private fun gibibytes(value: Long) = if (value % LocalSpaceGuardPolicy.GIB == 0L)
        "${value / LocalSpaceGuardPolicy.GIB} GiB" else tr("common.bytes", "{value} bytes", value)

    private fun artwork(id: String, get: (MediaPrivacySettings) -> Boolean, set: (MediaPrivacySettings, Boolean) -> MediaPrivacySettings) =
        DevicePreference(media, requireNotNull(SettingsRegistry.definition(id)), get(MediaPrivacySettings()),
            PreferenceCodec.switch, get, set)

    private val peers = LocalPeerTuning()
    private fun peer(setting: SettingDescriptor, range: IntRange, get: (LocalPeerTuning) -> Int, set: (LocalPeerTuning, Int) -> LocalPeerTuning) =
        DevicePreference(tuning, setting, get(peers), PreferenceCodec.number(range), get, set)
    private fun peerSwitch(setting: SettingDescriptor, on: String = tr("common.on", "On"), off: String = tr("common.off", "Off"),
        get: (LocalPeerTuning) -> Boolean, set: (LocalPeerTuning, Boolean) -> LocalPeerTuning) =
        DevicePreference(tuning, setting, get(peers), PreferenceCodec.switch, get, set, show = { if (it) on else off })

    private val slots = LocalQueuePolicy()
    private fun slot(setting: SettingDescriptor, range: IntRange, get: (LocalQueuePolicy) -> Int, set: (LocalQueuePolicy, Int) -> LocalQueuePolicy) =
        DevicePreference(queue, setting, get(slots), PreferenceCodec.number(range), get, set)

    private fun rate(setting: SettingDescriptor, get: (LocalRateLimits) -> Int, set: (LocalRateLimits, Int) -> LocalRateLimits) =
        DevicePreference(rates, setting, 0, PreferenceCodec<Int>(BYTE_RATE, { it.toString() }, { text ->
            // The speed editor works in whole KiB; anything else would change there unnoticed.
            text.toIntOrNull()?.takeIf { it >= 0 && it % 1024 == 0 }
        }), get, set, show = { if (it == 0) tr("common.no_limit", "No limit") else "${it / 1024} KiB/s" })

    private val portPair = PreferenceCodec<Pair<Int, Int>>("`first-last` TCP ports, for example `49152-49200`: first 1024 to 65520, last at least 15 higher; `0-0` is automatic", { "${it.first}-${it.second}" }, { text ->
        text.split('-').takeIf { it.size == 2 }?.let { (first, last) -> first.toInt() to last.toInt() }
            ?.takeIf { LocalPeerTuning.validPorts(it.first, it.second) }
    })
    private val transportCodec = PreferenceCodec<LocalPeerTransports>("`bits/encryption`: bits 4 to 15, adding 1 accept TCP, 2 accept uTP, 4 connect by TCP, 8 connect by uTP; encryption one of " +
        LocalHandshake.entries.joinToString { "`${it.name}`" }, { "${it.bits}/${it.handshake.name}" }, { text ->
        text.split('/').takeIf { it.size == 2 }?.let { (bits, mode) ->
            LocalPeerTransports.saved(bits.toInt()).copy(handshake = LocalHandshake.valueOf(mode))
        }
    })

    /** Every registered device setting, in registry order within each owner. */
    val all: List<DevicePreference<*, *>> by localized { listOf(
        DevicePreference(theme, SettingsRegistry.appTheme, AppTheme.DARK,
            PreferenceCodec.choice(AppTheme.entries) { it.name.lowercase() }, { it }, { _, value -> value }, show = { it.label }),
        DevicePreference(interfaceColours, SettingsRegistry.interfaceColours, emptyMap(),
            PreferenceCodec("empty for the theme's colours, or `ROLE=HUE` pairs separated by commas in the order listed here, each role once. Roles: " +
                ColourRole.entries.joinToString { it.name } + ". Hues: " + EnvironmentHue.entries.joinToString { it.name }, { ColourChoices.write(it) }, { ColourChoices.read(it, strict = true) }),
            { it.hues }, { all, hues -> all.copy(hues = hues) },
            show = { hues -> if (hues.isEmpty()) tr("device_preferences.theme_colours", "Theme colours") else hues.entries.joinToString(", ") {
                "${it.key.group.title} · ${it.key.label}: ${it.value.label}" } }),
        DevicePreference(interfaceColours, SettingsRegistry.ratioColours, true, PreferenceCodec.switch, { it.ratio },
            { all, on -> all.copy(ratio = on) }),
        display(DisplayOption.CLIENT_STRIPE), display(DisplayOption.CLIENT_NAME), display(DisplayOption.FOOTER_COLOURED),
        display(DisplayOption.FOOTER_HIGHLIGHT), display(DisplayOption.NAMING_REMINDER),
        artwork("artwork.automaticLookup", { it.automaticLookup }) { all, on -> all.copy(automaticLookup = on) },
        artwork("artwork.showArtwork", { it.showArtwork }) { all, on -> all.copy(showArtwork = on) },
        artwork("artwork.downloadArtwork", { it.downloadArtwork }) { all, on -> all.copy(downloadArtwork = on) },
        rate(SettingsRegistry.localDownloadLimit, { it.downloadBytesPerSecond }) { all, value -> all.copy(downloadBytesPerSecond = value) },
        rate(SettingsRegistry.localUploadLimit, { it.uploadBytesPerSecond }) { all, value -> all.copy(uploadBytesPerSecond = value) },
        DevicePreference(slow, SettingsRegistry.localCountSlow, false, PreferenceCodec.switch, { it }, { _, value -> value },
            show = { if (it) tr("device_preferences.count_toward_active_limits", "Count toward active limits") else tr("device_preferences.do_not_count_toward_active_limits",
                "Do not count toward active limits") }),
        DevicePreference(queue, SettingsRegistry.preferSeeds, slots.preferSeeds, PreferenceCodec.switch, { it.preferSeeds },
            { all, on -> all.copy(preferSeeds = on) }, show = { if (it) tr("common.seeds_first", "Seeds first") else tr("common.downloads_first", "Downloads first") }),
        slot(SettingsRegistry.downloadThreshold, LocalQueuePolicy.rates, { it.downloadBytes }) { all, v -> all.copy(downloadBytes = v) },
        slot(SettingsRegistry.uploadThreshold, LocalQueuePolicy.rates, { it.uploadBytes }) { all, v -> all.copy(uploadBytes = v) },
        slot(SettingsRegistry.startupDelay, LocalQueuePolicy.delays, { it.delaySeconds }) { all, v -> all.copy(delaySeconds = v) },
        slot(SettingsRegistry.queueInterval, LocalQueuePolicy.intervals, { it.intervalSeconds }) { all, v -> all.copy(intervalSeconds = v) },
        slot(SettingsRegistry.checkingTarget, LocalQueuePolicy.blocks, { it.checkingBlocks }) { all, v -> all.copy(checkingBlocks = v) },
        peer(SettingsRegistry.outgoingAttempts, 1..100, { it.attempts }) { all, v -> all.copy(attempts = v) },
        peer(SettingsRegistry.connectTimeout, 5..60, { it.connectSeconds }) { all, v -> all.copy(connectSeconds = v) },
        peer(SettingsRegistry.idleTimeout, 60..600, { it.idleSeconds }) { all, v -> all.copy(idleSeconds = v) },
        peerSwitch(SettingsRegistry.trafficBalance, tr("common.balanced", "Balanced"), tr("common.prefer_tcp", "Prefer TCP"), { it.balance }) { all, on -> all.copy(balance = on) },
        peerSwitch(SettingsRegistry.partialPieces, get = { it.partialFirst }) { all, on -> all.copy(partialFirst = on) },
        peerSwitch(SettingsRegistry.uploadSlots, tr("common.rate_based", "Rate-based"), tr("common.fixed", "Fixed"), { it.rateBased }) { all, on -> all.copy(rateBased = on) },
        DevicePreference(tuning, SettingsRegistry.seedRotation, peers.rotation,
            PreferenceCodec.choice(LocalSeedRotation.entries) { it.name.lowercase() }, { it.rotation },
            { all, value -> all.copy(rotation = value) }, show = { it.label }),
        peerSwitch(SettingsRegistry.strictEndGame, get = { it.strictEndGame }) { all, on -> all.copy(strictEndGame = on) },
        peerSwitch(SettingsRegistry.groupPieces, get = { it.groupPieces }) { all, on -> all.copy(groupPieces = on) },
        peer(SettingsRegistry.requestWindow, LocalPeerTuning.queueRange, { it.queueSeconds }) { all, v -> all.copy(queueSeconds = v) },
        peer(SettingsRegistry.wholePiece, LocalPeerTuning.wholeRange, { it.wholeSeconds }) { all, v -> all.copy(wholeSeconds = v) },
        peer(SettingsRegistry.runningPeers, LocalPeerTuning.knownRange, { it.knownPeers }) { all, v -> all.copy(knownPeers = v) },
        peer(SettingsRegistry.pausedPeers, LocalPeerTuning.pausedRange, { it.pausedPeers }) { all, v -> all.copy(pausedPeers = v) },
        peer(SettingsRegistry.incomingRequests, LocalPeerTuning.incomingRequestsRange, { it.incomingRequests }) { all, v -> all.copy(incomingRequests = v) },
        peer(SettingsRegistry.outgoingRequests, LocalPeerTuning.outgoingRequestsRange, { it.outgoingRequests }) { all, v -> all.copy(outgoingRequests = v) },
        peer(SettingsRegistry.pieceSeconds, LocalPeerTuning.pieceSecondsRange, { it.pieceSeconds }) { all, v -> all.copy(pieceSeconds = v) },
        peer(SettingsRegistry.requestSeconds, LocalPeerTuning.requestSecondsRange, { it.requestSeconds }) { all, v -> all.copy(requestSeconds = v) },
        peer(SettingsRegistry.handshakeSeconds, LocalPeerTuning.handshakeSecondsRange, { it.handshakeSeconds }) { all, v -> all.copy(handshakeSeconds = v) },
        peer(SettingsRegistry.inactiveSeconds, LocalPeerTuning.inactiveSecondsRange, { it.inactiveSeconds }) { all, v -> all.copy(inactiveSeconds = v) },
        peer(SettingsRegistry.unchokeSeconds, LocalPeerTuning.unchokeSecondsRange, { it.unchokeSeconds }) { all, v -> all.copy(unchokeSeconds = v) },
        peer(SettingsRegistry.optimisticSeconds, LocalPeerTuning.optimisticSecondsRange, { it.optimisticSeconds }) { all, v -> all.copy(optimisticSeconds = v) },
        peer(SettingsRegistry.minimumKiB, LocalPeerTuning.minimumKiBRange, { it.minimumKiB }) { all, v -> all.copy(minimumKiB = v) },
        peer(SettingsRegistry.maximumKiB, LocalPeerTuning.maximumKiBRange, { it.maximumKiB }) { all, v -> all.copy(maximumKiB = v) },
        peer(SettingsRegistry.bufferFactor, LocalPeerTuning.bufferFactorRange, { it.bufferFactor }) { all, v -> all.copy(bufferFactor = v) },
        peer(SettingsRegistry.reconnectSeconds, LocalPeerTuning.reconnectRange, { it.reconnectSeconds }) { all, v -> all.copy(reconnectSeconds = v) },
        peer(SettingsRegistry.failureLimit, LocalPeerTuning.failureRange, { it.failureLimit }) { all, v -> all.copy(failureLimit = v) },
        DevicePreference(tuning, SettingsRegistry.portFirst, peers.portFirst to peers.portLast, portPair,
            { it.portFirst to it.portLast }, { all, (first, last) -> all.copy(portFirst = first, portLast = last) },
            label = tr("device_preferences.outgoing_tcp_ports", "Outgoing TCP ports"), includes = SettingsRegistry.portLast,
            show = { if (it.first == 0) tr("common.automatic", "Automatic") else "${it.first} to ${it.second}" }),
        peer(SettingsRegistry.dscp, LocalPeerTuning.dscpRange, { it.dscp }) { all, v -> all.copy(dscp = v) },
        peer(SettingsRegistry.dhtBytes, LocalPeerTuning.dhtRange, { it.dhtBytes }) { all, v -> all.copy(dhtBytes = v) },
        peerSwitch(SettingsRegistry.countOverhead, get = { it.countOverhead }) { all, on -> all.copy(countOverhead = on) },
        peerSwitch(SettingsRegistry.limitLan, get = { it.limitLan }) { all, on -> all.copy(limitLan = on) },
        DevicePreference(refresh, SettingsRegistry.remoteRefresh, RemoteInventoryRefresh.ADAPTIVE,
            PreferenceCodec.choice(RemoteInventoryRefresh.entries) { it.persisted }, { it }, { _, value -> value }, show = { it.label }),
        DevicePreference(calendar, SettingsRegistry.speedCalendar, NO_CALENDAR,
            PreferenceCodec<String>("`off`, or `on|days|start|end|zone|down|up|name` (first word `off` keeps it switched off): $WEEK; " +
                "down and up in bytes per second, multiples of 1024, 0 for no limit, not both 0; name up to 50 characters", { it }, { text -> text.takeIf { it == NO_CALENDAR || speedCalendar(it) != null } }),
            { calendarText(it.calendar) },
            { all, text -> LocalSpeedCalendarState(
                if (text == NO_CALENDAR) null else requireNotNull(speedCalendar(text)), null) },
            show = { if (it == NO_CALENDAR) tr("common.none", "None") else requireNotNull(speedCalendar(it)).let { saved ->
                "${saved.name} · ${if (saved.enabled) "on" else "off"} · ${saved.start}–${saved.end} ${saved.zone.id}"
            } }),
        DevicePreference(vpn, SettingsRegistry.vpnRequired, false, PreferenceCodec.switch, { it }, { _, value -> value }),
        DevicePreference(dht, SettingsRegistry.localDht, false, PreferenceCodec.switch, { it }, { _, value -> value }),
        DevicePreference(anonymous, SettingsRegistry.localAnonymousMode, false, PreferenceCodec.switch, { it }, { _, value -> value }),
        // Custom bootstrap addresses stay on this device, and a change here keeps them.
        DevicePreference(trackers, SettingsRegistry.localTrackerPolicy, LocalAnnouncePolicy().bits, PreferenceCodec<Int>("whole number 0 to 63, adding 1 announce to all tiers, 2 announce to all trackers, 4 prefer UDP trackers, " +
                "8 use DHT only as a fallback, 16 DHT read-only, 32 DHT privacy lookups", { it.toString() }, { text -> text.toIntOrNull()?.takeIf { it in 0..63 } }),
            { it.bits }, { all, bits -> LocalAnnouncePolicy.decode(bits).copy(bootstrap = all.bootstrap) },
            show = { LocalAnnouncePolicy.decode(it).summary() }),
        DevicePreference(exchange, SettingsRegistry.localPeerExchange, false,
            PreferenceCodec<Boolean>("`blocked` or `allowed`", { if (it) "blocked" else "allowed" }, { text -> when (text) { "blocked" -> true; "allowed" -> false; else -> null } }),
            { it }, { _, value -> value }, show = { if (it) tr("common.blocked", "Blocked") else tr("device_preferences.use_transfer_settings",
                "Use transfer settings") }),
        DevicePreference(transports, SettingsRegistry.localPeerTransports, LocalPeerTransports(), transportCodec,
            { it }, { _, value -> value }, show = { it.description() }),
        DevicePreference(webSeeds, SettingsRegistry.localWebSeedLimit, LocalWebSeedLimit.DEFAULT,
            PreferenceCodec.number(LocalWebSeedLimit.range), { it }, { _, value -> value }),
        DevicePreference(listenPort, SettingsRegistry.localListenPort, 0, PreferenceCodec.number(0..65535),
            { it }, { _, value -> value }, show = { if (it == 0) tr("common.automatic", "Automatic") else it.toString() }),
        DevicePreference(originalHandling, SettingsRegistry.originalTorrent, OriginalTorrentHandling.ARCHIVE,
            PreferenceCodec.choice(OriginalTorrentHandling.entries) { it.name.lowercase() }, { it }, { _, value -> value },
            show = { it.label }),
        DevicePreference(order, SettingsRegistry.finishInOrderDefault, false, PreferenceCodec.switch, { it }, { _, value -> value }),
        DevicePreference(spaceGuard, SettingsRegistry.lowSpaceGuard, false, PreferenceCodec.switch, { it.enabled },
            { all, on -> all.copy(enabled = on) }),
        DevicePreference(spaceGuard, SettingsRegistry.lowSpaceFloor, LocalSpaceGuardPolicy.DEFAULT_FLOOR,
            bytes(256L * 1024 * 1024..1024 * LocalSpaceGuardPolicy.GIB), { it.floorBytes },
            { all, value -> all.copy(floorBytes = value) }, show = ::gibibytes),
        DevicePreference(spaceGuard, SettingsRegistry.lowSpaceSavedLimits, false, PreferenceCodec.switch, { it.enforceLimits },
            { all, on -> all.copy(enforceLimits = on) }),
        DevicePreference(dataBudget, SettingsRegistry.dataBudget, false, PreferenceCodec.switch, { it.enabled },
            { all, on -> all.copy(enabled = on) }),
        DevicePreference(dataBudget, SettingsRegistry.dataBudgetLimit, LocalDataBudgetPolicy.DEFAULT_LIMIT,
            bytes(256L * 1024 * 1024..10_000 * LocalDataBudgetPolicy.GIB), { it.limitBytes },
            { all, value -> all.copy(limitBytes = value) }, show = ::gibibytes),
        DevicePreference(dataBudget, SettingsRegistry.dataBudgetResetDay, 1, PreferenceCodec.number(1..28), { it.resetDay },
            { all, value -> all.copy(resetDay = value) }, show = { tr("device_preferences.day", "Day {value}", it) }),
        DevicePreference(dataBudget, SettingsRegistry.dataBudgetMeteredOnly, true,
            meteredCodec, { it.meteredOnly }, { all, value -> all.copy(meteredOnly = value) }, show = ::meteredText),
        DevicePreference(conditions, SettingsRegistry.requireWifi, false, PreferenceCodec.switch, { it.requireWifi },
            { all, on -> all.copy(requireWifi = on) }),
        DevicePreference(conditions, SettingsRegistry.requireUnmetered, false, PreferenceCodec.switch, { it.requireUnmetered },
            { all, on -> all.copy(requireUnmetered = on) }),
        DevicePreference(conditions, SettingsRegistry.requireCharging, false, PreferenceCodec.switch, { it.requireCharging },
            { all, on -> all.copy(requireCharging = on) }),
        DevicePreference(conditions, SettingsRegistry.minimumBattery, 0, PreferenceCodec.number(0..100),
            { it.minimumBatteryPercent ?: 0 }, { all, value -> all.copy(minimumBatteryPercent = value.takeIf { it > 0 }) },
            show = { if (it == 0) tr("device_preferences.any_battery_level", "Any battery level") else "$it%" }),
        DevicePreference(conditions, SettingsRegistry.activityWindow, NO_WINDOW,
            PreferenceCodec<String>("`off`, or `days|start|end|zone`: $WEEK", { it }, { text -> text.takeIf { it == NO_WINDOW || activityWindow(it) != null } }),
            { windowText(it.activityWindow) },
            { all, text -> all.copy(activityWindow = if (text == NO_WINDOW) null else requireNotNull(activityWindow(text))) },
            show = { if (it == NO_WINDOW) tr("device_preferences.any_time", "Any time") else requireNotNull(activityWindow(it)).let { window ->
                "${window.start}–${window.end} ${window.zone.id} · " + window.days.sorted().joinToString(", ") {
                    day -> day.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())
                }
            } })
    ) + listOf(
        DevicePreference(colours, SettingsRegistry.clientColours, true, PreferenceCodec.switch, { it }, { _, value -> value }),
        DevicePreference(rolling, SettingsRegistry.rollingWarning, false, PreferenceCodec.switch, { it.enabled },
            { all, on -> all.copy(enabled = on) }),
        DevicePreference(rolling, SettingsRegistry.rollingWarningLimit, LocalDataBudgetPolicy.DEFAULT_LIMIT,
            PreferenceCodec.choice(LocalDataBudgetPolicy.LIMITS) { it.toString() }, { it.limit },
            { all, value -> all.copy(limit = value) }, show = ::gibibytes),
        DevicePreference(rolling, SettingsRegistry.rollingWarningDays, 7,
            PreferenceCodec.choice(LocalRollingBudget.WINDOWS) { it.toString() }, { it.days },
            { all, value -> all.copy(days = value) }, show = { "$it days" }),
        DevicePreference(rolling, SettingsRegistry.rollingWarningMeteredOnly, true, meteredCodec, { it.metered },
            { all, value -> all.copy(metered = value) }, show = ::meteredText)
    ) + LocalSlot.entries.map { slot(SettingsRegistry.queueSlots[it.ordinal], it) } +
        FinishOrderCategory.entries.map { orderKind(SettingsRegistry.finishInOrderKinds[it.ordinal], it) } +
        LocalNetworkKind.entries.flatMapIndexed { index, kind ->
        listOf(false, true).map { upload ->
            networkRate(SettingsRegistry.networkSpeed[index * 2 + if (upload) 1 else 0], kind, upload)
        }
    } }
    private val byId by localized { all.associateBy { it.id } }
    fun of(id: String): DevicePreference<*, *>? = byId[id]

    /** Counts changes made here, so editors that already read these stores read them again. */
    private val changes = MutableStateFlow(0L)
    val revision: StateFlow<Long> get() = changes

    /** Read each requested owner once. Unavailable or unrecognized saved values stay absent. */
    suspend fun read(context: Context, keys: Set<String>? = null): Map<String, String> {
        val requested = if (keys == null) all else all.filter { it.id in keys }
        val values = HashMap<String, String>()
        for ((owner, fields) in requested.groupBy { it.owner }) read(context, owner, fields, values)
        return buildMap(values.size) {
            for (field in requested) values[field.id]?.let { put(field.id, it) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <P : Any> read(
        context: Context, owner: PreferenceOwner<P>, fields: List<DevicePreference<*, *>>,
        values: MutableMap<String, String>
    ) {
        val state = owner.open(context) ?: return
        for (field in fields as List<DevicePreference<P, *>>)
            field.current(state)?.let { values[field.id] = it }
    }

    enum class Result(private val textMessage: Message) {
        SAVED(message("common.saved", "Saved.")),
        CHANGED(message("device_preferences.not_changed_its_saved_value_changed_after",
            "Not changed: its saved value changed after your review.")),
        CONFLICT(message("device_preferences.not_changed_it_does_not_fit_this",
            "Not changed: it does not fit this device's other settings.")),
        NOT_SAVED(message("device_preferences.not_changed_this_device_refused_it", "Not changed: this device refused it.")),
        UNCONFIRMED(message("device_preferences.not_confirmed_check_its_current_value_before",
            "Not confirmed. Check its current value before trying again."));
        val text: String get() = textMessage.text
    }

    /**
     * Changes only what was reviewed. Settings of one owner are saved together, so values that depend on each other
     * never pass through an invalid mix. Each result comes from reading the store again; nothing is sent twice.
     */
    suspend fun apply(context: Context, reviewed: Map<String, String>, targets: Map<String, String>): Map<String, Result> {
        val results = linkedMapOf<String, Result>()
        try {
            for ((owner, fields) in all.filter { it.id in targets }.groupBy { it.owner }) {
                currentCoroutineContext().ensureActive()
                results += withContext(NonCancellable) { apply(context, owner, fields, reviewed, targets) }
            }
        } finally { changes.update { it + 1 } }
        return results
    }

    @Suppress("UNCHECKED_CAST")
    internal suspend fun <P : Any> apply(context: Context, owner: PreferenceOwner<P>, bound: List<DevicePreference<*, *>>,
        reviewed: Map<String, String>, targets: Map<String, String>): Map<String, Result> {
        val fields = bound as List<DevicePreference<P, *>>
        val before = owner.open(context) ?: return fields.associate { it.id to Result.NOT_SAVED }
        val results = linkedMapOf<String, Result>()
        var waiting = fields.filter { field ->
            val observed = field.current(before)
            val expected = reviewed[field.id]
            if (observed != null && observed == expected) true
            else {
                results[field.id] = if (observed == null || expected == null) Result.NOT_SAVED else Result.CHANGED
                false
            }
        }
        val taken = mutableListOf<DevicePreference<P, *>>()
        var target = before
        // Some values only fit once another has changed, such as a lower and an upper limit.
        while (waiting.isNotEmpty()) {
            val left = waiting.filter { field ->
                val next = field.changed(target, targets.getValue(field.id))
                if (next != null) { target = next; taken += field }
                next == null
            }
            if (left.size == waiting.size) break
            waiting = left
        }
        waiting.forEach { results[it.id] = Result.CONFLICT }
        if (taken.isEmpty()) return results
        if (owner.refuses(context, target)) return results + taken.associate { it.id to Result.NOT_SAVED }
        val saved = target == before || owner.write(context, before, target)
        val after = owner.open(context)
        taken.forEach { field ->
            val now = after?.let(field::current)
            // After a failed save Android can still show the new value until the app restarts.
            results[field.id] = when {
                saved && now == targets[field.id] -> Result.SAVED
                !saved && !owner.live && now != null && now == field.current(before) -> Result.NOT_SAVED
                else -> Result.UNCONFIRMED
            }
        }
        return results
    }
}

/** Preferences of this device as text: setting names and values only. Reading it never changes anything. */
internal object PortableDevicePreferences {
    private const val FAMILY = "Chunks device preferences v"
    const val HEADER = FAMILY + "1"
    const val MAX_CHARS = SettingsReportInput.MAX_CHARS

    sealed interface Parsed {
        /** [unknown] counts settings this version does not have; [unusable] names settings with a value it refuses. */
        data class Ok(val values: Map<String, String>, val unknown: Int, val unusable: List<String>) : Parsed
        data class Refused(val reason: String) : Parsed
    }

    fun export(values: Map<String, String>): String {
        require(values.isNotEmpty() && values.all { (id, value) -> DevicePreferences.of(id)?.accepts(value) == true })
        return HEADER + "\n" + values.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    fun parse(input: String): Parsed {
        if (input.length > MAX_CHARS) return Parsed.Refused(tr("device_preferences.this_file_is_too_large_to_be",
            "This file is too large to be device preferences."))
        val lines = SettingsReportInput.lines(input)
        val header = lines.next()
        if (!header.startsWith(FAMILY)) return Parsed.Refused(tr("device_preferences.this_is_not_a_chunks_device_preferences",
            "This is not a Chunks device preferences file."))
        if (header != HEADER) return Parsed.Refused(tr("device_preferences.these_preferences_are_from_a_different_version",
            "These preferences are from a different version of Chunks."))
        val values = linkedMapOf<String, String>()
        val seen = mutableSetOf<String>()
        val unusable = mutableListOf<String>()
        var unknown = 0
        for (line in lines) {
            val id = line.substringBefore('=')
            if ('=' !in line || id.isEmpty() || !seen.add(id)) return Parsed.Refused(tr("device_preferences.this_file_is_damaged_so_none_of",
                "This file is damaged, so none of it was used."))
            val field = DevicePreferences.of(id)
            val value = line.substringAfter('=')
            when {
                field == null -> unknown++
                field.accepts(value) -> values[id] = value
                else -> unusable += field.label
            }
        }
        return Parsed.Ok(values, unknown, unusable)
    }
}
