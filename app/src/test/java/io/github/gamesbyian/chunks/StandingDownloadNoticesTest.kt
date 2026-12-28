package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.StandingDownloadRule.Reading
import io.github.gamesbyian.chunks.StandingDownloadRule.Result
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import io.github.gamesbyian.chunks.media.CompletionHandoff
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2000dp")
class StandingDownloadNoticesTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val store = StandingDownloadNotices
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val posts = mutableListOf<Int>()
    private val later = System.currentTimeMillis() + 60_000

    private fun running(hash: Char = 'a', added: Long = 1_000L) = LocalTransferStatus(
        infoHash = hash.toString().repeat(40), name = "Private title", state = LocalTransferState.DOWNLOADING, stopped = false,
        progressPpm = 100_000, wantedBytes = 100, doneBytes = 10, payloadDownloadedBytes = 10, payloadUploadedBytes = 0,
        peers = 1, savePath = "/private/folder", error = null, nativeReviewToken = "generation-1", addedAtEpochMillis = added)
    private fun LocalTransferStatus.done() = copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
    private fun on() = (store.read(context) as Reading.On).state

    private fun observe(vararg rows: LocalTransferStatus, verified: Boolean = true, current: () -> Boolean = { true },
                        post: (Int) -> Boolean = { posts += it; true }) =
        store.observe(context, rows.toList(), current, { key ->
            rows.single { it.infoHash == key.hash }.let { LocalCompletionObservation(it, listOf(0), verified) }
        }, post)

    @Before fun allowNotifications() {
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID, "Device transfers",
            NotificationManager.IMPORTANCE_LOW))
    }

    @Test fun offUntilChosenThenEachDownloadIsAnnouncedOnceAcrossRestarts() {
        observe(running())
        observe(running().done())
        assertEquals(Reading.Off, store.read(context))
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        assertFalse("Already on", store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        observe(running().done())
        assertEquals("Finished before it was turned on", emptyList<Int>(), posts)
        observe(running('b'), running('c'))
        assertEquals(2, on().jobs.values.count { it })
        // Every call reads the saved record again. The native token changes with the engine session.
        val finished = running('b').copy(nativeReviewToken = "after-restart").done()
        observe(finished, running('c'), verified = false)
        assertEquals(emptyList<Int>(), posts)
        observe(finished, running('c'))
        observe(finished, running('c'))
        observe(finished.copy(savePath = "/moved"), running('c'))
        assertEquals(listOf(1), posts)
        assertTrue(store.disable(context))
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT, listOf(running('d'), running('e').done())))
        observe(running('d').done(), running('e').done())
        assertEquals("Running when turned on, finished before the next check", listOf(1, 1), posts)
        assertEquals(Result.POSTED, on().last?.result)
        val saved = File(context.noBackupFilesDir, "standing-download-notice.bin").readBytes().toString(Charsets.ISO_8859_1)
        for (private in listOf("Private title", "/private/folder", "d".repeat(40))) assertFalse(saved.contains(private))
    }

    @Test fun theClaimIsSavedBeforePostingSoACrashOrRefusalNeverRepeats() {
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        observe(running())
        try {
            observe(running().done(), post = {
                assertEquals(Result.UNCERTAIN, on().last?.result)
                assertFalse(on().jobs.values.single())
                throw IllegalStateException("process ended")
            })
        } catch (_: IllegalStateException) {}
        assertEquals(Result.UNCERTAIN, on().last?.result)
        observe(running().done())
        observe(running('b'))
        observe(running('b').done(), post = { false })
        assertEquals(Result.BLOCKED, on().last?.result)
        observe(running('b').done())
        assertEquals(emptyList<Int>(), posts)
    }

    @Test fun shortDownloadsCountButCheckedOrOlderDataDoesNot() {
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        observe(running('a', later).copy(payloadDownloadedBytes = 0).done(), running('b', 1_000).done())
        assertEquals(emptyList<Int>(), posts)
        observe(running('c', later).done(), running('d', later).done())
        observe(running('c', later).done(), running('d', later).done())
        assertEquals("One notice for downloads that finish together", listOf(2), posts)
        // Choosing more files makes the same download run and finish again.
        observe(running('c', later))
        observe(running('c', later).done())
        assertEquals(listOf(2, 1), posts)
    }

    @Test fun turningItOffDuringTheNativeReadOrLosingTheEnginePostsNothing() {
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        observe(running())
        val before = on()
        observe(running().done(), current = { false })
        assertEquals(before, on())
        store.observe(context, listOf(running().done()), { true }, {
            assertTrue(store.disable(context))
            LocalCompletionObservation(running().done(), listOf(0), true)
        }) { posts += it; true }
        assertEquals(Reading.Off, store.read(context))
        assertEquals(emptyList<Int>(), posts)
    }

    @Test fun unmetConditionsConsumeTheEventAndUnsupportedRulesAreRefused() {
        val standard = LocalCompletionWatches.Rule.DEFAULT
        assertFalse(store.enable(context, standard.copy(onError = true)))
        assertFalse(store.enable(context, standard.copy(offerHandoff = true)))
        assertTrue(store.enable(context, standard.copy(minimumSelectedMiB = 1)))
        observe(running())
        observe(running().done())
        assertEquals(Result.CONDITIONS, on().last?.result)
        val large = running('b').copy(wantedBytes = 2_097_152)
        observe(large)
        observe(large.done().copy(doneBytes = 2_097_152))
        assertEquals(listOf(1), posts)
    }

    @Test fun aDamagedRecordNeverPostsAndAFullOneNeverRepeats() {
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        fun many(from: Int) = Array(StandingDownloadRule.LIMIT) {
            running(added = 1_000).copy(infoHash = (from + it).toString(16).padStart(40, '0')) }
        val first = many(0)
        observe(*first)
        observe(*first.map { it.done() }.toTypedArray())
        val second = many(StandingDownloadRule.LIMIT)
        observe(*second)
        assertEquals(StandingDownloadRule.LIMIT, on().jobs.size)
        observe(*first.map { it.done() }.toTypedArray())
        assertEquals("Forgotten claims stay silent", listOf(StandingDownloadRule.LIMIT), posts)
        val abandoned = many(3 * StandingDownloadRule.LIMIT)
        observe(*abandoned)
        val live = running('f')
        observe(live)
        observe(live.done())
        assertEquals("Removed downloads never crowd out a live one", listOf(StandingDownloadRule.LIMIT, 1), posts)
        val file = File(context.noBackupFilesDir, "standing-download-notice.bin")
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertEquals(Reading.Unreadable, store.read(context))
        observe(*second.map { it.done() }.toTypedArray())
        assertEquals(2, posts.size)
        assertFalse(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        assertTrue(store.disable(context))
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
    }

    @Test fun anErrorIsAnnouncedOnceUntilTheTransferWorksAgain() {
        val errors = StandingErrorNotices
        val plain = LocalCompletionWatches.Rule.DEFAULT.copy(onError = true)
        fun LocalTransferStatus.failed() = copy(error = "No space left", retryableError = true)
        fun tick(vararg rows: LocalTransferStatus, fresh: (LocalTransferStatus) -> LocalTransferStatus = { it }) =
            errors.observe(context, rows.toList(), { true }, { key ->
                LocalCompletionObservation(fresh(rows.single { it.infoHash == key.hash }), listOf(0), false)
            }) { posts += it; true }
        assertFalse("A finish rule is not an error rule", errors.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        assertTrue(errors.enable(context, plain, listOf(running('a').failed(), running('b'))))
        assertEquals("The finish rule is separate", Reading.Off, store.read(context))
        tick(running('a').failed(), running('b'))
        assertEquals("Already failing when turned on", emptyList<Int>(), posts)
        tick(running('b').failed(), fresh = { running('b') })
        assertEquals("Gone on the fresh check", emptyList<Int>(), posts)
        tick(running('b').failed(), running('c').done().failed())
        // The token changes with the engine session, and a pause or check is not a recovery.
        tick(running('b').failed().copy(nativeReviewToken = "after-restart"), running('c').done().failed())
        tick(running('b').copy(stopped = true))
        tick(running('b').failed())
        assertEquals(listOf(2), posts)
        tick(running('a'), running('b'), running('c').done())
        tick(running('a').failed(), running('b'), running('c').done())
        assertEquals("Failed again after it worked", listOf(2, 1), posts)
        assertTrue(errors.disable(context))
        assertTrue(errors.enable(context, plain.copy(minimumSelectedMiB = 1)))
        tick(running('d').failed())
        assertEquals(Result.CONDITIONS, (errors.read(context) as Reading.On).state.last?.result)
        assertEquals(listOf(2, 1), posts)
    }

    @Test fun moreFailingTransfersThanTheRecordHoldsNeverRepeat() {
        val errors = StandingErrorNotices
        assertTrue(errors.enable(context, LocalCompletionWatches.Rule.DEFAULT.copy(onError = true)))
        fun failing(from: Int, count: Int) = List(count) { running().copy(
            infoHash = (from + it).toString(16).padStart(40, '0'), error = "No space left", retryableError = true) }
        fun tick(rows: List<LocalTransferStatus>) = errors.observe(context, rows, { true }, { key ->
            LocalCompletionObservation(rows.single { it.infoHash == key.hash }, listOf(0), false) }) { posts += it; true }
        val all = failing(0, StandingDownloadRule.LIMIT + 5)
        repeat(3) { tick(all) }
        assertEquals(listOf(StandingDownloadRule.LIMIT), posts)
        tick(failing(5_000, 1))
        assertEquals("Removed transfers make room", listOf(StandingDownloadRule.LIMIT, 1), posts)
    }

    @Test fun anErrorPostsItsOwnAnonymousNotification() {
        assertTrue(StandingErrorNotices.enable(context, LocalCompletionWatches.Rule.DEFAULT.copy(onError = true)))
        val failing = running().copy(error = "/private/folder is full", retryableError = true)
        fun tick(row: LocalTransferStatus) = LocalCompletionNotices.observe(context, listOf(row),
            readFailure = { LocalCompletionObservation(row, listOf(0), false) }) { null }
        tick(running())
        tick(failing)
        tick(failing)
        val shown = shadowOf(manager).allNotifications.single()
        assertEquals("Chunks transfer errors", shown.extras.getCharSequence("android.title").toString())
        assertEquals("1 transfer on this device reported an error.", shown.extras.getCharSequence("android.text").toString())
        assertFalse(shown.extras.toString().contains("rivate"))
        LocalCompletionNotices.withdraw(context)
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun aDeviceRuleIsOfferedWithoutAnySavedClient() {
        rule.setContent { Column { MediaCompletionHandoffSection(deviceOnly = true) } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Set up a rule…").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodesWithText("Sonarr", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aRuleThatOnlyNotifiesNeedsNoSecretIsShownAndPostsItsNameWithACount() {
        val saved = CompletionHandoff.Rule("own", CompletionHandoff.DEVICE, CompletionHandoff.DEVICE, null, "", "", "", label = "Linux is here",
            here = CompletionHandoff.Here.NOTICE, match = CompletionHandoff.Match("linux iso"))
        assertTrue(CompletionHandoff.Store(context).add(saved, ""))
        rule.setContent { Column { MediaCompletionHandoffSection(deviceOnly = true) } }
        fun await(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        await("Notify “Linux is here” · This device")
        await("the name has “linux iso”")
        assertTrue(CompletionRuleHere.notify(context, saved) && CompletionRuleHere.notify(context, saved))
        val shown = shadowOf(manager).allNotifications.single()
        assertEquals("Linux is here", shown.extras.getCharSequence("android.title").toString())
        assertEquals("2 transfers finished on this device", shown.extras.getCharSequence("android.text").toString())
        rule.onNodeWithText("Remove this rule").performClick()
        rule.waitUntil(5_000) { CompletionHandoff.Store(context).rules().isEmpty() }
    }

    @Test fun aClientsSettingsShowAndClearOnlyItsOwnRules() {
        val store = CompletionHandoff.Store(context)
        fun rule(id: String, client: String) = CompletionHandoff.Rule(id, client, client, null, "", "", "", label = "Rule $id",
            here = CompletionHandoff.Here.NOTICE)
        assertTrue(store.add(rule("one", "client-a"), "") && store.add(rule("two", "client-b"), ""))
        for (id in listOf("one", "two")) assertTrue(store.begin(CompletionHandoff.Record("key-$id", id, "ab".repeat(20),
            CompletionHandoff.State.SENDING, 1)))
        rule.setContent { Column { MediaCompletionHandoffSection(client = "client-a") } }
        fun shows(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        rule.waitUntil(5_000) { shows("Rule one") }
        assertFalse(shows("Rule two"))
        assertTrue(store.clear(includeUnconfirmed = true, rules = setOf("one")))
        assertEquals(listOf("two"), store.journal().map { it.ruleId })
    }

    @Test fun aClientRulePutsTheTransferInTheCollectionThatItsOwnListShows() {
        val credentials = io.github.gamesbyian.chunks.rpc.RemoteCredentials("https://box.example/", "me", "pass")
        val id = io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(
            io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT, credentials.endpoint, "me").value
        val profile = RememberedRemoteProtocolProfiles.Profile(id, io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT, "Box", credentials, null, 1000L)
        val own = CompletionHandoff.Rule("own", id, CompletionHandoff.clientBinding(profile), null, "", "", "", label = "Films",
            here = CompletionHandoff.Here.COLLECTION)
        val hash = "a".repeat(40)
        val scope = CompletionRuleHere.scope(listOf(profile), own)
        assertEquals("the same place as in Transfers", ProtocolAliasScope.of(id), scope)
        assertNull("another account", CompletionRuleHere.scope(listOf(profile), own.copy(clientBinding = "other")))
        assertTrue(TransferCollectionStore(context).add(scope!!, hash, own.label))
        assertEquals(listOf("Films"), TransferCollectionStore(context).forTransfer(scope, hash))
    }

    @Test fun switchingItOnInAutomationPostsOneAnonymousAndroidNotification() {
        rule.setContent { Column { StandingDownloadNoticeOptions(context) } }
        fun await(text: String) = rule.waitUntil(5_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        await("Notify for every download")
        val template = LocalCompletionTemplates.save(context, emptyList(),
            LocalCompletionWatches.Rule.DEFAULT.copy(minimumSelectedMiB = 5))!!
        await("with these conditions")
        assertEquals(emptyList<LocalCompletionTemplates.Template>(),
            LocalCompletionTemplates.remove(context, template, template.single()))
        rule.waitUntil(5_000) { rule.onAllNodesWithText("with these conditions", substring = true).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithText("Notify for every download").performClick()
        await("On for every download")
        fun tick(row: LocalTransferStatus) = LocalCompletionNotices.observe(context, listOf(row)) {
            LocalCompletionObservation(row, listOf(0), true) }
        tick(running())
        assertEquals(1, on().jobs.values.count { it })
        assertEquals(0, shadowOf(manager).size())
        tick(running().done())
        tick(running().done())
        val shown = shadowOf(manager).allNotifications.single()
        assertEquals("Chunks downloads finished", shown.extras.getCharSequence("android.title").toString())
        assertFalse(shown.extras.toString().contains("Private title"))
        await("1 finished, notification submitted")
        tick(running('b'))
        tick(running('b').done())
        assertEquals("Unread finishes add up", "2 downloads finished on this device.",
            shadowOf(manager).allNotifications.single().extras.getCharSequence("android.text").toString())
        LocalCompletionNotices.withdraw(context)
        assertEquals(0, shadowOf(manager).size())
        rule.onNodeWithText("Stop notifying for every download").performClick()
        await("Notify for every download")
        assertEquals(Reading.Off, store.read(context))
    }
}
