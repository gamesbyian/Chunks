package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.intent.IntentCallback
import androidx.test.runner.intent.IntentMonitorRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.discovery.DiscoveryWatch
import io.github.gamesbyian.chunks.discovery.DiscoveryWatchStore
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppNotificationOptionsInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun optionsKeepsFeedChecksAndOpensTheExactAndroidNotificationChannel() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext.applicationContext
        val store = DiscoveryWatchStore(context)
        val previous = store.settings()
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = DiscoveryWatch.CHANNEL_ID
        if (manager.getNotificationChannel(channel) == null) {
            manager.createNotificationChannel(NotificationChannel(channel, "Discovery", NotificationManager.IMPORTANCE_DEFAULT))
        }
        assertTrue(store.setWatchSchedule(true, 60))
        assertTrue(store.setNotifications(true))
        val device = UiDevice.getInstance(instrument)
        val observed = AtomicReference<Intent?>()
        val monitor = IntentMonitorRegistry.getInstance()
        val capture = IntentCallback { intent ->
            if (intent.action == Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS) observed.set(Intent(intent))
        }
        monitor.addIntentCallback(capture)
        try {
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.NOTIFICATIONS.tag))
            val alerts = "chunks.options.discovery_notifications"
            LazyComposeActions.activateOnce(rule, hasTestTag(alerts))
            rule.waitUntil(5_000) { !store.settings().notifyNewItems }
            assertEquals(60, store.settings().intervalMinutes)
            assertTrue(store.settings().enabled)
            LazyComposeActions.activateOnce(rule, hasText("Open Discovery notification channel"))
            rule.waitUntil(5_000) { observed.get() != null }
            val started = requireNotNull(observed.get())
            assertEquals(context.packageName, started.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            assertEquals(channel, started.getStringExtra(Settings.EXTRA_CHANNEL_ID))
            assertTrue("Android Settings must display the channel before returning to Chunks",
                device.wait(Until.hasObject(By.pkg("com.android.settings")), 10_000))
            device.pressBack()
            assertTrue(device.wait(Until.hasObject(By.pkg(context.packageName)), 5_000))
            rule.onNodeWithTag(alerts).assertIsOff()
            for (event in LocalCompletionWatches.Event.entries) {
                observed.set(null)
                LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.notification_channel.${event.channelId}"))
                rule.waitUntil(5_000) { observed.get() != null }
                val ruleChannel = requireNotNull(observed.get())
                assertEquals(context.packageName, ruleChannel.getStringExtra(Settings.EXTRA_APP_PACKAGE))
                assertEquals(event.channelId, ruleChannel.getStringExtra(Settings.EXTRA_CHANNEL_ID))
                assertEquals(event.channelId, manager.getNotificationChannel(event.channelId).id)
                assertTrue(device.wait(Until.hasObject(By.pkg("com.android.settings")), 10_000))
                device.pressBack()
                assertTrue(device.wait(Until.hasObject(By.pkg(context.packageName)), 5_000))
            }
            assertTrue(store.settings().enabled)
            assertTrue(!store.settings().notifyNewItems)
        } finally {
            if (observed.get() != null && device.currentPackageName == "com.android.settings") {
                device.pressBack()
                device.wait(Until.hasObject(By.pkg(context.packageName)), 5_000)
            }
            monitor.removeIntentCallback(capture)
            store.setWatchSchedule(previous.enabled, previous.intervalMinutes)
            store.setNotifications(previous.notifyNewItems)
        }
    }
}
