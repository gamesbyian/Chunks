package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalPeerListeningPortInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun savedPortAppliesOnNextEngineStartAndTheLiveSocketStaysOnItsReadBackPort() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = LocalPeerListenPortStore(context)
        assertEquals(0, store.read())
        assertNull(LocalEngineHolder.current())
        val loopback = InetAddress.getByName("127.0.0.1")
        var startingEngine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine? = null
        try {
            ServerSocket(0, 1, loopback).use { firstReservation ->
                ServerSocket(0, 1, loopback).use { nextReservation ->
                    val first = firstReservation.localPort
                    val next = nextReservation.localPort
                    rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
                    rule.onNodeWithTag(OptionsCategory.PRIVACY.tag).performScrollTo().performClick()
                    await("Local peer listening port")
                    savePort(first, expectedBefore = 0)
                    assertNull("Changing the preference must not start the engine", LocalEngineHolder.current())
                    checkCurrentPort("The Local engine is idle.")

                    firstReservation.close()
                    val engine = LocalEngineHolder.get(context)
                    startingEngine = engine
                    rule.waitUntil(15_000) { engine.listenPort() == first }
                    Socket().use { it.connect(InetSocketAddress(loopback, first), 2_000) }
                    checkCurrentPort("The current Local engine listens on TCP port $first.")

                    savePort(next, expectedBefore = first)
                    assertSame(engine, LocalEngineHolder.current())
                    assertEquals(first, engine.listenPort())
                    checkCurrentPort("The current Local engine listens on TCP port $first.")
                    Socket().use { it.connect(InetSocketAddress(loopback, first), 2_000) }
                    assertTrue(engine.list().isEmpty())
                }
            }
        } finally {
            startingEngine?.close()
            assertTrue(store.save(requireNotNull(store.read()), 0))
        }
    }

    private fun savePort(port: Int, expectedBefore: Int) {
        val store = LocalPeerListenPortStore(InstrumentationRegistry.getInstrumentation().targetContext)
        rule.onNode(hasText("Listening port") and hasSetTextAction()).performScrollTo().performTextReplacement(port.toString())
        rule.onNodeWithText("Review listening port").performScrollTo().performClick()
        assertEquals(expectedBefore, store.read())
        rule.onNodeWithText("Save listening port").performScrollTo().performClick()
        await("Listening port saved for the next session.")
        assertEquals(port, store.read())
    }

    private fun checkCurrentPort(message: String) {
        rule.onNodeWithText("Check current listening port").performScrollTo().performClick()
        await(message)
    }

    private fun await(text: String) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
}
