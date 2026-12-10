package io.github.gamesbyian.chunks

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import io.github.gamesbyian.chunks.media.MediaManagerImport
import io.github.gamesbyian.chunks.media.MediaSettingsStore
import io.github.gamesbyian.chunks.media.PlexConnectionSettings
import io.github.gamesbyian.chunks.media.PlexLibraryScan
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlexSavedConnectionInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun savedPlexConnectionReopensWithoutReenteringTheTokenAndForgetsTheExactKeystoreKey() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val settings = MediaSettingsStore(context).plexConnection
        assertEquals(PlexConnectionSettings.Status.EMPTY, settings.review().status)
        val host = "saved-plex-fixture.example"
        val token = "installed-plex-fixture-token"
        val server = AtomicReference("original-plex-machine")
        val calls = ConcurrentLinkedQueue<String>()
        val scanner = PlexLibraryScan(MediaManagerImport.Receipts(), ServiceHttp { uri, headers ->
            assertEquals(host, uri.host)
            assertTrue(headers["X-Plex-Token"] == token)
            calls.add(uri.path)
            when (uri.path) {
                "/identity" -> 200 to "<MediaContainer machineIdentifier='${server.get()}'/>".encodeToByteArray()
                "/library/sections" -> 200 to ("<MediaContainer size='1'><Directory key='4' uuid='fixture-library' " +
                    "title='Exact fixture library' type='movie' refreshing='0'/></MediaContainer>").encodeToByteArray()
                else -> error("Saving or using the connection attempted an unapproved request")
            }
        })
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun awaitText(label: String) = rule.waitUntil(10_000) {
            rule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }
        fun keyExists(alias: String) = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)
        val preferences = context.getSharedPreferences("chunks_media_settings", Context.MODE_PRIVATE)
        try {
            rule.setContent { ChunksTheme { PlexLibraryConnectionControl(scanner) } }
            press("Connect to a Plex library")
            rule.onNode(hasText("Plex HTTPS address") and hasSetTextAction())
                .performScrollTo().performTextReplacement("https://$host")
            rule.onNode(hasText("Plex token") and hasSetTextAction())
                .performScrollTo().performTextReplacement(token)
            assertTrue(calls.isEmpty())

            press("Read Plex libraries")
            awaitText("Exact fixture library · movie · Library 4")
            press("Save verified Plex sign-in")
            awaitText("Plex sign-in saved.")
            val saved = MediaSettingsStore(context).plexConnection.review()
            val alias = PlexConnectionSettings.ALIAS + requireNotNull(saved.id)
            assertTrue(keyExists(alias))
            val sealed = requireNotNull(preferences.getString(PlexConnectionSettings.RECORD, null))
            assertFalse(sealed.contains(host))
            assertFalse(sealed.contains(token))
            assertEquals(listOf("/identity", "/library/sections"), calls.toList())

            press("Close")
            press("Connect to a Plex library")
            awaitText("Use saved Plex connection")
            assertEquals(2, calls.size)
            press("Use saved Plex connection")
            awaitText("Exact fixture library · movie · Library 4")
            assertEquals(listOf("/identity", "/library/sections", "/identity", "/library/sections"), calls.toList())

            server.set("another-plex-machine")
            press("Use saved Plex connection")
            awaitText("Could not verify the saved Plex connection. Check the server and token.")
            rule.onNodeWithText("Exact fixture library · movie · Library 4").assertDoesNotExist()
            assertEquals(listOf("/identity", "/library/sections", "/identity", "/library/sections", "/identity"), calls.toList())

            press("Forget saved Plex connection…")
            press("Forget Plex sign-in")
            awaitText("Saved Plex sign-in removed.")
            assertFalse(keyExists(alias))
            assertFalse(preferences.contains(PlexConnectionSettings.RECORD))
            press("Close")
            press("Connect to a Plex library")
            rule.onNodeWithText("Use saved Plex connection").assertDoesNotExist()
            assertEquals(5, calls.size)
        } finally {
            val remaining = settings.review()
            if (remaining.id != null) settings.forget(remaining)
        }
    }
}
