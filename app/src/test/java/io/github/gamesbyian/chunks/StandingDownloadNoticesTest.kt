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
import io.github.gamesbyian.chunks.StandingDownloadNotices.Reading
import io.github.gamesbyian.chunks.StandingDownloadNotices.Result
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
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
        fun many(from: Int) = Array(StandingDownloadNotices.LIMIT) {
            running(added = 1_000).copy(infoHash = (from + it).toString(16).padStart(40, '0')) }
        val first = many(0)
        observe(*first)
        observe(*first.map { it.done() }.toTypedArray())
        val second = many(StandingDownloadNotices.LIMIT)
        observe(*second)
        assertEquals(StandingDownloadNotices.LIMIT, on().jobs.size)
        observe(*first.map { it.done() }.toTypedArray())
        assertEquals("Forgotten claims stay silent", listOf(StandingDownloadNotices.LIMIT), posts)
        val abandoned = many(3 * StandingDownloadNotices.LIMIT)
        observe(*abandoned)
        val live = running('f')
        observe(live)
        observe(live.done())
        assertEquals("Removed downloads never crowd out a live one", listOf(StandingDownloadNotices.LIMIT, 1), posts)
        val file = File(context.noBackupFilesDir, "standing-download-notice.bin")
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertEquals(Reading.Unreadable, store.read(context))
        observe(*second.map { it.done() }.toTypedArray())
        assertEquals(2, posts.size)
        assertFalse(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        assertTrue(store.disable(context))
        assertTrue(store.enable(context, LocalCompletionWatches.Rule.DEFAULT))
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
