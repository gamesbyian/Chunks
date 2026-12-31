package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.LocalEngineService
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.TransferCollectionStore
import java.lang.ref.WeakReference
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Asks Android for a fresh confirmation before a sensitive action while a transfer lock is on.
 * It only adds to the action's own review: that review still names the exact target, and an
 * authentication by itself never chooses or widens it. With no lock, or with the option off,
 * the action runs at once.
 */
internal object SensitiveActionConfirmation {
    /** A batch of this many jobs counts as a broad change even when it can be undone. */
    const val BROAD_BATCH = 10

    /** One Android prompt. Replaced in tests, which have no biometric or keyguard screen. */
    internal var prompt: (Activity, String, TransferUnlockMethod, (Boolean) -> Unit) -> Unit = ::askAndroid

    private class Confirmation(activity: Activity) {
        private val owner = WeakReference(activity)
        fun live() = owner.get()?.isDestroyed == false
    }

    private var waiting: Confirmation? = null

    /** [always] asks even with no transfer lock on: for the one action that lets saved passwords leave the app. */
    fun request(context: Context, title: String, scope: String?, always: Boolean = false, action: () -> Unit) {
        val policy = TransferPrivacyPolicyStore(context)
        fun requiredMethods() = policy.sensitiveMethods(scope)
            .ifEmpty { if (always) setOf(TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK) else emptySet() }
        val needed = requiredMethods()
        if (needed.isEmpty()) return action()
        val activity = context.activityOrNull()
        if (activity == null || !TransferDeviceAuthenticator.hasSecureLock(activity)) {
            refused(context, tr("privacy.sensitive_action_confirmation.set_up_a_screen_lock_in_android",
                "Set up a screen lock in Android Settings first. Nothing was changed."))
            return
        }
        if (waiting?.live() == true) return
        val request = Confirmation(activity)
        waiting = request
        val methods = needed.iterator()

        fun askNext() {
            prompt(activity, title, methods.next()) { confirmed ->
                if (waiting !== request) return@prompt
                val stillApproved = confirmed && request.live() && requiredMethods() == needed
                if (stillApproved && methods.hasNext()) {
                    askNext()
                } else {
                    waiting = null
                    if (stillApproved) action()
                    else refused(context, tr("privacy.sensitive_action_confirmation.not_confirmed_nothing_was_changed",
                        "Not confirmed. Nothing was changed."))
                }
            }
        }
        askNext()
    }

    private fun refused(context: Context, message: String) =
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()

    /** One system confirmation, on every supported Android version. */
    fun askAndroid(activity: Activity, title: String, method: TransferUnlockMethod, finished: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q) {
            val foreground = TransferPrivacyRuntime.lifecycleRevision
            TransferDeviceAuthenticator.authenticate(activity, title, method) {
                finished(it && foreground == TransferPrivacyRuntime.lifecycleRevision)
            }
            return
        }
        // Android 10 opens its own screen, so Chunks goes to the background and relocks what it must.
        // The same person just passed the same check: what was open before it is open again after it.
        val intent = TransferDeviceAuthenticator.android10CredentialIntent(activity, title)
        val registry = (activity as? ComponentActivity)?.activityResultRegistry
        if (intent == null || registry == null) return finished(false)
        val session = TransferPrivacyRuntime.session
        val open = session.unlockedScopes()
        val policyRevision = TransferPrivacyPolicyStore.revision
        var launcher: ActivityResultLauncher<android.content.Intent>? = null
        // An Android-restored result from another request has a different key.
        val requestKey = "chunks-sensitive-action-${UUID.randomUUID()}"
        launcher = registry.register(requestKey, ActivityResultContracts.StartActivityForResult()) { result ->
            val active = launcher ?: return@register
            launcher = null
            // ActivityResultRegistry removes the in-flight code after this callback.
            activity.mainExecutor.execute(active::unregister)
            val passed = result.resultCode == Activity.RESULT_OK && !activity.isDestroyed &&
                policyRevision == TransferPrivacyPolicyStore.revision && TransferDeviceAuthenticator.hasSecureLock(activity)
            if (passed) open.forEach { scope -> session.beginUnlock(scope)?.let { session.finishUnlock(it, true) } }
            finished(passed)
        }
        try { requireNotNull(launcher).launch(intent) } catch (_: RuntimeException) {
            launcher?.unregister()
            launcher = null
            finished(false)
        }
    }
}

