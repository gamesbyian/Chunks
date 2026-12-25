package io.github.gamesbyian.chunks.privacy

import android.content.Context
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.LocalCompletionNotices
import io.github.gamesbyian.chunks.WatchedFolderNotice
import androidx.compose.runtime.mutableIntStateOf
import java.security.MessageDigest

/**
 * Device-local privacy POLICY only. Never persists authorisation, successful
 * biometric callbacks, challenge tickets, credentials or transfer metadata.
 * An enabled policy is read into a freshly locked TransferPrivacySession on
 * every new process.
 */
internal class TransferPrivacyPolicyStore(context: Context) {
    companion object {
        // One shared revision for all store instances in this process. The
        // combined view observes it to invalidate old off-main-thread reads.
        private val policyRevision = mutableIntStateOf(0)
        // Coordinate migration and policy edits across independently-created stores.
        private val policyWriteLock = Any()
        private const val POLICY = "policy_"
        private const val METHOD = "method_"
        private const val CONFIRM = "confirm_"
        val revision: Int get() = policyRevision.intValue
        private fun changed() {
            synchronized(policyRevision) {
                policyRevision.intValue++
            }
        }
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(
        "chunks_transfer_privacy_policy_v1", Context.MODE_PRIVATE
    )

    private fun key(scope: String): String = POLICY + digest(scope)

    private fun digest(scope: String): String {
        require(scope.isNotBlank() && scope.length <= 512) { "Invalid privacy scope" }
        return MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun storedMode(scope: String): TransferLockMode {
        val entry = key(scope)
        if (!prefs.contains(entry)) return TransferLockMode.NEVER
        val wire = try { prefs.getString(entry, null) } catch (_: ClassCastException) { null }
        return TransferLockMode.entries.firstOrNull { it.name == wire }
            ?: TransferLockMode.ONCE_PER_PROCESS
    }

    /**
     * Legacy releases trimmed HTTP usernames. A previously enabled lock must
     * remain enabled for its exact principal even after switching identity
     * digests. The scope factory associates this exact hashed scope with the
     * old hashed scope, without persisting raw credentials.
     * Never reuse authentication tickets or copy disabled policies.
     * If persistence fails, return the restrictive old policy for this read.
     */
    fun mode(scope: String): TransferLockMode = synchronized(policyWriteLock) {
        val exactKey = key(scope)
        if (prefs.contains(exactKey)) return@synchronized storedMode(scope)
        val legacy = RemoteTransferPrivacyScope.legacyForScope(scope)
            ?: return@synchronized TransferLockMode.NEVER
        val oldKey = key(legacy)
        if (!prefs.contains(oldKey)) return@synchronized TransferLockMode.NEVER
        val previous = storedMode(legacy)
        if (previous == TransferLockMode.NEVER) return@synchronized previous
        if (prefs.edit().putString(exactKey, previous.name).commit()) changed()
        previous
    }

    /** Serialize the final count-only post with Local lock activation and notice withdrawal. */
    fun postIfLocalVisible(post: () -> Unit): Boolean = synchronized(policyWriteLock) {
        if (mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) != TransferLockMode.NEVER) return@synchronized false
        post()
        true
    }

    /**
     * Changing an already-enabled policy must follow a fresh platform auth,
     * including for disabling it. A failing durable commit is never success.
     */
    fun setMode(scope: String, mode: TransferLockMode,
                authenticatedForChange: Boolean): Boolean = synchronized(policyWriteLock) {
        val current = mode(scope)
        if (current == mode) return@synchronized true
        if (current != TransferLockMode.NEVER && !authenticatedForChange)
            return@synchronized false
        try {
            if (mode != TransferLockMode.NEVER) io.github.gamesbyian.chunks.discovery.FeedIntakeNotice.clear(app)
            if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && mode != TransferLockMode.NEVER) {
                WatchedFolderNotice.clear(app)
                LocalCompletionNotices.withdraw(app)
            }
            val editor = prefs.edit()
            // Each new lock starts with the defaults: any accepted method, and asking before sensitive actions.
            if (mode == TransferLockMode.NEVER) editor.remove(METHOD + digest(scope)).remove(CONFIRM + digest(scope))
            val legacy = RemoteTransferPrivacyScope.legacyForScope(scope)
            // Disabling a migrated lock leaves a marker: otherwise the old
            // legacy key would re-enable protection at the next process start.
            if (mode == TransferLockMode.NEVER &&
                legacy != null && prefs.contains(key(legacy)))
                editor.putString(key(scope), TransferLockMode.NEVER.name)
            else if (mode == TransferLockMode.NEVER) editor.remove(key(scope))
            else editor.putString(key(scope), mode.name)
            val committed = editor.commit()
            if (committed) changed()
            committed
        } catch (_: RuntimeException) {
            false
        }
    }

    /** How this scope is unlocked. An unreadable value means Android's own default, never a missing check. */
    fun method(scope: String): TransferUnlockMethod = methodAt(digest(scope))

    private fun methodAt(digest: String): TransferUnlockMethod {
        val wire = try { prefs.getString(METHOD + digest, null) } catch (_: ClassCastException) { null }
        return TransferUnlockMethod.entries.firstOrNull { it.name == wire } ?: TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK
    }

    /** Ask again before deleting files, removing several jobs or changing logins. On unless turned off. */
    fun confirmsSensitive(scope: String): Boolean = confirmsAt(digest(scope))

    private fun confirmsAt(digest: String): Boolean =
        try { prefs.getBoolean(CONFIRM + digest, true) } catch (_: ClassCastException) { true }

    fun setMethod(scope: String, method: TransferUnlockMethod, authenticatedForChange: Boolean): Boolean =
        setOption(scope, authenticatedForChange) { putString(METHOD + digest(scope), method.name) }

    fun setConfirmsSensitive(scope: String, on: Boolean, authenticatedForChange: Boolean): Boolean =
        setOption(scope, authenticatedForChange) { putBoolean(CONFIRM + digest(scope), on) }

    private fun setOption(scope: String, authenticatedForChange: Boolean,
                          write: android.content.SharedPreferences.Editor.() -> Unit): Boolean = synchronized(policyWriteLock) {
        if (mode(scope) != TransferLockMode.NEVER && !authenticatedForChange) return@synchronized false
        try { prefs.edit().apply(write).commit().also { if (it) changed() } } catch (_: RuntimeException) { false }
    }

    /**
     * The unlock methods a sensitive action must pass; empty when none is asked for. With no [scope]
     * the action is not bound to one client (a mixed batch, or a login not signed in yet), so every
     * enabled lock counts.
     */
    fun sensitiveMethods(scope: String?): Set<TransferUnlockMethod> = synchronized(policyWriteLock) {
        val digests = if (scope != null) {
            if (mode(scope) == TransferLockMode.NEVER) emptyList() else listOf(digest(scope))
        } else prefs.all.filter { (key, value) ->
            key.startsWith(POLICY) && value != TransferLockMode.NEVER.name
        }.keys.map { it.removePrefix(POLICY) }
        val asked = digests.filter(::confirmsAt).map(::methodAt).toSet()
        // A stricter single method also satisfies "either".
        if (asked.size > 1) asked - TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK else asked
    }

    /** A new controller always starts enabled scopes locked. */
    fun loadInto(session: TransferPrivacySession, scope: String): Boolean =
        session.configure(scope, mode(scope), authenticatedForChange = false)
}
