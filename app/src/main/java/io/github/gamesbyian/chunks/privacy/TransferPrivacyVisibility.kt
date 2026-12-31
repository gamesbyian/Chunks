package io.github.gamesbyian.chunks.privacy

import android.app.Activity
import android.content.Context

/**
 * The same disclosure decision [LocalTransferPrivacyGate] and
 * [RemoteTransferPrivacyGate] make, for read-only surfaces (the combined
 * Transfers view) that summarize a scope without composing its full gate.
 * It never unlocks anything: a locked scope stays locked until the user
 * opens that environment's own screen and authenticates there.
 */
internal object TransferPrivacyVisibility {
    data class Decision(val mayShow: Boolean, val needsSecureWindow: Boolean)

    val LOCKED = Decision(mayShow = false, needsSecureWindow = true)
    private val OPEN = Decision(mayShow = true, needsSecureWindow = false)
    private val PROTECTED = Decision(mayShow = true, needsSecureWindow = true)

    /** Pure rule. A failed configure falls back to a locking mode, never to NEVER. */
    fun decide(savedMode: TransferLockMode, synchronized: Boolean, deviceSecure: Boolean,
               sessionMayView: Boolean): Decision {
        // A live session refusing a stored policy is a conflicting identity/
        // authorization boundary. Its old grant is not evidence for the new
        // policy, even when the device is secure and mayView() returns true.
        return when {
            !synchronized -> LOCKED
            savedMode == TransferLockMode.NEVER -> OPEN
            deviceSecure && sessionMayView -> PROTECTED
            else -> LOCKED
        }
    }

    fun observe(
        mode: TransferLockMode, scope: String, session: TransferPrivacySession, secure: () -> Boolean
    ): Decision {
        if (!session.configure(scope, mode, authenticatedForChange = false)) return LOCKED
        if (mode == TransferLockMode.NEVER) return OPEN
        val granted = session.mayView(scope)
        return if (granted && secure()) PROTECTED else LOCKED
    }

    fun current(context: Context, activity: Activity?, scope: String): Decision =
        observe(TransferPrivacyPolicyStore(context).mode(scope), scope, TransferPrivacyRuntime.session) {
            activity != null && TransferDeviceAuthenticator.hasSecureLock(activity)
        }
}
