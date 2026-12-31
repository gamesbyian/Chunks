package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalNoticeChannelTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun status(importance: Int) = manager.createNotificationChannel(
        NotificationChannel(AppNoticeChannel.STATUS.id, "Downloads on this device", importance))
    private fun importance(channel: AppNoticeChannel) = manager.getNotificationChannel(channel.id)!!.importance

    @Test fun finishedAndProblemNoticesCanBeHeardWhileTheStatusStaysQuiet() {
        status(NotificationManager.IMPORTANCE_LOW)
        assertTrue(LocalCompletionNotices.allowed(context))
        listOf(AppNoticeChannel.FINISHED, AppNoticeChannel.PROBLEMS).forEach { assertEquals(NotificationManager.IMPORTANCE_DEFAULT, importance(it)) }
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(AppNoticeChannel.STATUS.id).importance)
    }

    @Test fun aBlockedStatusCategoryKeepsItsNoticesBlockedAfterAnUpdate() {
        status(NotificationManager.IMPORTANCE_NONE)
        assertFalse(LocalCompletionNotices.allowed(context))
        listOf(AppNoticeChannel.FINISHED, AppNoticeChannel.PROBLEMS).forEach { assertEquals(NotificationManager.IMPORTANCE_NONE, importance(it)) }
    }

    @Test fun existingEventChannelIsIndependentAndMissingChannelInheritsLegacyBlock() {
        status(NotificationManager.IMPORTANCE_NONE)
        val finished = AppNoticeChannel.FINISHED
        val problems = AppNoticeChannel.PROBLEMS
        manager.createNotificationChannel(NotificationChannel(finished.id, finished.label,
            NotificationManager.IMPORTANCE_LOW))
        assertTrue(LocalCompletionNotices.allowed(context, error = false))
        assertNull(manager.getNotificationChannel(problems.id))
        assertFalse(LocalCompletionNotices.allowed(context, error = true))
        assertEquals(NotificationManager.IMPORTANCE_NONE, importance(problems))
        assertTrue(LocalCompletionNotices.allowed(context))
    }

    @Test fun blockingOneKindLeavesTheOther() {
        status(NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.PROBLEMS.id, "Download problems",
            NotificationManager.IMPORTANCE_NONE))
        assertTrue(LocalCompletionNotices.allowed(context, error = false))
        assertFalse(LocalCompletionNotices.allowed(context, error = true))
        assertTrue("either kind", LocalCompletionNotices.allowed(context))
        assertFalse(StandingErrorNotices.enable(context, LocalCompletionWatches.Rule.DEFAULT.copy(onError = true)))
        assertTrue(StandingDownloadNotices.enable(context, LocalCompletionWatches.Rule.DEFAULT))
        assertEquals("the person's choice stays", NotificationManager.IMPORTANCE_NONE, importance(AppNoticeChannel.PROBLEMS))
    }

    @Test fun optionsShowsEachCategoryAndOpensExactlyThatOneInAndroid() {
        status(NotificationManager.IMPORTANCE_LOW)
        compose.setContent { ChunksTheme { Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
            AppNotificationOptions(0, onDiscover = null)
        } } }
        val tag = "chunks.options.notice.PROBLEMS"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("The status shown while Chunks downloads or shares. Android shows these silently.").assertExists()
        compose.onNodeWithText("New files waiting for review. Android creates this channel when it is first used.").assertExists()
        assertEquals(0, compose.onAllNodesWithTag("chunks.options.notice.WATCHED").fetchSemanticsNodes().size)
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
        val opened = shadowOf(context as android.app.Application).nextStartedActivity
        assertEquals(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, opened.action)
        assertEquals(AppNoticeChannel.PROBLEMS.id, opened.getStringExtra(Settings.EXTRA_CHANNEL_ID))
        assertNull(shadowOf(context as android.app.Application).nextStartedActivity)
    }
}