/** Runs an action, after a fresh Android confirmation when the lock asks for one. */
internal typealias SensitiveActionGate = (title: String, action: () -> Unit) -> Unit

/** A fresh Android confirmation every time, also on an unlocked device without a transfer lock. Without a screen lock it refuses. */
@Composable
internal fun rememberDisclosureGate(): SensitiveActionGate {
    val context = LocalContext.current
    return remember(context) { { title, action -> SensitiveActionConfirmation.request(context, title, null, always = true, action) } }
}

/** A change to [SensitiveActionConfirmation.BROAD_BATCH] or more transfers asks first; a smaller one runs at once. */
@Composable
internal fun rememberBroadChangeGate(): (count: Int, action: () -> Unit) -> Unit {
    val gate = rememberSensitiveActionGate()
    return remember(gate) { { count, action ->
        if (count >= SensitiveActionConfirmation.BROAD_BATCH) gate(tr("privacy.sensitive_action_confirmation.change_transfers",
            "Change {count} transfers",
            count), action) else action()
    } }
}

/** For controls of one client, [scope] is its lock. Without one, any enabled lock asks. */
@Composable
internal fun rememberSensitiveActionGate(scope: String? = LocalPrivacyScope.current): SensitiveActionGate {
    val context = LocalContext.current
    return remember(context, scope) { { title, action -> SensitiveActionConfirmation.request(context, title, scope, action = action) } }
}

/**
 * The first-run offer of a transfer lock for this device. Android's own prompt runs first, so a lock is
 * never turned on that this person cannot open; success also opens it for this session.
 */
@Composable
internal fun FirstRunLockOffer() {
    val context = LocalContext.current
    val activity = LocalActivity.current ?: return
    val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
    val on = remember(TransferPrivacyPolicyStore.revision) { TransferPrivacyPolicyStore(context).mode(scope) != TransferLockMode.NEVER }
    var asking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    androidx.compose.material3.Card(Modifier.fillMaxWidth(), shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp)) {
        androidx.compose.foundation.layout.Column(Modifier.padding(16.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
            Text(if (on) tr("privacy.sensitive_action_confirmation.your_transfers_on_this_device_are_locked",
                "Your transfers on this device are locked with Android's screen lock. Change this in Options, Privacy & " +
                "authentication.")
                else tr("privacy.sensitive_action_confirmation.you_can_lock_your_transfers_with_this",
                    "You can lock your transfers with this device's fingerprint, face or screen lock. Downloads keep running while " +
                    "they are locked. A connected client has its own lock in its Options."),
                style = MaterialTheme.typography.bodyMedium)
            if (!on) OutlinedButton(enabled = !asking, modifier = Modifier.heightIn(min = 48.dp).testTag(FIRST_RUN_LOCK_TAG), onClick = {
                problem = null
                if (!TransferDeviceAuthenticator.hasSecureLock(activity)) problem = tr("privacy.sensitive_action_confirmation.set_up_a_screen_lock_in_android_2",
                    "Set up a screen lock in Android Settings first.")
                else {
                    asking = true
                    SensitiveActionConfirmation.prompt(activity, tr("privacy.sensitive_action_confirmation.lock_chunks_transfers",
                        "Lock Chunks transfers"), TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK) { passed ->
                        asking = false
                        val session = TransferPrivacyRuntime.session
                        if (!passed) problem = tr("privacy.sensitive_action_confirmation.not_confirmed_the_lock_is_off",
                            "Not confirmed. The lock is off.")
                        else if (TransferPrivacyPolicyStore(context).setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = false)) {
                            session.configure(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = false)
                            session.beginUnlock(scope)?.let { session.finishUnlock(it, true) }
                            LocalEngineService.redactActiveNotification(context)
                        } else problem = tr("privacy.sensitive_action_confirmation.the_lock_could_not_be_saved",
                            "The lock could not be saved.")
                    }
                }
            }) { GlyphLabel(R.drawable.chunks_glyph_privacy, tr("privacy.sensitive_action_confirmation.lock_transfers", "Lock transfers")) }
            problem?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}

internal const val FIRST_RUN_LOCK_TAG = "chunks.first_run_lock"
