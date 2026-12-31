package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicBoolean
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Only process memory authorizes screens. The service must never inherit a
 * Chunks UI unlock, and successful device auth is not rTorrent authentication.
 */
internal object TransferPrivacyRuntime {
    /** Bumped when an unlock or lock changes what a scope may show (observable by Compose). */
    var visibilityRevision by mutableIntStateOf(0)
        private set
    val session = TransferPrivacySession(onVisibilityChanged = {
        visibilityRevision++
        // A sign-in from an imported file waits only while the same screens stay open.
        io.github.gamesbyian.chunks.SetupCompletion.dropSignIns()
    }) { SystemClock.elapsedRealtime() }
    /**
     * Bumped on every background and foreground transition. Consequential writes and one-shot
     * reviews compare it so nothing authorized before an app switch runs after it. Drafts, open
     * editors and results must NOT be keyed on it: they follow [visibilityRevision], which
     * changes only when a scope is actually locked or unlocked.
     */
    var lifecycleRevision by mutableIntStateOf(0)
        private set

    fun onForeground() {
        session.onForeground()
        lifecycleRevision++
    }

    fun onBackground() {
        session.onBackground()
        lifecycleRevision++
    }
}

/**
 * Android platform biometric/device-credential adapter. Minimum supported
 * Android version is API 29. API 29 uses the supported credential fallback
 * option, while API 30+ uses an explicit strong-biometric | device-credential
 * authenticator policy. No biometric templates or PIN values are accessible.
 */
internal object TransferDeviceAuthenticator {
    /** The unlock methods this device can perform now. The screen lock with biometrics is always offered. */
    fun availableMethods(context: Context): Set<TransferUnlockMethod> = buildSet {
        add(TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@buildSet
        if (can(context, BiometricManager.Authenticators.DEVICE_CREDENTIAL)) add(TransferUnlockMethod.SCREEN_LOCK_ONLY)
        if (can(context, BiometricManager.Authenticators.BIOMETRIC_STRONG)) add(TransferUnlockMethod.STRONG_BIOMETRIC_ONLY)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun can(context: Context, authenticators: Int): Boolean = try {
        context.getSystemService(BiometricManager::class.java)?.canAuthenticate(authenticators) ==
            BiometricManager.BIOMETRIC_SUCCESS
    } catch (_: RuntimeException) { false }

    /**
     * The way out when a biometric-only choice can no longer be met: Android itself asks for the
     * screen lock before it lets anyone remove enrolled biometrics, so the screen lock takes over.
     */
    fun effectiveMethod(context: Context, chosen: TransferUnlockMethod): TransferUnlockMethod =
        if (chosen in availableMethods(context)) chosen
        else if (chosen == TransferUnlockMethod.STRONG_BIOMETRIC_ONLY) TransferUnlockMethod.SCREEN_LOCK_ONLY
        else TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK

    fun hasSecureLock(activity: Activity): Boolean =
        try {
            activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
        } catch (_: RuntimeException) { false }

    /**
     * Android 10 (API 29) refuses the credential-enabled platform biometric
     * authenticate(CancellationSignal, ...) overload. The native Keyguard
     * confirmation activity is the supported PIN/pattern/password fallback.
     * Its ActivityResult is re-bound to a fresh scoped session ticket AFTER
     * returning; the old pending challenge is never trusted after onStop.
     */
    @Suppress("DEPRECATION")
    fun android10CredentialIntent(activity: Activity, title: String): Intent? =
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && hasSecureLock(activity)) {
            try {
                activity.getSystemService(KeyguardManager::class.java)
                    ?.createConfirmDeviceCredentialIntent(title,
                        tr("privacy.transfer_device_authenticator.confirm_your_android_screen_lock_for_chunks",
                            "Confirm your Android screen lock for Chunks."))
            } catch (_: Exception) { null }
        } else null

    /**
     * Caller owns returned CancellationSignal and MUST revoke its independent
     * generation-bound ticket when the screen is left or Android backgrounds.
     * A biometric mismatch is nonterminal; only success or final error replies.
     */
    fun authenticate(
        activity: Activity,
        title: String,
        method: TransferUnlockMethod = TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK,
        finished: (Boolean) -> Unit
    ): CancellationSignal? {
        if (!hasSecureLock(activity) ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // API 29 must use android10CredentialIntent with an ActivityResult
            // launcher; this method never pretends unsupported prompt success.
            finished(false)
            return null
        }
        val called = AtomicBoolean(false)
        val once: (Boolean) -> Unit = { successful ->
            if (called.compareAndSet(false, true)) finished(successful)
        }
        return try {
            val used = effectiveMethod(activity, method)
            val builder = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .setSubtitle(when {
                    used != method -> tr("privacy.transfer_device_authenticator.the_biometric_you_chose_is_not_available",
                        "The biometric you chose is not available now. Use your screen lock.")
                    used == TransferUnlockMethod.SCREEN_LOCK_ONLY -> tr("privacy.transfer_device_authenticator.use_your_device_screen_lock",
                        "Use your device screen lock.")
                    used == TransferUnlockMethod.STRONG_BIOMETRIC_ONLY -> tr("privacy.transfer_device_authenticator.use_your_device_fingerprint_or_face",
                        "Use your device fingerprint or face.")
                    else -> tr("privacy.transfer_device_authenticator.use_your_device_fingerprint_face_or_screen",
                        "Use your device fingerprint, face or screen lock.")
                })
            builder.setAllowedAuthenticators(when (used) {
                TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK -> BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                TransferUnlockMethod.SCREEN_LOCK_ONLY -> BiometricManager.Authenticators.DEVICE_CREDENTIAL
                TransferUnlockMethod.STRONG_BIOMETRIC_ONLY -> BiometricManager.Authenticators.BIOMETRIC_STRONG
            })
            // Android requires its own cancel button exactly when the screen lock is not offered.
            if (used == TransferUnlockMethod.STRONG_BIOMETRIC_ONLY)
                builder.setNegativeButton(tr("common.cancel", "Cancel"), activity.mainExecutor) { _, _ -> once(false) }
            val signal = CancellationSignal()
            builder.build().authenticate(
                signal, activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(
                        result: BiometricPrompt.AuthenticationResult
                    ) {
                        once(true)
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        once(false)
                    }
                }
            )
            signal
        } catch (_: Exception) {
            once(false)
            null
        }
    }
}
