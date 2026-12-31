package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.BandwidthEditOutcome
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O043: a normal limit for a chosen time goes back once, and only if it is still the one Chunks set. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class TimedLimitsTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val profile = RememberedRemoteProtocolProfiles.Profile(
        RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, "https://seedbox.example/", "user", null).value,
        RemoteBackendKind.QBITTORRENT, "Seedbox", RemoteCredentials("https://seedbox.example/", "user", "pass"), null, 1000L)
    private val target = TimedSwitchTarget(profile.id, CompletionHandoff.clientBinding(profile))
    private val store = TimedLimits.Store(context)
    private var now = 1_000_000L
    private val hour = 60 * 60_000L

    @Test fun failedPreferenceCommitFencesEvenAReopenedTimedStore() {
        val backing = context.getSharedPreferences("timed-durability-fixture", android.content.Context.MODE_PRIVATE)
        var fail = false
        val prefs = object : android.content.SharedPreferences by backing {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = backing.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?): android.content.SharedPreferences.Editor =
                        apply { editor.putString(key, value) }
                    override fun clear(): android.content.SharedPreferences.Editor = apply { editor.clear() }
                    override fun commit(): Boolean = editor.commit() && !fail
                }
            }
        }
        val fixture = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
        val saved = TimedLimits.Timed(target.profileId, target.binding, BandwidthField.DOWNLOAD,
            BandwidthTarget.Limit(2048), BandwidthTarget.Unlimited, now)
        val first = TimedLimits.Store(fixture)
        assertTrue(first.put(saved))
        fail = true
        assertFalse(first.replace(saved, saved.copy(sent = true)))
        assertTrue(requireNotNull(backing.getString("limits", null)).contains("\"sent\":true"))
        val reopened = TimedLimits.Store(fixture)
        assertNull(reopened.limitsOrNull())
        assertFalse(reopened.put(saved))
        assertFalse(reopened.reset())
        fail = false
        assertTrue(reopened.reset())
        assertEquals(emptyList<TimedLimits.Timed>(), reopened.limitsOrNull())
    }

    private class Client(var value: NativeBandwidth) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        var writes = 0
        var down = false
        var loseReply = false
        override suspend fun nativeBandwidth(): NativeBandwidth { if (down) throw IOException("down"); return value }
        override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
            writes++
            val limit = if (target is BandwidthTarget.Limit) NativeBandwidth.Limit(true, target.bytesPerSecond) else NativeBandwidth.Limit(false, 0)
            value = if (field == BandwidthField.DOWNLOAD) value.copy(download = limit) else value.copy(upload = limit)
            if (loseReply) throw IOException("reset")
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = emptyList<ClientTorrent>()
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: io.github.gamesbyian.chunks.rpc.ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private val free = NativeBandwidth(NativeBandwidth.Limit(false, 0), NativeBandwidth.Limit(true, 4096), null, 1024)

    @Before fun reset() { assertTrue(store.reset()); assertTrue(TemporarySpeedMode.Store(context).reset()) }

    private fun set(client: Client, bytes: Long, millis: Long?, field: BandwidthField = BandwidthField.DOWNLOAD) = runBlocking {
        val before = client.value
        val limit = BandwidthTarget.Limit(bytes)
        val outcome = ClientBandwidthEditor(client, 1, 0).apply(before, field, limit)
        assertTrue(outcome is BandwidthEditOutcome.Verified)
        TimedLimits.record(context, target, field, before, limit, millis, outcome, now)
    }

    private fun pass(client: Client, saved: List<RememberedRemoteProtocolProfiles.Profile> = listOf(profile)) = runBlocking {
        TemporarySpeedMode.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { false }, now = { now })
    }

    @Test fun theEarlierLimitComesBackOnceWhenTheTimeIsUp() {
        val client = Client(free)
        assertNull(set(client, 102_400, hour))
        now += hour - 1
        pass(client)
        assertEquals(1, client.writes)
        now += 1
        pass(client)
        assertEquals(2, client.writes)
        assertEquals(free, client.value)
        assertEquals("The earlier limit is back.", store.results().single().text)
        now += 10 * hour
        pass(client)
        assertEquals(2, client.writes)
    }

    @Test fun aSecondTimedLimitStillGoesBackToTheFirstOne() {
        val client = Client(free)
        set(client, 102_400, hour)
        set(client, 51_200, hour)
        assertEquals(BandwidthTarget.Unlimited, store.limitsOrNull()!!.single().earlier)
        // A later change without a time is the person's own, so nothing goes back.
        set(client, 10_240, null)
        assertTrue(store.limitsOrNull()!!.isEmpty())
    }

    @Test fun anEarlierLimitTheClientCannotTakeBackGetsNoEnd() {
        val client = Client(free.copy(download = NativeBandwidth.Limit(true, 1500)))
        assertTrue(set(client, 102_400, hour)!!.startsWith("The earlier limit cannot be set again"))
        assertTrue(store.limitsOrNull()!!.isEmpty())
    }

    @Test fun aLimitSomeoneChangedIsLeftAloneAndAnUnreachableClientWaits() {
        val client = Client(free)
        set(client, 102_400, hour)
        now += hour
        client.down = true
        pass(client)
        assertEquals(now + TemporarySpeedMode.RETRY_MS, store.limitsOrNull()!!.single().nextTryMillis)
        client.down = false
        client.value = client.value.copy(download = NativeBandwidth.Limit(true, 2048))
        now += TemporarySpeedMode.RETRY_MS
        pass(client)
        assertEquals(1, client.writes)
        assertTrue(store.results().single().text.startsWith("The limit changed since"))
    }

    @Test fun aLostReplyIsSettledByAReadAndAnotherAccountIsNeverChanged() {
        val client = Client(free)
        set(client, 102_400, hour)
        client.loseReply = true
        now += hour
        pass(client)
        assertEquals(2, client.writes)
        now += TemporarySpeedMode.RETRY_MS
        pass(client)
        assertEquals(2, client.writes)
        assertEquals("The earlier limit is back.", store.results().single().text)
        client.loseReply = false
        set(client, 102_400, hour)
        now += hour
        pass(client, listOf(profile.copy(credentials = RemoteCredentials("https://seedbox.example/", "other", "pass"))))
        assertEquals(3, client.writes)
        assertTrue(store.results().single().text.startsWith("This client changed"))
    }

    @Test fun endingALimitDoesNotEndATimedSwitchToAlternativeLimits() {
        val client = Client(free.copy(alternate = NativeBandwidth.Alternate(true, 1024, 1024, true)))
        set(client, 102_400, hour)
        val modes = TemporarySpeedMode.Store(context)
        assertTrue(modes.put(TemporarySpeedMode.Override(target.profileId, target.binding, now + 3 * hour, client.value)))
        now += hour
        pass(client)
        assertEquals(client.value, modes.overridesOrNull()!!.single().expected)
    }

    @Test fun rTorrentLimitsAreLeftToItsOwnLoop() = runBlocking {
        val client = Client(free)
        val limit = BandwidthTarget.Limit(102_400)
        client.value = free.copy(download = NativeBandwidth.Limit(true, 102_400))
        assertTrue(store.put(TimedLimits.Timed("rt", "rt", BandwidthField.DOWNLOAD, limit, BandwidthTarget.Unlimited, now)))
        pass(client, emptyList())
        assertEquals("the shared Android job leaves it alone", 1, store.limitsOrNull()!!.size)
        assertFalse(TimedLimits.tickRTorrent(context, "other", { true }, client, now))
        assertFalse(TimedLimits.tickRTorrent(context, "rt", { false }, client, now))
        now += TemporarySpeedMode.RETRY_MS
        assertTrue(TimedLimits.tickRTorrent(context, "rt", { true }, client, now))
        assertEquals(free, client.value)
    }

    /** aria2 1.37.0 from CHUNKS_INTEROP_ARIA2_URL/SECRET, through the same client the Android job creates. */
    @Test fun aLiveAria2LimitGoesBackAndAChangedOneIsLeftAlone() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        org.junit.Assume.assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val saved = AdditionalFeedRig.profile(RemoteBackendKind.ARIA2,
            RemoteCredentials(url, "", System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()))
        val here = TimedSwitchTarget(saved.id, CompletionHandoff.clientBinding(saved))
        val client = requireNotNull(OverallRateClient.of(saved))
        val start = requireNotNull(client.nativeBandwidth())
        suspend fun limit(bytes: Long, millis: Long?) {
            val before = requireNotNull(client.nativeBandwidth())
            val wanted = if (bytes == 0L) BandwidthTarget.Unlimited else BandwidthTarget.Limit(bytes)
            val outcome = ClientBandwidthEditor(client).apply(before, BandwidthField.DOWNLOAD, wanted)
            assertTrue("$outcome", outcome is BandwidthEditOutcome.Verified)
            assertNull(TimedLimits.record(context, here, BandwidthField.DOWNLOAD, before, wanted, millis, outcome, now))
        }
        suspend fun job() = TemporarySpeedMode.runOnce(context, profiles = { listOf(saved) }, locked = { false }, now = { now })
        try {
            limit(123_457, hour)
            now += hour
            job()
            assertEquals(start, client.nativeBandwidth())
            assertEquals("The earlier limit is back.", store.results().single().text)
            limit(123_457, hour)
            ClientBandwidthEditor(client).apply(requireNotNull(client.nativeBandwidth()), BandwidthField.DOWNLOAD, BandwidthTarget.Limit(77_777))
            now += hour
            job()
            assertEquals(77_777L, client.nativeBandwidth()?.download?.bytesPerSecond)
            assertEquals("The limit changed since, so it was left as it is.", store.results().single().text)
            println("CHUNKS_ARIA2_TIMED_LIMIT: restored=true changed_left_alone=true")
        } finally {
            val now = requireNotNull(client.nativeBandwidth())
            ClientBandwidthEditor(client).apply(now, BandwidthField.DOWNLOAD,
                if (start.download.enabled) BandwidthTarget.Limit(start.download.bytesPerSecond) else BandwidthTarget.Unlimited)
        }
    }

    @Test fun theTimeIsChosenInTheReviewAndTheLimitCanBeKept() {
        val client = Client(free)
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            NativeBandwidthSettings("Seedbox", "qBittorrent", null, ClientBandwidthEditor(client, 1, 0), timed = target) {
                BandwidthReading.Configured(client.nativeBandwidth())
            }
        } } }
        fun wait(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        wait("Change download limit")
        rule.onNodeWithText("Change download limit").performScrollTo().performClick()
        rule.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("100")
        rule.onNodeWithText("Review limit").performScrollTo().performClick()
        rule.onNodeWithText("For 1 hour, then the earlier limit").performScrollTo().performClick()
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        wait("The download limit goes back to no limit after")
        assertEquals(NativeBandwidth.Limit(true, 102_400), client.value.download)
        rule.onNodeWithText("Keep this download limit").performScrollTo().performClick()
        rule.waitUntil(10_000) { store.limitsOrNull()!!.isEmpty() }
        assertEquals(1, client.writes)
    }
}
