package io.github.gamesbyian.chunks.l10n

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.content.Context
import io.github.gamesbyian.chunks.FINISH_ORDER_USER_PAUSE
import io.github.gamesbyian.chunks.LanguageImport
import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.PortableNativeSettings
import io.github.gamesbyian.chunks.RemoteStandingCopies
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.StandingDownloadNotices
import io.github.gamesbyian.chunks.TorrentLinkCheck
import io.github.gamesbyian.chunks.TransferObservationHistoryStore
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.media.MediaManagerCheckResult
import io.github.gamesbyian.chunks.media.MediaManagerConnectionCheck
import io.github.gamesbyian.chunks.media.MediaManagerKind
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.ObservedTransferState
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentDestinationProblem
import io.github.gamesbyian.chunks.rpc.rTorrentAddDestinationProblem
import io.github.gamesbyian.chunks.shownSuspension
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** A valid pack can say anything, and the language can change at any time. Neither may change what Chunks does or saves. */
@RunWith(RobolectricTestRunner::class)
class LanguageDecisionsTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    /** Every fixed message says what the next one means, so that any choice made by shown text goes wrong. */
    private val swapped by lazy {
        val fixed = LanguageImport.catalog(context).entries.filterValues { it.pattern == null }.toSortedMap().toList()
        InstalledLanguage("custom-swapped", "Swapped", null, false,
            fixed.mapIndexed { i, (id, _) -> id to fixed[(i + 1) % fixed.size].second.english }.toMap(), MessageNumbers.English)
    }
    private val languages by lazy { listOf(null, swapped, null) }
    private fun <T> inEach(read: () -> T): List<T> = languages.map { ActiveLanguage.chosen = it; read() }

    @After fun english() { ActiveLanguage.chosen = null }

    @Test fun typedOutcomesAreTheSameInEveryLanguage() {
        assertEquals(1, inEach { (TorrentLinkCheck.inspect("https://u:p@example.com/a.torrent") as TorrentLinkCheck.Problem).kind }.distinct().size)
        assertEquals(1, inEach { (TorrentLinkCheck.inspect("http://example.com/a.torrent") as TorrentLinkCheck.Problem).kind }.distinct().size)
        assertEquals(List(3) { RTorrentDestinationProblem.SEGMENTS }, inEach { rTorrentAddDestinationProblem("/a/../b") })
        assertEquals(List(3) { true }, inEach { (MagnetDraftCheck.inspect("magnet:?xt=urn:btmh:1220" + "a".repeat(64)) as MagnetDraftCheck.Problem).v2Only })
    }

    @Test fun aServersOwnNameIsNeverComparedWithATranslation() {
        fun check() = runBlocking {
            var calls = 0
            MediaManagerConnectionCheck(MediaManagerKind.SONARR, ServiceHttp { _, _ ->
                when (++calls) {
                    1 -> 401 to byteArrayOf()
                    2 -> 200 to """{"appName":"Sonarr","version":"4.0.20.3014"}""".toByteArray()
                    else -> 200 to "[]".toByteArray()
                }
            }).read("https://media.example/sonarr", "0123456789abcdef0123456789abcdef")
        }
        assertEquals(List(3) { MediaManagerCheckResult.Checked("4.0.20.3014", 0, 0, 0) }, inEach { check() })
    }

    @Test fun savedChangesStayReadableWhenTheLanguageChanges() {
        var now = 1_000_000L
        val hash = "12".repeat(20)
        fun store() = TransferObservationHistoryStore(context) { now }
        assertNotNull(store().edit("account", hash, null, TransferObservationHistoryStore.Edit.ENABLE))
        val on = ObservedTransferState(true, false, false, false, false)
        inEach {
            now++
            val seen = TransferChangeRecord.differences(on, on.copy(started = false)).map { ObservedChange(now, it) }
            assertNotNull(store().observe("account", hash, now, seen))
        }
        ActiveLanguage.chosen = swapped
        val kept = store().observe("account", hash, null, emptyList())!!.changes
        assertEquals(List(3) { "Stopped" }, kept.map { it.text })
        assertNotEquals("Stopped", kept.first().shown)
    }

    @Test fun savedNotesKeepTheirMeaningAndAreShownInTheChosenLanguage() {
        val refused = RemoteStandingCopies.TARGET_REFUSED
        val rule = RemoteStandingCopies.Rule("studio", "b", "/data", "x", unmetered = false, charging = false,
            stopped = true, note = refused.english)
        val saved = inEach { RemoteStandingCopies.encode(listOf(rule)).toString() }
        assertEquals(1, saved.distinct().size)
        ActiveLanguage.chosen = swapped
        assertEquals(refused.english, RemoteStandingCopies.decode(org.json.JSONObject(saved[0])).single().note)
        assertEquals(refused.text, RemoteStandingCopies.shown(rule))
        assertNotEquals(refused.english, refused.text)

        val policy = FinishInOrderPlanner.Policy(FinishInOrderPlanner.Mode.BALANCED,
            listOf(FinishInOrderPlanner.OrderedFile(0, "a", 1), FinishInOrderPlanner.OrderedFile(1, "b", 1)), 1)
        val paused = FinishInOrderRecord(policy, suspendedReason = FINISH_ORDER_USER_PAUSE.english)
        assertEquals(1, inEach { paused.encode() }.distinct().size)
        ActiveLanguage.chosen = swapped
        assertEquals(FINISH_ORDER_USER_PAUSE.text, paused.shownSuspension())
        assertEquals("unknown text", paused.copy(suspendedReason = "unknown text").shownSuspension())
    }

    @Test fun suggestedRuleNamesAndCopiedFieldsDoNotDependOnTheLanguage() {
        val rule = LocalCompletionWatches.Rule(LocalCompletionWatches.Rule.SUGGESTED_NAME, requireWifi = true)
        assertEquals(List(3) { true }, inEach { StandingDownloadNotices.supported(rule) })
        ActiveLanguage.chosen = swapped
        assertNotEquals(rule.name, LocalCompletionWatches.Rule.shownName(rule.name))
        assertEquals("Mine", LocalCompletionWatches.Rule.shownName("Mine"))
        val text = inEach { PortableNativeSettings.export(PortableNativeSettings.Client.QBITTORRENT_TRANSFER,
            QBittorrentClient.CapDirection.entries.associate { it.wire to 1024L }) }
        assertEquals(1, text.map { it.lines().filter { line -> "=" in line } }.distinct().size)
        for (language in languages) {
            ActiveLanguage.chosen = language
            text.forEach { assertEquals(mapOf("upload" to 1024L, "download" to 1024L),
                PortableNativeSettings.parse(PortableNativeSettings.Client.QBITTORRENT_TRANSFER, it)) }
        }
    }

    @Test fun theBuiltInTextThatIsSavedIsNotReworded() {
        assertEquals(listOf("Started", "Stopped", "Waiting for metadata again", "Metadata received", "Checking data on disk began",
            "Checking data on disk ended", "Completed", "No longer complete", "Client reported an error", "Error cleared"),
            TransferChangeRecord.Change.entries.map { it.saved })
        assertEquals("Finish in Order paused by you.", FINISH_ORDER_USER_PAUSE.english)
        assertEquals("The client did not confirm the upload limit.", io.github.gamesbyian.chunks.seeding.CAP_UNCONFIRMED.english)
        assertEquals("The server that gets the copies refused the sign-in. Enter its password again.", RemoteStandingCopies.TARGET_REFUSED.english)
        assertEquals("Enter the password of the server that gets the copies.", RemoteStandingCopies.TARGET_PASSWORD_NEEDED.english)
        assertEquals("The saved client now points at a different address or account. Stop this rule and set it up again.",
            RemoteStandingCopies.CLIENT_CHANGED.english)
        assertTrue(LocalCompletionWatches.Rule.DEFAULT.name == "Selected files completion")
    }
}
