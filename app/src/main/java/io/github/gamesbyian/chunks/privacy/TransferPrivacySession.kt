package io.github.gamesbyian.chunks.privacy

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * In-memory session authorisation for local transfers and separate rTorrent
 * profiles. This class contains no Android UI, credentials or persisted unlock
 * tokens. A new process MUST construct a new controller, initially locked.
 *
 * BiometricPrompt/Keyguard auth, settings storage, notification/recents redaction
 * and guarded Compose routes remain separate mandatory integration gates.
 */
internal enum class TransferLockMode {
    NEVER,
    ONCE_PER_PROCESS,
    EACH_FOREGROUND_RETURN,
    AFTER_FIVE_MINUTES_BACKGROUND,
    EVERY_ENTRY
}

/** What Android accepts for a lock: its default, only the PIN, pattern or password, or only a strong biometric. */
internal enum class TransferUnlockMethod(private val labelMessage: Message) {
    BIOMETRIC_OR_SCREEN_LOCK(message("privacy.transfer_privacy_session.fingerprint_face_or_screen_lock", "Fingerprint, face or screen lock")),
    SCREEN_LOCK_ONLY(message("privacy.transfer_privacy_session.screen_lock_only_pin_pattern_or_password",
        "Screen lock only (PIN, pattern or password)")),
    STRONG_BIOMETRIC_ONLY(message("privacy.transfer_privacy_session.fingerprint_or_face_only", "Fingerprint or face only"));
    val label: String get() = labelMessage.text
}

