package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalCompletionNoticePrivacyTest {
    @Test fun lockingAfterOptInSuppressesTheNoticeAndPermittedDeliveryUsesGenericText() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.STATUS.id,
            "Local transfers", NotificationManager.IMPORTANCE_LOW))
        val privacy = TransferPrivacyPolicyStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val row = LocalTransferStatus(
            infoHash = "a".repeat(40), name = "Synthetic private name", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture",
            error = null, nativeReviewToken = "first"
        )
        val complete = row.copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
        val selected = listOf(0)
        fun observe(current: LocalTransferStatus) = LocalCompletionNotices.observe(context, listOf(current)) {
            LocalCompletionObservation(current, selected, verifiedFilesComplete = true)
        }

        assertTrue(LocalCompletionNotices.watches.watch(row, selected))
        assertTrue(privacy.setMode(local, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        observe(complete)
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(LocalCompletionWatches.Outcome.DELIVERY_BLOCKED,
            LocalCompletionNotices.watches.outcomes.value[LocalCompletionWatches.key(row)])

        assertTrue(privacy.setMode(local, TransferLockMode.NEVER, authenticatedForChange = true))
        observe(complete)
        assertEquals("Unlock does not replay a notice", 0, manager.activeNotifications.size)
        assertTrue(LocalCompletionNotices.watches.watch(row.copy(nativeReviewToken = "second"), selected))
        observe(complete.copy(nativeReviewToken = "second"))
        val notification = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
        assertEquals("The selected files finished downloading.",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertFalse(notification.extras.toString().contains(row.name))
        manager.notify(741, Notification.Builder(context, AppNoticeChannel.STATUS.id)
            .setSmallIcon(android.R.drawable.stat_notify_more).setContentTitle("Other").build())
        assertTrue(privacy.setMode(local, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        assertEquals(741, manager.activeNotifications.single().id)
        assertFalse(privacy.postIfLocalVisible { error("A delayed post must not cross the lock") })
        assertTrue(privacy.setMode(local, TransferLockMode.NEVER, authenticatedForChange = true))
        observe(complete.copy(nativeReviewToken = "second"))
        assertEquals(741, manager.activeNotifications.single().id)
        manager.cancel(741)
    }

    @Test fun retiredLocalEngineCannotPostACompletionAfterItsFinalRead() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val watches = LocalCompletionNotices.watches
        val row = LocalTransferStatus(
            infoHash = "c".repeat(40), name = "Fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture",
            error = null, nativeReviewToken = "retiring-registration"
        )
        val done = row.copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
        assertTrue(watches.watch(row, listOf(0)))
        var current = true
        LocalCompletionNotices.observe(context, listOf(done), engineCurrent = { current }) {
            current = false
            LocalCompletionObservation(done, listOf(0), verifiedFilesComplete = true)
        }
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(LocalCompletionWatches.Outcome.DELIVERY_BLOCKED,
            watches.outcomes.value[LocalCompletionWatches.key(done)])
    }

    @Test fun membershipRequiresJournalThenFreshExactHybridAndLeavesBothAliasesUntouched() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = LocalCompletionNotices
        // Other Robolectric completion cases can leave receipts in the process-wide owner.
        assertTrue("Start this collection journey with an empty receipt history", owner.clearHistory(context))
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.STATUS.id,
            "Local transfers", NotificationManager.IMPORTANCE_LOW))
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val row = LocalTransferStatus(
            infoHash = "a".repeat(40), name = "Synthetic private name", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture",
            error = null, nativeReviewToken = "first",
            verifiedV2Identity = io.github.gamesbyian.chunks.model.TorrentIdentity("a".repeat(40), "b".repeat(64))
        )
        val complete = row.copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
        val selected = listOf(0)
        val collections = TransferCollectionStore(context)
        val record = row.localRecordIdentity()
        assertTrue(collections.add(local, record, "Existing"))
        val bystander = requireNotNull(row.verifiedV2Identity?.v2)
        assertTrue(collections.add(local, bystander, "Other"))
        val action = LocalCompletionWatches.CollectionAction("Linux", TransferPrivacyPolicyStore.revision)
        assertFalse(owner.watches.watch(row, selected, LocalCompletionWatches.Rule("Not both", offerHandoff = true), action))
        fun runWatch(token: String, changed: Boolean) {
            val start = row.copy(nativeReviewToken = token)
            val done = complete.copy(nativeReviewToken = token)
            assertTrue(owner.watches.watch(start, selected, collection = action))
            var reads = 0
            repeat(2) {
                owner.observe(context, listOf(done)) {
                    reads++
                    if (reads == 2) assertTrue(LocalCompletionHistoryStore(context).read().any { saved ->
                        saved.outcome == LocalCompletionWatches.Outcome.COLLECTION_UNCONFIRMED
                    })
                    val observed = if (reads == 2 && changed) done.copy(verifiedV2Identity =
                        io.github.gamesbyian.chunks.model.TorrentIdentity(row.infoHash, "c".repeat(64))) else done
                    LocalCompletionObservation(observed, selected, true)
                }
            }
            assertEquals(2, reads)
            assertEquals(if (changed) LocalCompletionWatches.Outcome.COLLECTION_SKIPPED else
                LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED, owner.watches.outcomes.value[LocalCompletionWatches.key(done)])
        }
        runWatch("stale", true)
        assertEquals(listOf("Existing"), collections.readForEdit(local, record))
        runWatch("current", false)
        val reopened = TransferCollectionStore(context)
        assertEquals(listOf("Existing", "Linux"), reopened.readForEdit(local, record))
        assertEquals(listOf("Other"), reopened.readForEdit(local, bystander))
        assertTrue(reopened.readForEdit(local, row.infoHash).isEmpty())
        val receipts = LocalCompletionHistoryStore(context).read()
        assertEquals(setOf(LocalCompletionWatches.Outcome.COLLECTION_SKIPPED,
            LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED), receipts.map { it.outcome }.toSet())
        assertFalse(receipts.any(owner::pendingHandoff))
        assertTrue(collections.remove(local, record, "Linux"))
        owner.observe(context, listOf(complete.copy(nativeReviewToken = "current"))) { error("No replay") }
        assertEquals(listOf("Existing"), reopened.readForEdit(local, record))
    }
}
