package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
        return StateRestorationTester(rule).apply { setContent { ChunksTheme { androidx.compose.material3.Surface { ChunksApp(owner, session) } } } }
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
        quiet(5_000)
        assertTrue(live === session.server.value)
    }

    @Test fun onlyAPassingFailureIsTriedAgain() {
        fun failed(category: RemoteSmartConnect.Category) =
            ReconnectPolicy.passing(RemoteSmartConnect.ConnectionFailed(category, 1))
        assertEquals(setOf(RemoteSmartConnect.Category.NETWORK, RemoteSmartConnect.Category.SERVICE),
            RemoteSmartConnect.Category.entries.filter(::failed).toSet())
    }

    private class SoftKeystore : Provider("AndroidKeyStore", 1.0, "Software keys for tests") {
        init { put("KeyStore.AndroidKeyStore", Spi::class.java.name) }
        class Spi : KeyStoreSpi() {
            override fun engineGetKey(alias: String, password: CharArray?): Key =
                SecretKeySpec(java.security.MessageDigest.getInstance("SHA-256").digest(alias.toByteArray()), "AES")
            override fun engineGetCertificateChain(alias: String?) = null
            override fun engineGetCertificate(alias: String?) = null
            override fun engineGetCreationDate(alias: String?): Date? = null
            override fun engineSetKeyEntry(a: String?, k: Key?, p: CharArray?, c: Array<out java.security.cert.Certificate>?) {}
            override fun engineSetKeyEntry(a: String?, k: ByteArray?, c: Array<out java.security.cert.Certificate>?) {}
            override fun engineSetCertificateEntry(a: String?, c: java.security.cert.Certificate?) {}
            override fun engineDeleteEntry(alias: String?) {}
            override fun engineAliases() = Collections.emptyEnumeration<String>()
            override fun engineContainsAlias(alias: String?) = true
            override fun engineSize() = 0
            override fun engineIsKeyEntry(alias: String?) = true
            override fun engineIsCertificateEntry(alias: String?) = false
            override fun engineGetCertificateAlias(cert: java.security.cert.Certificate?): String? = null
            override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) {}
            override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) {}
        }
    }
}
