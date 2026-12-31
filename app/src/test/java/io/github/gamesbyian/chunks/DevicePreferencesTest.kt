package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.DevicePreferences.Result
import io.github.gamesbyian.chunks.media.ChunksMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h5000dp")
class DevicePreferencesTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val defaults = DevicePreferences.all.associate { it.id to it.default }

    @Before fun fresh() {
        io.github.gamesbyian.chunks.engine.DesktopLibtorrent.ensureLoaded()
        AppThemePreference.load(context)
        ChunksMedia.get(context).updateSettings(io.github.gamesbyian.chunks.media.MediaPrivacySettings())
    }

    /** The theme is applied on the main thread, so the test must keep that thread free, as the app does. */
    private fun offMain(block: suspend () -> Unit) {
        val done = CoroutineScope(Dispatchers.Default).async { block() }
        val deadline = System.nanoTime() + 60_000_000_000
        while (!done.isCompleted) {
            check(System.nanoTime() < deadline) { "timed out" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        runBlocking { done.await() }
    }

    /** One valid value per setting that is not its default. Together they fit one device. */
    private val changed = linkedMapOf(
        "display.appTheme" to "light", "artwork.automaticLookup" to "off", "artwork.showArtwork" to "off",
        "artwork.downloadArtwork" to "off", "speed.localDownload" to "512000", "speed.localUpload" to "102400",
        "queue.localCountSlow" to "on", "queue.preferSeeds" to "on", "queue.downloadThreshold" to "4096",
        "queue.uploadThreshold" to "1024", "queue.startupDelay" to "90", "queue.queueInterval" to "45",
        "queue.checkingTarget" to "512", "peer.outgoingAttempts" to "20", "peer.connectTimeout" to "20",
        "peer.idleTimeout" to "300", "peer.trafficBalance" to "off", "peer.partialPieces" to "on",
        "peer.uploadSlots" to "on", "peer.seedRotation" to "anti_leech", "peer.strictEndGame" to "off",
        "peer.groupPieces" to "on", "peer.requestWindow" to "5", "peer.wholePiece" to "30",
        "peer.runningPeers" to "900", "peer.pausedPeers" to "800", "peer.incomingRequests" to "1000",
        "peer.outgoingRequests" to "400", "peer.pieceSeconds" to "30", "peer.requestSeconds" to "70",
        "peer.handshakeSeconds" to "12", "peer.inactiveSeconds" to "700", "peer.unchokeSeconds" to "20",
        "peer.optimisticSeconds" to "40", "peer.minimumKiB" to "20", "peer.maximumKiB" to "600",
        "peer.bufferFactor" to "60", "peer.reconnectSeconds" to "90", "peer.failureLimit" to "4",
        "peer.portFirst" to "50000-50100", "peer.dscp" to "8", "peer.dhtBytes" to "9000",
        "peer.countOverhead" to "off", "peer.limitLan" to "on", "network.remoteRefresh" to RemoteInventoryRefresh.MANUAL.persisted,
        "network.localDht" to "on", "network.localAnonymousMode" to "on", "network.localTrackerPolicy" to "35",
        "network.localPeerExchange" to "blocked", "network.localPeerTransports" to "13/REQUIRE",
        "network.localWebSeedLimit" to "7", "network.localListenPort" to "51413",
        "network.localVpnRequired" to "on",
        "speed.calendar" to "on|3|09:00|17:00|Europe/London|204800|0|Work | hours",
        "downloads.originalTorrent" to "keep", "downloads.finishInOrderDefault" to "on",
        "downloads.lowSpaceGuard" to "on", "downloads.lowSpaceFloor" to "5368709120",
        "downloads.lowSpaceSavedLimits" to "on", "downloads.dataBudget" to "on",
        "downloads.dataBudgetLimit" to "21474836480", "downloads.dataBudgetResetDay" to "15",
        "downloads.dataBudgetMeteredOnly" to "all", "conditions.requireWifi" to "on",
        "conditions.requireUnmetered" to "on", "conditions.requireCharging" to "on", "conditions.minimumBattery" to "35",
        "conditions.activityWindow" to "31|22:00|06:30|Europe/London",
        "display.interfaceColours" to "STATUS_ERROR=ORANGE,ACCENT=BLUE", "display.ratioColours" to "off",
        "display.clientStripe" to "off", "display.clientName" to "off", "display.footerColoured" to "off",
        "display.footerHighlight" to "on", "display.namingReminder" to "off",
        "display.clientColours" to "off", "downloads.rollingWarning" to "on",
        "downloads.rollingWarningLimit" to "${LocalDataBudgetPolicy.LIMITS.first { it != LocalDataBudgetPolicy.DEFAULT_LIMIT }}",
        "downloads.rollingWarningDays" to "30", "downloads.rollingWarningMeteredOnly" to "all",
        "queue.slots.downloads" to "5", "queue.slots.seeds" to "0", "queue.slots.overall" to "-1", "queue.slots.checking" to "2",
        "downloads.finishInOrder.episodes" to "on", "downloads.finishInOrder.video" to "off",
        "downloads.finishInOrder.audio" to "on", "downloads.finishInOrder.book" to "off", "downloads.finishInOrder.comic" to "on",
        "speed.network.metered.download" to "1024", "speed.network.metered.upload" to "2048",
        "speed.network.unmetered.download" to "3072", "speed.network.unmetered.upload" to "4096",
        "speed.network.vpn.download" to "5120", "speed.network.vpn.upload" to "6144")

    @Test fun peerTuningRetainsLegacyKeysAndStoresTheExactReviewedPolicy() {
        val prefs = context.getSharedPreferences("local-engine", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putInt("peer-portFirst", 50000).putInt("peer-portLast", 50100)
            .putInt("peer-dhtBytes", 9000).putInt("peer-seed-rotation", 2)
            .putBoolean("peer-limitLan", true).commit())
        val review = LocalEngineHolder.peerTuningReview(context)
        assertEquals(50000, review.saved.portFirst)
        assertEquals(50100, review.saved.portLast)
        assertEquals(9000, review.saved.dhtBytes)
        assertEquals(io.github.gamesbyian.chunks.engine.LocalSeedRotation.ANTI_LEECH, review.saved.rotation)
        assertTrue(review.saved.limitLan)

        val target = review.saved.copy(portFirst = 0, portLast = 0, dhtBytes = 12000, limitLan = false)
        assertTrue(LocalEngineHolder.savePeerTuning(context, review, target))
        assertEquals(target, LocalEngineHolder.peerTuningReview(context).saved)
        assertEquals(0, prefs.getInt("peer-portFirst", -1))
        assertEquals(0, prefs.getInt("peer-portLast", -1))
        assertEquals(12000, prefs.getInt("peer-dhtBytes", -1))
        assertEquals(2, prefs.getInt("peer-seed-rotation", -1))
        assertFalse(prefs.getBoolean("peer-limitLan", true))
    }

    @Test fun everySettingSurvivesExportImportAndResetThroughItsOwnStore() = offMain {
        assertEquals(defaults, DevicePreferences.read(context))
        assertEquals(defaults.keys, changed.keys)
        assertTrue(changed.none { (id, value) -> defaults[id] == value })
        val moved = PortableDevicePreferences.parse(PortableDevicePreferences.export(changed)) as PortableDevicePreferences.Parsed.Ok
        assertEquals(changed, moved.values)
        val results = DevicePreferences.apply(context, defaults, moved.values)
        assertEquals(emptyMap<String, Result>(), results.filterValues { it != Result.SAVED })
        assertEquals(changed, DevicePreferences.read(context))
        // The existing editors see the same values: there is no second copy.
        assertEquals(AppTheme.LIGHT, AppThemePreference.current)
        assertFalse(ChunksMedia.get(context).loadSettings().showArtwork)
        assertEquals(50100, LocalEngineHolder.peerTuningReview(context).saved.portLast)
        assertEquals(51413, LocalPeerListenPortStore(context).read())
        assertFalse(EnvironmentColourStore(context).showEnvironmentColours())
        assertEquals(io.github.gamesbyian.chunks.model.EnvironmentHue.BLUE, ColourChoices.state.hues[ColourRole.ACCENT])
        assertFalse(ColourChoices.state.ratio)
        assertEquals(false, FinishInOrderStore(context).categoryDefault(FinishOrderCategory.VIDEO))
        assertEquals(30, LocalRollingBudget.read(context).first.days)
        assertTrue(LocalEngineHolder.exchangeReview(context).blocked)
        val reset = DevicePreferences.apply(context, changed, defaults)
        // Turning VPN required off is left to its own control.
        assertEquals(mapOf("network.localVpnRequired" to Result.NOT_SAVED), reset.filterValues { it != Result.SAVED })
        assertEquals(defaults + ("network.localVpnRequired" to "on"), DevicePreferences.read(context))
    }

    @Test fun importedTransferConditionsKeepTheSavedActivityWindow() = offMain {
        val store = LocalTransferConditionStore(context)
        val window = LocalActivityWindow(java.time.ZoneId.of("UTC"), setOf(java.time.DayOfWeek.MONDAY),
            java.time.LocalTime.of(1, 0), java.time.LocalTime.of(2, 0))
        assertTrue(store.save(store.read(), LocalTransferConditions(activityWindow = window)))
        val reviewed = DevicePreferences.read(context)
        val results = DevicePreferences.apply(context, reviewed, mapOf("conditions.requireCharging" to "on"))
        assertEquals(mapOf("conditions.requireCharging" to Result.SAVED), results)
        assertEquals(LocalTransferConditions(requireCharging = true, activityWindow = window), store.read())
    }

    @Test fun importedNetworkLimitsAddOneKindAndKeepTheOthers() = offMain {
        val store = LocalNetworkSpeedLimitStore(context)
        val vpn = io.github.gamesbyian.chunks.engine.LocalRateLimits(2048, 0)
        assertTrue(store.save(LocalNetworkSpeedLimits(mapOf(LocalNetworkKind.VPN to vpn))))
        val reviewed = DevicePreferences.read(context)
        val id = "speed.network.metered.upload"
        assertEquals(mapOf(id to Result.SAVED), DevicePreferences.apply(context, reviewed, mapOf(id to "4096")))
        assertEquals(mapOf(LocalNetworkKind.VPN to vpn,
            LocalNetworkKind.METERED to io.github.gamesbyian.chunks.engine.LocalRateLimits(0, 4096)), store.read()?.caps)
    }

    @Test fun aRollingWarningEditKeepsWhatAnImportJustChanged() = offMain {
        DevicePreferences.apply(context, defaults, mapOf("downloads.rollingWarning" to "on",
            "downloads.rollingWarningDays" to "30", "downloads.rollingWarningMeteredOnly" to "all"))
        val limit = LocalDataBudgetPolicy.LIMITS.last()
        assertTrue(LocalRollingBudget.update(context) { it.copy(limit = limit) })
        assertEquals(LocalRollingBudget.Settings(true, 30, limit, false), LocalRollingBudget.read(context).first)
    }

    @Test fun aRefreshModeReviewedBeforeAnotherWriteCannotReplaceIt() {
        val saved = RemoteInventoryRefreshStore(context)
        val previous = saved.read()
        val next = RemoteInventoryRefresh.entries.first { it != previous }
        assertTrue(RemoteInventoryRefreshStore(context).saveReviewed(previous, next))
        assertFalse(saved.saveReviewed(previous, RemoteInventoryRefresh.THIRTY_SECONDS))
        assertEquals(next, saved.read())
    }

    @Test fun aValueChangedAfterReviewIsKept() = offMain {
        assertTrue(LocalPeerListenPortStore(context).save(0, 6000))
        assertEquals(mapOf("network.localListenPort" to Result.CHANGED),
            DevicePreferences.apply(context, defaults, mapOf("network.localListenPort" to "7000")))
        assertEquals(6000, LocalPeerListenPortStore(context).read())
        // One stale field does not carry the rest of its family along, or hold it back.
        DevicePreferences.apply(context, defaults, mapOf("peer.idleTimeout" to "200"))
        assertEquals(mapOf("peer.idleTimeout" to Result.CHANGED, "peer.dscp" to Result.SAVED),
            DevicePreferences.apply(context, defaults, mapOf("peer.idleTimeout" to "400", "peer.dscp" to "10")))
        assertEquals(200, LocalEngineHolder.peerTuningReview(context).saved.idleSeconds)
    }

    @Test fun valuesThatCannotStandTogetherAreRefusedWithoutLosingTheOthers() = offMain {
        val results = DevicePreferences.apply(context, defaults, mapOf("peer.pausedPeers" to "2000", "peer.runningPeers" to "1500", "peer.dscp" to "9"))
        assertEquals(1, results.values.count { it == Result.CONFLICT })
        assertEquals(2, results.values.count { it == Result.SAVED })
        val saved = LocalEngineHolder.peerTuningReview(context).saved
        assertEquals(9, saved.dscp)
        assertTrue(saved.pausedPeers <= saved.knownPeers)
    }

    @Test fun trackerChoicesKeepThisDevicesBootstrapAddressesAndNeverExportThem() = offMain {
        val review = LocalEngineHolder.trackerPolicy(context)
        assertTrue(LocalEngineHolder.changeTrackerPolicy(context, review, review.saved.copy(bootstrap = "8.8.8.8:6881")))
        val now = DevicePreferences.read(context)
        assertFalse(PortableDevicePreferences.export(now).contains("8.8.8.8"))
        assertEquals(mapOf("network.localTrackerPolicy" to Result.SAVED),
            DevicePreferences.apply(context, now, mapOf("network.localTrackerPolicy" to "1")))
        assertEquals("8.8.8.8:6881", LocalEngineHolder.trackerPolicy(context).saved.bootstrap)
    }

    @Test fun aPartialPreferenceComparisonReadsOnlyItsRegisteredValues() = offMain {
        val keys = setOf("settings.unknown", "peer.dscp", "network.localListenPort")
        assertEquals(defaults.filterKeys { it in keys }, DevicePreferences.read(context, keys))
        assertTrue(DevicePreferences.read(context, emptySet()).isEmpty())
    }

    @Test fun aStaleOwnerDoesNotAuthorizeAWriteOrReopenItForAReceipt() = offMain {
        var reads = 0
        val owner = PreferenceOwner(
            effect = "", read = {
                reads++
                true
            },
            refuses = { _, _ -> error("An unchanged destination needs no admission") },
            save = { _, _, _ -> error("A stale review cannot be written") }
        )
        val field = DevicePreference(owner, SettingsRegistry.localDht, false, PreferenceCodec.switch, { it }, { _, on -> on })
        val result = DevicePreferences.apply(context, owner, listOf(field), mapOf(field.id to "off"), mapOf(field.id to "on"))
        assertEquals(mapOf(field.id to Result.CHANGED), result)
        assertEquals(1, reads)
    }

    @Test fun cancellationBeforeAnOwnerStartsLeavesItsPreferenceUntouched() = offMain {
        val key = "peer.dscp"
        val before = DevicePreferences.read(context, setOf(key))
        coroutineScope {
            launch {
                cancel()
                DevicePreferences.apply(context, before, mapOf(key to "10"))
            }.join()
        }
        assertEquals(before, DevicePreferences.read(context, setOf(key)))
    }

    @Test fun aTargetWithoutAnObservedReviewCannotWrite() = offMain {
        val owner = PreferenceOwner<Int>("", { -1 }) { _, _, _ -> error("An unread field cannot be written") }
        val field = DevicePreference(owner, SettingsRegistry.localDht, 0, PreferenceCodec.number(0..1),
            { it }, { _, next -> next })
        val result = DevicePreferences.apply(context, owner, listOf(field), emptyMap(), mapOf(field.id to "1"))
        assertEquals(mapOf(field.id to Result.NOT_SAVED), result)
    }

    @Test fun aFailedSaveIsNeverReportedAsSavedAndALiveOneIsUnconfirmed() = offMain {
        fun result(live: Boolean, keepsNewValue: Boolean, saves: Boolean): Result {
            var stored = false
            val owner = PreferenceOwner<Boolean>("", { stored }, live) { _, _, target ->
                if (saves || keepsNewValue) stored = target
                saves
            }
            val field = DevicePreference(owner, SettingsRegistry.localDht, false, PreferenceCodec.switch, { it }, { _, on -> on })
            return runBlocking { DevicePreferences.apply(context, owner, listOf(field), mapOf(field.id to "off"), mapOf(field.id to "on")) }
                .getValue(field.id)
        }
        assertEquals(Result.SAVED, result(live = true, keepsNewValue = true, saves = true))
        assertEquals(Result.UNCONFIRMED, result(live = false, keepsNewValue = true, saves = false))
        assertEquals(Result.UNCONFIRMED, result(live = true, keepsNewValue = false, saves = false))
        assertEquals(Result.NOT_SAVED, result(live = false, keepsNewValue = false, saves = false))
    }

    @Test fun openEditorsStartAgainFromTheImportedValues() {
        rule.setContent { Column { ReloadedAfterPreferenceChange { LocalSpeedLimits() } } }
        offMain { DevicePreferences.apply(context, defaults, mapOf("speed.localDownload" to "512000", "speed.localUpload" to "102400")) }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("500").fetchSemanticsNodes().size == 1 &&
            rule.onAllNodesWithText("100").fetchSemanticsNodes().size == 1 }
    }

    @Test fun damagedForeignAndOutOfRangeTextIsNamedAndNeverUsed() {
        fun refused(text: String) = PortableDevicePreferences.parse(text) is PortableDevicePreferences.Parsed.Refused
        val header = PortableDevicePreferences.HEADER
        assertTrue(refused(""))
        assertTrue(refused("Chunks settings\npeer.dscp=1"))
        assertTrue(refused("Chunks device preferences v2\npeer.dscp=1"))
        assertTrue(refused("$header\npeer.dscp=1\npeer.dscp=2"))
        assertTrue(refused("$header\nnot a setting"))
        assertTrue(refused("$header\n" + "x".repeat(PortableDevicePreferences.MAX_CHARS)))
        val mixed = PortableDevicePreferences.parse(listOf(header, "peer.dscp=64", "peer.idleTimeout=0200", "peer.portFirst=5000-5001",
            "queue.slots.checking=0", "queue.slots.seeds=10001", "downloads.rollingWarningDays=8", "downloads.finishInOrder.audio=yes",
            "network.localPeerTransports=0/ALLOW", "network.localTrackerPolicy=64", "speed.localUpload=1000", "future.setting=1", "network.localDht=on")
            .joinToString("\r\n")) as PortableDevicePreferences.Parsed.Ok
        assertEquals(mapOf("network.localDht" to "on"), mixed.values)
        assertEquals(1, mixed.unknown)
        assertEquals(10, mixed.unusable.size)
    }

    @Test fun onlyChosenDifferencesChangeAndOnlyAfterConfirmation() {
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { DevicePreferencesPanel() } }
        fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        rule.onNodeWithText("Import device preferences").performScrollTo().performClick()
        rule.onNodeWithText("Or paste device preferences").performTextInput(
            PortableDevicePreferences.export(mapOf("network.localDht" to "on", "network.localWebSeedLimit" to "9", "peer.dscp" to "1")))
        rule.onNodeWithText("Compare preferences").performScrollTo().performClick()
        rule.waitUntil(5_000) { shown("2 settings differ, 1 are the same.") }
        assertFalse(shown("Review "))
        rule.onNodeWithTag("$DEVICE_PREFERENCES_TAG.network.localWebSeedLimit").performScrollTo().performClick()
        rule.onNodeWithText("Review 1 selected").performScrollTo().performClick()
        assertEquals(3, LocalEngineHolder.webSeedReview(context).saved)
        rule.onNodeWithText("Change selected settings").performScrollTo().performClick()
        rule.waitUntil(5_000) { shown("Web seed connections · Saved.") && shown("1 setting differs") }
        assertEquals(9, LocalEngineHolder.webSeedReview(context).saved)
        assertFalse(LocalEngineHolder.dhtPreferred(context))
        rule.onNodeWithText("Compare with defaults").performScrollTo().performClick()
        rule.waitUntil(5_000) { shown("Default: 3") }
        rule.onNodeWithText("Now: 9").assertIsDisplayed()
    }
}
