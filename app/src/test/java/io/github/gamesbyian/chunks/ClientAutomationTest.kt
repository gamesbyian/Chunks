package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientAutomationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val ran = mutableListOf<String>()

    private fun steps(vararg failing: Pair<String, suspend () -> Unit>): ClientAutomation {
        val faults = failing.toMap()
        fun step(name: String): suspend () -> Unit = { ran += name; faults[name]?.invoke() }
        return ClientAutomation(step("feeds"), step("limits"), step("stalls"), step("routes"), step("handoff"), step("copies"))
    }
    private val all = listOf("feeds", "limits", "stalls", "routes", "handoff", "copies")

    @Test fun everyStepRunsInOneOrderWhateverFailedBeforeIt() = runBlocking {
        val broken: suspend () -> Unit = { throw IOException("gone") }
        steps(*all.map { it to broken }.toTypedArray()).run(context)
        assertEquals(all, ran)
    }

    @Test fun aStepsOwnTimeLimitIsAFailureAndNotTheEndOfThePass() = runBlocking {
        steps("feeds" to { withTimeout(20) { awaitCancellation() } }).run(context)
        assertEquals(all, ran)
    }

    @Test fun cancellingThePassEndsItInTheStepItWasIn() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val pass = launch { steps("limits" to { waiting.complete(Unit); awaitCancellation() }).run(context) }
        waiting.await()
        pass.cancel(); pass.join()
        assertEquals(listOf("feeds", "limits"), ran)
        ran.clear()
        val outer = runCatching { withTimeout(50) { steps("feeds" to { awaitCancellation() }).run(context) } }
        assertTrue(outer.exceptionOrNull() is TimeoutCancellationException)
        assertEquals("a limit around the whole pass is not one step's failure", listOf("feeds"), ran)
    }

    @Test fun aPassKeepsNoAuthorityAcrossASignInChange() {
        var signedIn = true
        val store = TransferPrivacyPolicyStore(context)
        val authority = PolicyAuthority("client-scope") { signedIn }
        assertTrue(authority.load(store))
        assertTrue(authority.current())
        signedIn = false
        assertFalse(authority.current())
    }
}
