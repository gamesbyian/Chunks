package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.discovery.DiscoveryRuntime
import io.github.gamesbyian.chunks.discovery.DiscoveryWatchStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppNotificationOptionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun feedAlertsCanBeTurnedOffWithoutGrantingDiscoveryOrBackgroundAuthority() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = DiscoveryWatchStore(context)
        assertTrue(store.setSettings(DiscoveryWatchStore.Settings()))
        assertTrue(DiscoveryRuntime.gate(context).setEnabled(false))
        compose.setContent { ChunksTheme { AppNotificationOptions(0, onDiscover = null) } }
        val tag = "chunks.options.discovery_notifications"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag(tag).assertIsOn().performClick()
        compose.waitUntil(5_000) {
            !DiscoveryWatchStore(context).settings().notifyNewItems &&
                runCatching { compose.onNodeWithTag(tag).assertIsOff() }.isSuccess
        }
        compose.onNodeWithTag(tag).assertIsOff()
        assertFalse(store.settings().enabled)
        assertFalse(DiscoveryRuntime.gate(context).enabled)
    }
}
