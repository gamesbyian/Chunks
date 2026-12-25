package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.BandwidthEditOutcome
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O040/F05.07: a client's limit follows this device's state only as a lease that always goes back the read-first way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2000dp-xxhdpi")
class PhoneSpeedRulesTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store = TimedLimits.Store(context)
    private val rules = PhoneSpeedRules.Store(context)
    private var now = 1_000_000L
    private val profile = saved(RemoteBackendKind.DELUGE, "https://seedbox.example/", "", "pass", "ab".repeat(16))
    private val target = target(profile)
    private val wifi = DeviceTransferConditions(true, true, false, 50)
    private val away = DeviceTransferConditions(false, false, false, 50)

    private fun saved(kind: RemoteBackendKind, url: String, user: String, pass: String, host: String? = null) =
        RememberedRemoteProtocolProfiles.Profile(RemoteBackendIdentity.of(kind, url, user, host).value, kind, "Seedbox",
            RemoteCredentials(url, user, pass), host, 1000L)
    /** As the limits page gets it: an rTorrent ID already names its server and account. */
    private fun target(p: RememberedRemoteProtocolProfiles.Profile) = TimedSwitchTarget(p.id,
        if (p.backend == RemoteBackendKind.RTORRENT) p.id else CompletionHandoff.clientBinding(p))

    private class Client(var value: NativeBandwidth) : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        val writes = mutableListOf<Pair<BandwidthField, BandwidthTarget>>()
        var down = false
        var loses = false
        override suspend fun nativeBandwidth(): NativeBandwidth? = if (down) throw IOException("down") else value
        override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
            writes += field to target
            if (loses) throw IOException("reset")
            val limit = (target as? BandwidthTarget.Limit)?.let { NativeBandwidth.Limit(true, it.bytesPerSecond) } ?: NativeBandwidth.Limit(false, 0)
            value = if (field == BandwidthField.DOWNLOAD) value.copy(download = limit) else value.copy(upload = limit)
        }
    }

    private fun limit(rate: Long?) = NativeBandwidth.Limit(rate != null, rate ?: 0)
    private fun client(down: Long? = null) = Client(NativeBandwidth(limit(down), limit(51_200), null, 1024))
    private fun phoneRule(rate: Long = 102_400, of: TimedSwitchTarget = target) =
        PhoneSpeedRules.Rule(of.profileId, of.binding, BandwidthField.DOWNLOAD, PhoneSpeedRules.While.WIFI, rate)
    private fun state() = rules.rulesOrNull()!!.single().state

    @Before fun clear() { assertTrue(store.reset()); assertTrue(rules.reset()); assertTrue(TemporarySpeedMode.Store(context).reset()) }

    private fun phone(client: TorrentClient, phone: DeviceTransferConditions, of: TimedSwitchTarget = target) = runBlocking {
        val due = PhoneSpeedRules.due(context, of.profileId, phone, now)
        PhoneSpeedRules.tick(context, of.profileId, of.binding, { true }, { client }, { phone }, { now })
            .also { assertTrue("nothing changes unless it was due", due || !it.changed && !it.sent) }
    }
    private fun pass(client: TorrentClient, of: RememberedRemoteProtocolProfiles.Profile = profile) = runBlocking {
        if (of.backend == RemoteBackendKind.RTORRENT) TimedLimits.tickRTorrent(context, of.id, { true }, client, now)
        else TemporarySpeedMode.runOnce(context, profiles = { listOf(of) }, clientFor = { client }, locked = { false }, now = { now })
    }
    private fun set(client: TorrentClient, rate: Long) = runBlocking {
        val reviewed = client.nativeBandwidth()!!
        val to = BandwidthTarget.Limit(rate)
        val outcome = ClientBandwidthEditor(client, 10, 200).apply(reviewed, BandwidthField.DOWNLOAD, to)
        assertTrue("$outcome", outcome is BandwidthEditOutcome.Verified)
        TimedLimits.record(context, target, BandwidthField.DOWNLOAD, reviewed, to, null, outcome, now)
    }

    @Test fun aRuleHoldsTheLimitOnlyWhileThePhonesStateLastsAndChunksKeepsRenewingIt() {
        val client = client(down = 512_000)
        assertTrue(rules.put(phoneRule()))
        phone(client, away)
        phone(client, DeviceTransferConditions(null, null, null, null))
        assertEquals("nothing off Wi-Fi or when Android does not say", 0, client.writes.size)
        assertTrue(phone(client, wifi).sent)
        assertEquals(102_400L, client.value.download.bytesPerSecond)
        assertEquals("an unchanged state needs no pass", false, PhoneSpeedRules.due(context, target.profileId, wifi, now))
        repeat(4) {
            now += PhoneSpeedRules.LEASE_MS * 2 / 3
            assertEquals("a renewal sends nothing", PhoneSpeedRules.Pass(changed = true, sent = false), phone(client, wifi))
            pass(client)
        }
        assertEquals("renewed without another change", 1, client.writes.size)
        assertTrue(phone(client, away).changed)
        pass(client)
        assertEquals(512_000L, client.value.download.bytesPerSecond)
        assertEquals(PhoneSpeedRules.State.IDLE, state())

        phone(client, wifi)
        now += PhoneSpeedRules.LEASE_MS
        pass(client)
        assertEquals("Chunks was closed: the background check puts it back", 512_000L, client.value.download.bytesPerSecond)
        phone(client, wifi)
        assertEquals("open again on Wi-Fi", 102_400L, client.value.download.bytesPerSecond)
        assertTrue(PhoneSpeedRules.remove(context, rules.rulesOrNull()!!.single()))
        now = maxOf(now, store.limitsOrNull()!!.single().nextTryMillis)
        pass(client)
        assertEquals(512_000L, client.value.download.bytesPerSecond)
        assertEquals(6, client.writes.size)
    }

    @Test fun aRuleNeverRaisesALimitNorFightsThePersonAndRecoversALostReply() {
        val low = client(down = 51_200)
        rules.put(phoneRule())
        phone(low, wifi); phone(low, wifi)
        assertEquals(0, low.writes.size)
        assertEquals(PhoneSpeedRules.State.WAITING, state())

        val client = client()
        rules.put(phoneRule())
        phone(client, wifi)
        assertNull(set(client, 204_800))
        assertEquals(PhoneSpeedRules.State.WAITING, state())
        repeat(3) { now += PhoneSpeedRules.LEASE_MS; phone(client, wifi); pass(client) }
        assertEquals("the person's own limit stays", 204_800L, client.value.download.bytesPerSecond)
        assertEquals(2, client.writes.size)
        phone(client, away)
        assertEquals(PhoneSpeedRules.State.IDLE, state())

        client.loses = true
        phone(client, wifi)
        client.loses = false
        assertEquals("the way back was saved before the request", BandwidthTarget.Limit(204_800), store.limitsOrNull()!!.single().earlier)
        client.value = client.value.copy(download = limit(102_400))
        phone(client, away)
        pass(client)
        assertEquals("the lost change did arrive and is put right", 204_800L, client.value.download.bytesPerSecond)

        client.down = true
        assertTrue(runCatching { phone(client, wifi) }.isFailure)
        assertEquals(PhoneSpeedRules.State.IDLE, state())
        assertTrue(store.limitsOrNull()!!.isEmpty())
    }

    @Test fun aRuleLeavesATimedLimitAloneAndIgnoresAnotherAccount() {
        val client = client(down = 512_000)
        assertTrue(store.put(TimedLimits.Timed(target.profileId, target.binding, BandwidthField.DOWNLOAD,
            BandwidthTarget.Limit(256_000), BandwidthTarget.Limit(512_000), now + 60_000)))
        rules.put(phoneRule())
        assertFalse(phone(client, wifi).changed)
        assertTrue(store.reset())
        rules.put(phoneRule(of = target.copy(binding = "another account")))
        runBlocking { PhoneSpeedRules.tick(context, target.profileId, target.binding, { true }, { client }, { wifi }, { now }) }
        assertEquals(0, client.writes.size)
    }

    @Test fun aRuleIsAddedShownAndRemovedWithTheLimits() {
        val client = client()
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            NativeBandwidthSettings("Seedbox", "Deluge", null, ClientBandwidthEditor(client, 2, 0), timed = target) {
                BandwidthReading.Configured(client.nativeBandwidth()!!)
            }
        } } }
        fun wait(text: String) = rule.waitUntil(10_000) { rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        wait("Add a device rule")
        rule.onNodeWithText("Add a device rule").performScrollTo().performClick()
        rule.onNodeWithText("charging").performScrollTo().performClick()
        rule.onNodeWithText("Limit for the device rule (KiB/s)").performScrollTo().performTextInput("100")
        rule.onNodeWithText("Save device rule").performScrollTo().performClick()
        wait("While this device is charging: download limit")
        assertEquals(PhoneSpeedRules.While.CHARGING, rules.rulesOrNull()!!.single().during)
        rule.onNodeWithText("Remove download limit rule").performScrollTo().performClick()
        rule.waitUntil(10_000) { rules.rulesOrNull()!!.isEmpty() }
        assertEquals("saving a rule changes nothing by itself", 0, client.writes.size)
    }

    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()

    private fun live(kind: RemoteBackendKind) = runBlocking {
        assumeTrue(env(kind, "URL").isNotEmpty())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val host = if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() } else null
        val real = saved(kind, credentials.endpoint, credentials.username, credentials.password, host)
        val where = target(real)
        val client = if (kind == RemoteBackendKind.RTORRENT) RTorrentClientAdapter(RTorrentRemote(credentials))
            else RemoteTorrentClients.create(kind, credentials, host)
        val before = client.nativeBandwidth()!!
        val rate = 222 * (before.nativeStepBytes ?: 1024L)
        try {
            assertTrue(rules.put(phoneRule(rate, where)))
            assertTrue(phone(client, wifi, where).sent)
            assertEquals(BandwidthTarget.Limit(rate), TimedLimits.targetOf(client.nativeBandwidth()!!.download))
            assertTrue(phone(client, away, where).changed)
            pass(client, real)
            val after = client.nativeBandwidth()!!
            assertEquals(TimedLimits.targetOf(before.download), TimedLimits.targetOf(after.download))
            assertEquals(before.upload, after.upload)
            assertTrue(store.limitsOrNull()!!.isEmpty())
            println("CHUNKS_PHONE_RULE: $kind held=read_back ended=read_back upload=unchanged")
        } finally {
            val left = client.nativeBandwidth()!!
            val was = TimedLimits.targetOf(before.download)
            if (TimedLimits.targetOf(left.download) != was) ClientBandwidthEditor(client).apply(left, BandwidthField.DOWNLOAD, was)
        }
    }

    @Test fun liveRTorrent() = live(RemoteBackendKind.RTORRENT)
    @Test fun liveQBittorrent() = live(RemoteBackendKind.QBITTORRENT)
    @Test fun liveTransmission() = live(RemoteBackendKind.TRANSMISSION)
    @Test fun liveDeluge() = live(RemoteBackendKind.DELUGE)

    /** aria2 and BiglyBT hold a device rule through the same client that the running app gives them. */
    @Test fun aLiveAria2OrBiglyBtRuleHoldsAndGoesBack() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
        val clients = listOfNotNull(
            (RemoteBackendKind.ARIA2 to RemoteCredentials(env("ARIA2_URL"), "", env("ARIA2_SECRET"))).takeIf { env("ARIA2_URL").isNotBlank() },
            (RemoteBackendKind.BIGLYBT to RemoteCredentials(env("BIGLYBT_URL"), env("BIGLYBT_USER"), env("BIGLYBT_PASS")))
                .takeIf { env("BIGLYBT_URL").isNotBlank() })
        assumeTrue("Only with an explicitly configured real client", clients.isNotEmpty())
        for ((kind, credentials) in clients) {
            clear()
            val saved = AdditionalFeedRig.profile(kind, credentials)
            val here = TimedSwitchTarget(saved.id, CompletionHandoff.clientBinding(saved))
            fun client() = requireNotNull(OverallRateClient.of(saved))
            val start = requireNotNull(client().nativeBandwidth())
            assertTrue(rules.put(phoneRule(of = here)))
            assertTrue("$kind", phone(client(), wifi, here).sent)
            assertEquals(102_400L, client().nativeBandwidth()?.download?.bytesPerSecond)
            phone(client(), away, here)
            TemporarySpeedMode.runOnce(context, profiles = { listOf(saved) }, clientFor = { client() }, locked = { false }, now = { now })
            assertEquals(start, client().nativeBandwidth())
            assertEquals(PhoneSpeedRules.State.IDLE, state())
            println("CHUNKS_DEVICE_RULE: $kind held=true restored=true")
        }
    }
}
