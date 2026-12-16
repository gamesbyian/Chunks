package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WatchedFolderNoticeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun separateConsentCoversOnlyNewArrivalsAndNeverReplays() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val root = temp.newFolder()
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        assertFalse(store.setNotices(folder, true))
        assertTrue(store.setBackground(folder, true))
        File(root, "Before.torrent").writeText("first")
        store.checkInBackground { true }
        File(root, "Silent.torrent").writeText("second")
        store.checkInBackground { true }
        assertTrue(manager.activeNotifications.isEmpty())
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(store.setNotices(folder, true))
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(store.setNotices(folder, true))
        val reopened = LocalWatchedFolder(context)
        reopened.checkInBackground { true }
        assertTrue(manager.activeNotifications.isEmpty())
        File(root, "Sensitive.torrent").writeText("unopened")
        reopened.checkInBackground { true }
        val notice = manager.activeNotifications.single().notification
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertEquals("1 new file to review", notice.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertFalse(notice.extras.toString().contains("Sensitive"))
        assertEquals(2, reopened.backgroundStatus(folder).waiting)
        manager.cancelAll()
        reopened.checkInBackground { true }
        assertTrue(manager.activeNotifications.isEmpty())
        File(root, "Next.torrent").writeText("another")
        reopened.checkInBackground { true }
        assertEquals(1, manager.activeNotifications.size)
        val privacy = TransferPrivacyPolicyStore(context)
        assertTrue(privacy.setMode(TransferCollectionStore.LOCAL_ENGINE_SCOPE, TransferLockMode.ONCE_PER_PROCESS,
            authenticatedForChange = true))
        assertTrue(manager.activeNotifications.isEmpty())
        File(root, "Hidden.torrent").writeText("third")
        reopened.checkInBackground { true }
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue(reopened.setNotices(folder, false))
        assertFalse(reopened.backgroundStatus(folder).notices)
        assertTrue(reopened.backgroundStatus(folder).enabled)
        assertTrue(reopened.forget())
    }
}
