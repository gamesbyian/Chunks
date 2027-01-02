package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteSmartConnect
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.util.Collections
import java.util.Date
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A torrent opened from Android after hours away: the remembered rTorrent account signs in again by itself, in Add, with the
 * source kept and nothing sent. The app is real, the server is a loopback double that can refuse a login or not answer, and
 * software keys stand in for the Android Keystore. JVM evidence only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class RememberedReconnectTest {
    // The older rule resumes a sign-in on a network thread, which the app never does, and a redraw at that moment then fails.
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val wood = FakeRTorrent().apply { login = "alice:right" }
    private val oak = FakeRTorrent().apply { login = "bob:right" }
    private val woodLogin = RemoteCredentials(wood.endpoint, "alice", "right")
    private val oakLogin = RemoteCredentials(oak.endpoint, "bob", "right")
    private val owner = LocalAddAttemptOwner()
    private val session = RemoteSessionOwner()
    private val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)

    @Before fun keys() {
        Security.addProvider(SoftKeystore())
        listOf(RememberedRemoteLogin.PREFS, RememberedRemoteProfileRoster.PREFS).forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    @After fun stop() {
        owner.addAttemptScope.cancel()
        listOf(woodLogin, oakLogin).forEach { lock(it, TransferLockMode.NEVER) }
        wood.close(); oak.close()
        Security.removeProvider("AndroidKeyStore")
    }

    private fun remember(login: RemoteCredentials, name: String) = assertTrue(RemoteCredentialLock.saveVerifiedPairIfCurrent(
        RememberedRemoteLogin(context), RememberedRemoteProfileRoster(context), login, RemoteCredentialLock.beginConnection(), name))

    private fun lock(login: RemoteCredentials, mode: TransferLockMode) {
        val scope = requireNotNull(RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(RemoteVerifiedUiIdentity.aliasScopeOf(login)))
        assertTrue(TransferPrivacyPolicyStore(context).setMode(scope, mode, true))
        assertTrue(TransferPrivacyRuntime.session.configure(scope, mode, true))
    }

    private fun open(shared: Boolean = true): StateRestorationTester {
        if (shared) owner.offerAdd(ExternalAddSource.Magnet(magnet))
        val app = StateRestorationTester(rule)
        app.setContent { ChunksTheme { androidx.compose.material3.Surface { ChunksApp(owner, session) } } }
        rule.awaitAppShell()
        return app
    }

    private fun wait(what: String, ms: Long = 20_000, done: () -> Boolean) =
        try { rule.waitUntil(ms) { rule.runOnIdle(done) } } catch (late: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("$what: phase=${session.reconnect.phase} ${session.reconnect.message} | " +
                rule.onAllNodes(hasText("", substring = true), useUnmergedTree = true).fetchSemanticsNodes().flatMap { node ->
                    node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }.orEmpty().map { it.text } }
                    .joinToString(" | ") { it.take(70) }, late) }

    private fun shown(text: String) = rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun choose(name: String) = rule.onNode(hasContentDescription("Connect to $name before adding")).performScrollTo().performClick()
    private fun quiet(ms: Long) { rule.mainClock.advanceTimeBy(ms); Thread.sleep(300); rule.waitForIdle() }
    private fun nothingSent() { assertTrue(wood.loads().isEmpty()); assertTrue(oak.loads().isEmpty()) }

    @Test fun aSharedTorrentFindsTheRememberedClientConnectedWithoutLeavingAdd() {
        remember(woodLogin, "Wood")
        open()
        wait("signs in from Add") { session.server.value != null }
        assertEquals(RemoteVerifiedUiIdentity.aliasScopeOf(woodLogin), session.aliasScope.value)
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        wait("goes to Wood") { owner.addDestination.value is UniversalAddRouteTarget.RTorrent }
        assertFalse("no sign-in form", shown("Seedbox hostname, ruTorrent URL or RPC address"))
        nothingSent()
    }

    @Test fun choosingASavedClientStaysInAddAndRecoversWhenTheServerIsBack() {
        remember(woodLogin, "Wood")
        wood.away = true
        open()
        choose("Wood")
        wait("says so") { shown("Wood can't be reached") || shown("Connecting to Wood") }
        wait("tried") { wood.dropped.get() > 0 }
        rule.onRoot().captureRoboImage("build/chunks-visual/add-reconnecting.png")
        assertFalse(shown("Seedbox hostname, ruTorrent URL or RPC address"))
        wood.away = false
        wait("recovers by itself", 60_000) { session.server.value != null }
        wait("Add goes on") { shown("Add transfer") && !shown("can't be reached") }
        assertEquals(magnet, owner.sourceDraft.value)
        assertEquals(UniversalAddRouteTarget.RTorrent(session.aliasScope.value), owner.addDestination.value)
        nothingSent()
    }

    @Test fun aRefusedLoginIsSentOnceAndAsksForThePerson() {
        remember(woodLogin, "Wood")
        wood.login = "alice:changed"
        open()
        choose("Wood")
        wait("asks") { shown("Wood refused the saved login.") }
        rule.onRoot().captureRoboImage("build/chunks-visual/add-login-refused.png")
        val sent = wood.refused.get()
        quiet(120_000)
        assertEquals("no more tries", sent, wood.refused.get())
        rule.onNodeWithTag("add-reconnect-sign-in").performScrollTo().performClick()
        wait("the form opens") { shown("Seedbox hostname, ruTorrent URL or RPC address") }
        assertNull(session.server.value)
        nothingSent()
    }

    /** Every text a person or a screen reader could get from the screen, however it is stored. */
    private fun everything(): String = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("any") { true }, useUnmergedTree = true)
        .fetchSemanticsNodes().joinToString("\n") { node -> node.config.joinToString { "${it.key.name}=${it.value}" } }
    private fun eye() = rule.onAllNodes(hasContentDescription("Show password")).fetchSemanticsNodes().size
    private fun tag(name: String) = rule.onNodeWithTag(name).performScrollTo()

    /** The sign-in form for a saved client that refused its saved login. */
    private fun refusedForm(): StateRestorationTester {
        wood.login = "alice:changed"
        val app = open()
        choose("Wood")
        wait("asks") { shown("Wood refused the saved login.") }
        rule.onNodeWithTag("add-reconnect-sign-in").performScrollTo().performClick()
        wait("the form opens") { shown("Seedbox hostname, ruTorrent URL or RPC address") }
        return app
    }

    @Test fun afterTheAppWasStoppedTheFormHasNoPasswordAtAll() {
        val secret = "s3cret-Wood-7781"
        remember(RemoteCredentials(wood.endpoint, "alice", secret), "Wood")
        val app = refusedForm()
        tag(SECRET_SAVED)
        app.emulateSavedInstanceStateRestore()
        rule.awaitAppShell()
        wait("the form is back") { shown("Seedbox hostname, ruTorrent URL or RPC address") }
        assertFalse(everything().contains(secret))
        // Not even a saved one to use: a restored draft may name another server.
        assertEquals(0, rule.onAllNodes(hasTestTag(SECRET_SAVED)).fetchSemanticsNodes().size)
        nothingSent()
    }

    @Test fun aSavedPasswordIsUsedButCannotBeRead() {
        val secret = "s3cret-Wood-7781"
        val login = RemoteCredentials(wood.endpoint, "alice", secret)
        remember(login, "Wood")
        refusedForm()
        tag(SECRET_SAVED)
        rule.onRoot().captureRoboImage("build/chunks-visual/connection-password-saved.png")
        assertEquals("nothing to reveal", 0, eye())
        assertFalse(everything().contains(secret))

        tag(SECRET_REPLACE).performClick()
        assertEquals(1, eye())
        rule.onNode(hasContentDescription("Show password")).performScrollTo().performClick()
        assertFalse("the eye shows only what is typed now", everything().contains(secret))
        rule.onRoot().captureRoboImage("build/chunks-visual/connection-password-replace.png")
        tag(SECRET_KEEP).performClick()
        assertEquals(0, eye())

        // The saved password still signs in.
        wood.login = "alice:$secret"
        rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performScrollToNode(hasTestTag(ChunksSemantics.CONNECTION_CONNECT))
        rule.onNodeWithTag(ChunksSemantics.CONNECTION_CONNECT).performClick()
        wait("signs in with it") { session.server.value != null }
        assertFalse(everything().contains(secret))
        nothingSent()
    }

    @Test fun aSavedPasswordIsNotSentToAnotherAddressAndCanBeReplacedOrCleared() {
        val secret = "s3cret-Wood-7781"
        val draft = SecretDraft()
        rule.setContent { ChunksTheme { androidx.compose.material3.Surface { SecretInput(draft) } } }
        rule.runOnIdle { draft.useSaved(secret) }
        rule.onNodeWithTag(SECRET_SAVED).assertExists()
        assertFalse(everything().contains(secret)); assertFalse(draft.toString().contains(secret))
        assertEquals(secret, draft.use())

        rule.onNodeWithTag(SECRET_REPLACE).performClick()
        rule.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("new-one")
        rule.onNode(hasContentDescription("Show password")).performClick()
        assertTrue(shown("new-one")); assertFalse(everything().contains(secret))
        assertEquals("new-one", draft.use())

        rule.runOnIdle { draft.moved() }
        assertEquals("another server or account", "new-one", draft.use())
        rule.runOnIdle { draft.useSaved(secret) }
        rule.onNodeWithTag(SECRET_CLEAR).performClick()
        assertTrue(draft.isEmpty); assertEquals("", draft.use())
        rule.runOnIdle { draft.useSaved(secret); draft.moved() }
        assertTrue(draft.isEmpty)
    }

    @Test fun choosingAnotherSavedClientNeverUsesTheConnectedOne() {
        remember(oakLogin, "Oak")
        remember(woodLogin, "Wood")
        open()
        wait("the last one signs in") { session.server.value != null }
        choose("Oak")
        wait("then the chosen one") { session.aliasScope.value == RemoteVerifiedUiIdentity.aliasScopeOf(oakLogin) && session.server.value != null }
        assertEquals(UniversalAddRouteTarget.RTorrent(RemoteVerifiedUiIdentity.aliasScopeOf(oakLogin)), owner.addDestination.value)
        assertEquals(0, oak.refused.get()); assertEquals(0, wood.refused.get())
        nothingSent()
    }

    @Test fun aDeliberateDisconnectHoldsAfterTheAppIsClosed() {
        remember(woodLogin, "Wood")
        RememberedRemoteLogin(context).setSignedOut(true)
        open()
        quiet(10_000)
        assertNull(session.server.value)
        assertTrue("not even asked", wood.methods.isEmpty() && wood.dropped.get() == 0)
    }

    @Test fun nothingSignsInWhenLoginsAreNotRemembered() {
        remember(woodLogin, "Wood")
        assertTrue(RememberedRemoteLogin(context).setRememberingEnabled(false))
        open()
        quiet(10_000)
        assertNull(session.server.value)
        assertTrue(wood.methods.isEmpty())
    }

    @Test fun aLockedClientWaitsForItsUnlock() {
        remember(woodLogin, "Wood")
        lock(woodLogin, TransferLockMode.entries.first { it != TransferLockMode.NEVER })
        open()
        quiet(10_000)
        assertNull(session.server.value)
        assertTrue(wood.methods.isEmpty())
        lock(woodLogin, TransferLockMode.NEVER)
        wait("signs in once it may be seen") { session.server.value != null }
    }

    @Test fun recreationDoesNotSignInAgain() {
        remember(woodLogin, "Wood")
        val app = open(shared = false)
        wait("signs in from Transfers") { session.server.value != null }
        rule.waitForIdle()
        val live = session.server.value
        app.emulateSavedInstanceStateRestore()
        rule.awaitAppShell()
        quiet(5_000)
        assertTrue(live === session.server.value)
    }

    @Test fun onlyAPassingFailureIsTriedAgain() {
        fun failed(category: RemoteSmartConnect.Category) =
            ReconnectPolicy.passing(RemoteSmartConnect.ConnectionFailed(category, 1))
        assertEquals(setOf(RemoteSmartConnect.Category.NETWORK, RemoteSmartConnect.Category.SERVICE),
            RemoteSmartConnect.Category.entries.filter(::failed).toSet())
    }
}
