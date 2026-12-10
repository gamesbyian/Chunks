package io.github.gamesbyian.chunks

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class CompletionAndroidAppInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun reviewedVerifiedSummaryArrivesInTheChosenExternalAppExactlyOnce() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext.applicationContext
        val device = UiDevice.getInstance(instrument)
        assertTrue(LocalCompletionNotices.clearHistory(context))
        val running = LocalTransferStatus(
            infoHash = "b".repeat(40), name = "private fixture name", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture/private-path",
            error = null, nativeReviewToken = "android-handoff-test"
        )
        val complete = running.copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
        val selectedFiles = listOf(0)
        try {
            assertTrue(LocalCompletionNotices.watches.watch(running, selectedFiles,
                LocalCompletionWatches.Rule.DEFAULT.copy(offerAndroidApp = true)))
            LocalCompletionNotices.observe(context, listOf(complete)) {
                LocalCompletionObservation(complete, selectedFiles, verifiedFilesComplete = false)
            }
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.isEmpty())
            LocalCompletionNotices.observe(context, listOf(complete)) {
                LocalCompletionObservation(complete, selectedFiles, verifiedFilesComplete = true)
            }
            val offered = LocalCompletionNotices.pendingHandoffs.value.single()
            assertEquals(CompletionHandoffKind.ANDROID_APP, offered.kind)
            val exactRecipient = CompletionAndroidApp.recipients(context).single {
                it.component.packageName == instrument.context.packageName
            }
            assertTrue(CompletionAndroidApp.stillInstalled(context, exactRecipient))
            assertFalse(CompletionAndroidApp.stillInstalled(context, exactRecipient.copy(version = exactRecipient.version + 1)))
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
                }
            }
            rule.onNodeWithText("Review Android app handoff for rule ${offered.ruleId}").performScrollTo().performClick()
            rule.onNodeWithText("Chunks completion fixture · ${instrument.context.packageName}").performScrollTo().performClick()
            rule.onNodeWithText(offered.payload()).assertExists()
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.contains(offered))
            rule.onNodeWithText("Send summary to this app").performClick()
            rule.waitUntil(10_000) { LocalCompletionNotices.readHistory(context).orEmpty().any {
                it.key == "${offered.id}.1" && it.outcome != LocalCompletionWatches.Outcome.ANDROID_APP_SUBMISSION_UNVERIFIED
            } }
            assertEquals(LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED,
                LocalCompletionNotices.readHistory(context)?.single { it.key == "${offered.id}.1" }?.outcome)
            assertTrue("The external app must independently present the exact reviewed text",
                device.wait(Until.hasObject(By.pkg(instrument.context.packageName).text(offered.payload())), 10_000))
            device.pressBack()
            assertFalse(LocalCompletionNotices.claimHandoff(context, offered))
            assertTrue(LocalCompletionNotices.clearHistory(context))
            assertFalse(LocalCompletionNotices.recordHandoff(context, offered, LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED))
        } finally {
            LocalCompletionNotices.observe(context, emptyList()) { null }
            LocalCompletionNotices.clearHistory(context)
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun reviewedCollectionActionMatchesOnlyTheExactInstalledNativeCompletion() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext.applicationContext
        val manager = context.getSystemService(NotificationManager::class.java)
        instrument.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        val workspace = File(context.cacheDir, "completion-collection-${UUID.randomUUID()}").apply { check(mkdir()) }
        val collection = "Finished fixture Collection"
        val membership = TransferCollectionStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val otherScope = "https://unused.example/\u0000other-collection-fixture"
        val payload = ByteArray(128 * 1024).also { Random(2723).nextBytes(it) }
        val source = File(workspace, "source").apply { check(mkdir()) }
        val destination = File(workspace, "destination").apply { check(mkdir()) }
        val file = File(source, "private-original.bin").apply { writeBytes(payload) }
        val torrent = TorrentBuilder().path(file).pieceSize(16 * 1024).setPrivate(true)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
        assertTrue(LocalCompletionNotices.clearHistory(context))
        try {
            LocalTorrentEngine(config).use { seed ->
                seed.start()
                val seeded = (seed.addStopped(torrent, source) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(seeded.infoHash).outcome)
                rule.waitUntil(60_000) { seed.status(seeded.infoHash)?.state == LocalTransferState.SEEDING }
                LocalTorrentEngine(config).use { download ->
                    download.start()
                    val hash = (download.addStopped(torrent, destination) as LocalAddResult.AddedStopped).status.infoHash
                    assertEquals(seeded.infoHash, hash)
                    assertEquals(LocalCommandOutcome.VERIFIED, download.resume(hash).outcome)
                    rule.waitUntil(60_000) { download.status(hash)?.let { LocalCompletionWatches.canWatch(it) } == true }
                    val running = requireNotNull(download.status(hash))
                    val key = LocalCompletionWatches.key(running)
                    fun observe() = LocalCompletionNotices.observe(context, download.list()) { exact ->
                        assertEquals(key, exact)
                        download.observeCompletion(exact.hash, exact.generation)
                    }
                    try {
                        rule.setContent {
                            ChunksTheme {
                                Column(Modifier.verticalScroll(rememberScrollState())) {
                                    LocalCompletionNoticePanel(running, current = true) {
                                        download.observeCompletion(key.hash, key.generation)
                                    }
                                }
                            }
                        }
                        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
                        press("Review a download notification rule")
                        rule.onNode(hasText("Also add to Collection") and hasSetTextAction())
                            .performScrollTo().performTextReplacement(collection)
                        observe()
                        assertTrue(membership.readForEdit(scope, hash).isEmpty())
                        press("Enable completion rule")
                        rule.waitUntil(10_000) {
                            LocalCompletionNotices.watches.outcomes.value[key] == LocalCompletionWatches.Outcome.WATCHING
                        }
                        assertEquals(collection, LocalCompletionNotices.watches.centre.value.single { it.outcome.active }
                            .let { LocalCompletionNotices.watches.reviewRule(it.id)?.collectionName })
                        assertTrue(download.connectPeer(hash, InetSocketAddress("127.0.0.1", seed.listenPort())))
                        rule.waitUntil(90_000) {
                            observe()
                            membership.readForEdit(scope, hash).contains(collection)
                        }
                        assertTrue(download.flushCompletedForLibraryRead(hash, 20_000L))
                        assertArrayEquals(payload, File(destination, file.name).readBytes())
                        assertEquals(listOf(collection), TransferCollectionStore(context).readForEdit(scope, hash))
                        assertTrue(membership.readForEdit(otherScope, hash).isEmpty())
                        repeat(2) { observe() }
                        val records = LocalCompletionHistoryStore(context).read()
                        assertEquals(1, records.count { it.outcome == LocalCompletionWatches.Outcome.COLLECTION_MEMBERSHIP_CONFIRMED })
                        rule.waitUntil(10_000) {
                            manager.activeNotifications.any {
                                it.notification.channelId == LocalCompletionWatches.Event.COMPLETION.channelId
                            }
                        }
                        val notification = manager.activeNotifications.single {
                            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == "Chunks download finished"
                        }.notification
                        assertEquals(LocalCompletionWatches.Event.COMPLETION.channelId, notification.channelId)
                        assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
                        assertFalse(records.toString().contains(collection))
                        assertFalse(records.toString().contains(hash))
                    } finally {
                        LocalCompletionNotices.watches.cancel(key)
                        membership.remove(scope, hash, collection)
                    }
                }
            }
        } finally {
            LocalCompletionNotices.clearHistory(context)
            manager.activeNotifications.filter { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) ==
                "Chunks download finished" }.forEach { manager.cancel(it.id) }
            workspace.deleteRecursively()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun reviewedEngineErrorPostsAnAnonymousAndroidNoticeAndReloadsTheReceipt() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext.applicationContext
        val manager = context.getSystemService(NotificationManager::class.java)
        instrument.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        assertTrue(LocalCompletionNotices.clearHistory(context))
        val running = LocalTransferStatus(
            infoHash = "c".repeat(40), name = "private error fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture/error-path",
            error = null, nativeReviewToken = "android-error-rule-test"
        )
        val failure = running.copy(stopped = true, error = "private underlying failure", retryableError = true)
        val files = listOf(0)
        val reads = AtomicInteger()
        fun observedError() = manager.activeNotifications.singleOrNull {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == "Chunks download needs attention"
        }
        fun observe() = LocalCompletionNotices.observe(context, listOf(failure), readFailure = { key ->
            assertEquals(LocalCompletionWatches.key(running), key)
            reads.incrementAndGet()
            LocalCompletionObservation(failure, files, verifiedFilesComplete = false)
        }) { error("An engine error must never trigger completion") }
        try {
            observedError()?.let { manager.cancel(it.id) }
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalCompletionNoticePanel(running, current = true) { LocalCompletionObservation(running, files, false) }
                    }
                }
            }
            fun activate(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            activate("Review a download notification rule")
            activate(LocalCompletionWatches.Event.NATIVE_FAILURE.label)
            observe()
            assertEquals(0, reads.get())
            assertEquals(null, observedError())
            activate("Enable download error rule")
            rule.waitUntil(10_000) {
                LocalCompletionNotices.watches.outcomes.value[LocalCompletionWatches.key(running)] ==
                    LocalCompletionWatches.Outcome.WATCHING
            }
            repeat(2) { observe() }
            rule.waitUntil(10_000) { observedError() != null }
            val notification = requireNotNull(observedError()).notification
            assertEquals(LocalCompletionWatches.Event.NATIVE_FAILURE.channelId, notification.channelId)
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals("A watched download reported an engine error.", notification.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertFalse(notification.extras.toString().contains(requireNotNull(failure.error)))
            assertEquals(1, reads.get())
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.isEmpty())
            assertEquals(LocalCompletionWatches.Outcome.FAILURE_DELIVERED,
                LocalCompletionHistoryStore(context).read().single().outcome)
        } finally {
            observedError()?.let { manager.cancel(it.id) }
            LocalCompletionNotices.watches.cancel(LocalCompletionWatches.key(running))
            LocalCompletionNotices.clearHistory(context)
        }
    }
}