internal class TransferPrivacySession(
    /**
     * Called after a grant, a manual/EVERY_ENTRY lock or a background expiry changes what a scope may show, so
     * surfaces that read [mayView] outside the gate that changed it (combined Transfers'
     * typed-client rows) redraw at once. Never called from [configure] or [mayView], which run
     * during composition.
     */
    private val onVisibilityChanged: () -> Unit = {},
    private val elapsedRealtimeMillis: () -> Long
) {
    companion object { private const val FIVE_MINUTES_MS = 300_000L }

    data class Ticket internal constructor(
        val scope: String,
        val generation: Long,
        val nonce: Long
    )

    private data class Gate(
        var mode: TransferLockMode,
        var generation: Long = 0,
        var authorized: Boolean = false,
        var challengeNonce: Long? = null,
        var policyChangeNonce: Long? = null,
        var leftBackgroundAt: Long? = null,
        /** Locked by its timer during a check in the background; reported on the next return. */
        var expiredUnreported: Boolean = false
    )

    private val gates = LinkedHashMap<String, Gate>()
    private var nextNonce = 1L

    /** Initial policy is locked unless explicitly NEVER. Changing any enabled
     * policy requires current device auth (outside this class). */
    @Synchronized
    fun configure(scope: String, mode: TransferLockMode, authenticatedForChange: Boolean): Boolean {
        require(scope.isNotBlank() && scope.length <= 512) { tr("common.invalid_privacy_scope", "Invalid privacy scope") }
        val existing = gates[scope]
        if (existing != null && existing.mode == mode) return true
        if (existing != null && existing.mode != TransferLockMode.NEVER &&
            !authenticatedForChange) return false
        gates[scope] = Gate(mode, generation = (existing?.generation ?: 0) + 1)
        return true
    }

    /**
     * No state is shared between scopes. A null/unconfigured scope defaults
     * to visible for opt-in usability, never to global auth reuse.
     */
    @Synchronized
    fun mayView(scope: String): Boolean {
        val gate = gates[scope] ?: return true
        expireBackgroundIfNeeded(gate)
        return gate.mode == TransferLockMode.NEVER || gate.authorized
    }

    /** Authorization for interaction follows the same gate as disclosure. */
    @Synchronized
    fun mayAct(scope: String) = mayView(scope)

    /**
     * Exactly one pending UI prompt per scope. A second concurrent prompt is
     * refused. A stale callback cannot unlock a policy after Lock now, scope
     * exit or a policy change.
     */
    @Synchronized
    fun beginUnlock(scope: String): Ticket? {
        val gate = gates[scope] ?: return null
        if (gate.mode == TransferLockMode.NEVER || mayView(scope) ||
            gate.challengeNonce != null) return null
        val ticket = Ticket(scope, gate.generation, nextNonce++)
        gate.challengeNonce = ticket.nonce
        return ticket
    }

    @Synchronized
    fun finishUnlock(ticket: Ticket, deviceAuthenticated: Boolean): Boolean {
        val gate = gates[ticket.scope] ?: return false
        if (gate.generation != ticket.generation ||
            gate.challengeNonce != ticket.nonce) return false
        gate.challengeNonce = null
        if (!deviceAuthenticated || gate.mode == TransferLockMode.NEVER) return false
        gate.authorized = true
        gate.leftBackgroundAt = null
        onVisibilityChanged()
        return true
    }

    /**
     * Disabling or changing an enabled policy needs a DISTINCT fresh platform
     * authentication, not a prior session unlock. In-flight callbacks are
     * invalidated on background or manual Lock now.
     */
    @Synchronized
    fun beginPolicyChange(scope: String): Ticket? {
        val gate = gates[scope] ?: return null
        if (gate.mode == TransferLockMode.NEVER || !mayView(scope) ||
            gate.policyChangeNonce != null || gate.challengeNonce != null) return null
        val ticket = Ticket(scope, gate.generation, nextNonce++)
        gate.policyChangeNonce = ticket.nonce
        return ticket
    }

    @Synchronized
    fun finishPolicyChange(ticket: Ticket, deviceAuthenticated: Boolean): Boolean {
        val gate = gates[ticket.scope] ?: return false
        if (gate.generation != ticket.generation ||
            gate.policyChangeNonce != ticket.nonce) return false
        gate.policyChangeNonce = null
        return deviceAuthenticated && gate.authorized &&
            gate.mode != TransferLockMode.NEVER
    }

    @Synchronized
    fun onCancelPolicyChange(ticket: Ticket) {
        val gate = gates[ticket.scope] ?: return
        if (gate.generation == ticket.generation &&
            gate.policyChangeNonce == ticket.nonce) gate.policyChangeNonce = null
    }

    /** Manual lock affects only its specific engine/profile. */
    @Synchronized
    fun lockNow(scope: String) {
        val gate = gates[scope] ?: return
        gate.generation++
        gate.authorized = false
        gate.challengeNonce = null
        gate.policyChangeNonce = null
        gate.leftBackgroundAt = null
        onVisibilityChanged()
    }

    /** App-wide background transition; does not pause torrent engines. */
    @Synchronized
    fun onBackground() {
        val now = elapsedRealtimeMillis()
        var revoked = false
        for (gate in gates.values) {
            // A platform prompt that leaves the foreground must not deliver a
            // delayed success to this session. Keep an existing once-per-process
            // grant intact, but revoke the pending prompt generation everywhere.
            if (gate.challengeNonce != null || gate.policyChangeNonce != null) {
                gate.generation++
                gate.challengeNonce = null
                gate.policyChangeNonce = null
            }
            when (gate.mode) {
                TransferLockMode.EACH_FOREGROUND_RETURN -> {
                    revoked = revoked || gate.authorized
                    gate.generation++
                    gate.authorized = false
                    gate.challengeNonce = null
                    gate.policyChangeNonce = null
                }
                TransferLockMode.AFTER_FIVE_MINUTES_BACKGROUND -> {
                    if (gate.leftBackgroundAt == null) gate.leftBackgroundAt = now
                }
                else -> Unit
            }
        }
        if (revoked) onVisibilityChanged()
    }

    /** A bad/reversed monotonic clock fails closed when expiry matters. */
    @Synchronized
    fun onForeground() {
        var revoked = false
        for (gate in gates.values) {
            val before = gate.authorized
            expireBackgroundIfNeeded(gate)
            revoked = revoked || (before && !gate.authorized) || gate.expiredUnreported
            gate.expiredUnreported = false
            gate.leftBackgroundAt = null
        }
        if (revoked) onVisibilityChanged()
    }

    /** Called when leaving a protected transfer surface, not during rotation. */
    @Synchronized
    fun onExit(scope: String) {
        val gate = gates[scope] ?: return
        if (gate.mode == TransferLockMode.EVERY_ENTRY) lockNow(scope)
    }

    @Synchronized
    fun onCancelUnlock(ticket: Ticket) {
        val gate = gates[ticket.scope] ?: return
        if (gate.generation == ticket.generation && gate.challengeNonce == ticket.nonce)
            gate.challengeNonce = null
    }

    /** The scopes a person is looking at under a lock, to restore after Android's own screen replaced Chunks. */
    @Synchronized
    fun unlockedScopes(): Set<String> =
        gates.filterValues { it.mode != TransferLockMode.NEVER && it.authorized }.keys.toSet()

    private fun expireBackgroundIfNeeded(gate: Gate) {
        if (gate.mode != TransferLockMode.AFTER_FIVE_MINUTES_BACKGROUND) return
        val away = gate.leftBackgroundAt ?: return
        val now = elapsedRealtimeMillis()
        if (now < away || now - away >= FIVE_MINUTES_MS) {
            gate.generation++
            gate.expiredUnreported = gate.expiredUnreported || gate.authorized
            gate.authorized = false
            gate.challengeNonce = null
            gate.policyChangeNonce = null
            gate.leftBackgroundAt = null
        }
    }
}
