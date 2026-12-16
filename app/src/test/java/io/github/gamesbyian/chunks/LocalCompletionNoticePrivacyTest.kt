package io.github.gamesbyian.chunks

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
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID,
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
        manager.notify(741, Notification.Builder(context, LocalEngineService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_more).setContentTitle("Other").build())
        assertTrue(privacy.setMode(local, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
        assertEquals(741, manager.activeNotifications.single().id)
        assertFalse(privacy.postIfLocalVisible { error("A delayed post must not cross the lock") })
        assertTrue(privacy.setMode(local, TransferLockMode.NEVER, authenticatedForChange = true))
        observe(complete.copy(nativeReviewToken = "second"))
        assertEquals(741, manager.activeNotifications.single().id)
        manager.cancel(741)
    }
}
