package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.app.KeyguardManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.NoTransfersWelcome
import io.github.gamesbyian.chunks.TransferCollectionStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SensitiveActionConfirmationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val store get() = TransferPrivacyPolicyStore(rule.activity)
    private val a = "scope-a"
    private val b = "scope-b"
    private val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    private val asked = ArrayList<TransferUnlockMethod>()
    private var answer = true
    private var held: ((Boolean) -> Unit)? = null

    @Before fun fakePrompt() {
        secure(true)
        SensitiveActionConfirmation.prompt = { _: Activity, _, method, finished -> asked += method; finished(answer) }
    }
    @After fun restore() {
        SensitiveActionConfirmation.prompt = SensitiveActionConfirmation::askAndroid
        listOf(a, b, local).forEach {
            store.setMode(it, TransferLockMode.NEVER, true)
            TransferPrivacyRuntime.session.configure(it, TransferLockMode.NEVER, true)
        }
    }

    private fun secure(on: Boolean) =
        shadowOf(rule.activity.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(on)
    private fun lock(scope: String) = assertTrue(store.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, true))
    private fun runs(scope: String?): Boolean {
        var ran = false
        rule.runOnUiThread { SensitiveActionConfirmation.request(rule.activity, "Delete", scope) { ran = true } }
        return ran
    }

    @Test fun withoutALockNothingIsAsked() {
        assertTrue(runs(a)); assertTrue(runs(null))
        assertTrue(asked.isEmpty())
    }

    @Test fun aLockAsksByDefaultAndARefusalRunsNothing() {
        lock(a)
        assertTrue(runs(a))
        answer = false
        assertFalse(runs(a))
        assertEquals(2, asked.size)
    }

    @Test fun anotherClientsLockDoesNotAskButAMixedActionDoes() {
        lock(a)
        answer = false
        assertTrue(runs(b))
        assertFalse(runs(null))
    }

    @Test fun turningTheOptionOffNeedsAuthenticationAndANewLockTurnsItOnAgain() {
        lock(a)
        assertFalse(store.setConfirmsSensitive(a, false, authenticatedForChange = false))
        assertTrue(store.setConfirmsSensitive(a, false, authenticatedForChange = true))
        assertTrue(runs(a)); assertTrue(runs(null))
        assertTrue(asked.isEmpty())
        assertTrue(store.setMode(a, TransferLockMode.NEVER, true))
        lock(a)
        assertTrue(store.confirmsSensitive(a))
    }

    @Test fun everyDifferentStrictMethodHasToPass() {
        lock(a); lock(b)
        assertFalse(store.setMethod(a, TransferUnlockMethod.SCREEN_LOCK_ONLY, authenticatedForChange = false))
        assertTrue(store.setMethod(a, TransferUnlockMethod.SCREEN_LOCK_ONLY, true))
        assertTrue(runs(null))
        assertEquals(listOf(TransferUnlockMethod.SCREEN_LOCK_ONLY), asked)
        asked.clear()
        assertTrue(store.setMethod(b, TransferUnlockMethod.STRONG_BIOMETRIC_ONLY, true))
        assertTrue(runs(null))
        assertEquals(setOf(TransferUnlockMethod.SCREEN_LOCK_ONLY, TransferUnlockMethod.STRONG_BIOMETRIC_ONLY), asked.toSet())
    }

    @Test fun aRemovedScreenLockRefusesRatherThanSkips() {
        lock(a)
        secure(false)
        assertFalse(runs(a))
        assertTrue(asked.isEmpty())
    }

    /** Making a recovery file: the one way saved passwords leave the app. */
    @Test fun lettingSavedPasswordsOutAsksEveryTimeAndNeverWithoutAScreenLock() {
        fun discloses(): Boolean {
            var ran = false
            rule.runOnUiThread { SensitiveActionConfirmation.request(rule.activity, "Make a recovery file", null, always = true) { ran = true } }
            return ran
        }
        assertTrue(discloses()); assertTrue(discloses())
        assertEquals("asked each time, with no transfer lock on", 2, asked.size)
        answer = false
        assertFalse("cancelled or failed", discloses())
        asked.clear(); answer = true
        secure(false)
        assertFalse("no screen lock", discloses())
        assertTrue(asked.isEmpty())
    }

    @Test fun anEarlierCredentialPromptCannotAuthorizeNewPrivacyRequirements() {
        lock(a)
        SensitiveActionConfirmation.prompt = { _: Activity, _, method, finished ->
            asked += method
            held = finished
        }
        var changed = 0
        rule.runOnUiThread {
            SensitiveActionConfirmation.request(rule.activity, "Delete", a) { changed++ }
            assertTrue(store.setMethod(a, TransferUnlockMethod.STRONG_BIOMETRIC_ONLY, authenticatedForChange = true))
            requireNotNull(held)(true)
        }

        assertEquals(listOf(TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK), asked)
        assertEquals(0, changed)
    }

    @Test fun aSecondRequestWhileOneIsShownRunsNothing() {
        lock(a)
        SensitiveActionConfirmation.prompt = { _: Activity, _, _, finished -> held = finished }
        var first = 0; var second = 0
        rule.runOnUiThread {
            SensitiveActionConfirmation.request(rule.activity, "Delete", a) { first++ }
            SensitiveActionConfirmation.request(rule.activity, "Delete", a) { second++ }
            requireNotNull(held)(true)
        }
        assertEquals(1, first); assertEquals(0, second)
    }

    @Test
    @Config(sdk = [29])
    fun android10ReleasesTheCancelledCredentialRequestAfterDispatch() {
        val activity = rule.activity
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setIsKeyguardSecure(true)
        val answers = mutableListOf<Boolean>()
        rule.runOnUiThread {
            SensitiveActionConfirmation.askAndroid(activity, "Confirm", TransferUnlockMethod.SCREEN_LOCK_ONLY) {
                answers.add(it)
            }
        }
        val asked = requireNotNull(shadowOf(activity).nextStartedActivityForResult)
        rule.runOnUiThread { shadowOf(activity).receiveResult(asked.intent, Activity.RESULT_CANCELED, null) }
        rule.waitForIdle()
        rule.runOnUiThread {
            assertEquals(listOf(false), answers)
            assertFalse(activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, null))
        }
    }

    @Test fun aDestroyedOwnersCallbackCannotClearTheNewerRequest() {
        lock(a)
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        SensitiveActionConfirmation.prompt = { _, _, _, finished -> callbacks += finished }
        var old = 0
        var current = 0
        var overlapping = 0
        rule.runOnUiThread {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val replaced = controller.get()
            shadowOf(replaced.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
            SensitiveActionConfirmation.request(replaced, "Old request", a) { old++ }
            controller.pause().stop().destroy()
            SensitiveActionConfirmation.request(rule.activity, "Current request", a) { current++ }
            assertEquals(2, callbacks.size)
            callbacks.first()(true)
            SensitiveActionConfirmation.request(rule.activity, "Overlapping request", a) { overlapping++ }
            assertEquals(2, callbacks.size)
            callbacks.last()(true)
        }
        assertEquals(0, old)
        assertEquals(1, current)
        assertEquals(0, overlapping)
    }

    @Test fun anUnavailableBiometricFallsBackToTheScreenLock() {
        org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowBiometricManager>(
            rule.activity.getSystemService(android.hardware.biometrics.BiometricManager::class.java)).setCanAuthenticate(false)
        assertEquals(TransferUnlockMethod.SCREEN_LOCK_ONLY,
            TransferDeviceAuthenticator.effectiveMethod(rule.activity, TransferUnlockMethod.STRONG_BIOMETRIC_ONLY))
    }

    @Test fun firstRunOffersTheLockAndOnlyASuccessfulPromptTurnsItOn() {
        rule.setContent { ChunksTheme { NoTransfersWelcome(onAdd = {}, onConnections = {}) } }
        answer = false
        rule.onNodeWithTag(FIRST_RUN_LOCK_TAG).performClick()
        rule.onNodeWithText("Not confirmed. The lock is off.").assertExists()
        assertEquals(TransferLockMode.NEVER, store.mode(local))
        answer = true
        rule.onNodeWithTag(FIRST_RUN_LOCK_TAG).performClick()
        rule.waitForIdle()
        assertEquals(TransferLockMode.ONCE_PER_PROCESS, store.mode(local))
        assertTrue("this session stays open", TransferPrivacyRuntime.session.mayView(local))
        rule.onNodeWithTag(FIRST_RUN_LOCK_TAG).assertDoesNotExist()
    }

    @Test fun anUnlockedClientsPrivacyControlsOfferTheConfirmationSwitch() {
        lock(a)
        val session = TransferPrivacyRuntime.session
        session.configure(a, TransferLockMode.ONCE_PER_PROCESS, true)
        assertTrue(session.finishUnlock(requireNotNull(session.beginUnlock(a)), true))
        rule.setContent { ChunksTheme { ProtocolTransferPrivacyGate(a, "Deluge", onBack = {}) {} } }
        rule.onNodeWithText("Privacy & authentication").performClick()
        rule.onNode(isToggleable() and hasText("Ask again before deleting files", substring = true)).assertExists()
        rule.onNodeWithText("Unlock with: Fingerprint, face or screen lock").assertExists()
    }
}
