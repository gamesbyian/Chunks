package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
class RemoteListContinuityTest {
    @get:Rule val rule = createComposeRule()

    private val first = "https://seed.example/rutorrent/RPC2\u0000alice"
    private val second = "https://seed.example/rutorrent2/RPC2\u0000alice"

    private val accountA = requireNotNull(RemoteListContinuity.tagOf(first))
    private val accountB = requireNotNull(RemoteListContinuity.tagOf(second))

    @Test fun eachExactAccountKeepsItsOwnPositionAndSearch() {
        val continuity = RemoteListContinuity()
        val a = continuity.listState(accountA)
        assertSame("route switches reuse the same list state", a, continuity.listState(accountA))
        val b = continuity.listState(accountB)
        assertTrue("another numbered instance never inherits a position", a !== b)
        continuity.rememberQuery(accountA, "ubuntu")
        assertEquals("ubuntu", continuity.query(accountA))
        assertEquals("", continuity.query(accountB))
        continuity.rememberQuery(null, "ignored")
        assertEquals("", continuity.query(null))
    }

    @Test fun savedStateHoldsOnlyADigestNotTheEndpointOrUser() {
        val tag = accountA.digest
        assertEquals(24, tag.length)
        assertFalse(tag.contains("seed") || tag.contains("alice"))
        assertTrue(accountA != accountB)
    }

    @Test fun positionAndSearchSurviveRecreationForTheSameAccountOnly() {
        val tester = StateRestorationTester(rule)
        var restored: RemoteListContinuity? = null
        tester.setContent {
            val continuity = rememberSaveable(saver = RemoteListContinuity.Saver) {
                RemoteListContinuity()
            }
            restored = continuity
            LazyColumn(Modifier.fillMaxSize(), state = continuity.listState(accountA)) {
                items(200) { Text("Row $it", Modifier.height(48.dp)) }
            }
        }
        rule.runOnIdle { restored!!.rememberQuery(accountA, "debian") }
        rule.runOnIdle {
            runBlocking { restored!!.listState(accountA).scrollToItem(120) }
        }
        rule.onNodeWithText("Row 120").assertExists()
        tester.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("Row 120").assertExists()
        rule.runOnIdle {
            val again = restored!!
            assertEquals(120, again.listState(accountA).firstVisibleItemIndex)
            assertEquals("debian", again.query(accountA))
            assertEquals("", again.query(accountB))
            assertEquals(0, again.listState(accountB).firstVisibleItemIndex)
        }
    }
}
