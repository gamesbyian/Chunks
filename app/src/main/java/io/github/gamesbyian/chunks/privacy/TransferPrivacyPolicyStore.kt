package io.github.gamesbyian.chunks.privacy

import android.content.Context
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.LocalCompletionNotices
import io.github.gamesbyian.chunks.WatchedFolderNotice
import androidx.compose.runtime.mutableIntStateOf
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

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
        private val unconfirmedRestore = mutableMapOf<String, Any?>()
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
        require(scope.isNotBlank() && scope.length <= 512) { tr("common.invalid_privacy_scope", "Invalid privacy scope") }
        return MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
            .toHexString()
    }

    private fun storedMode(entry: String): TransferLockMode? {
        val wire = if (entry in unconfirmedRestore) {
            unconfirmedRestore[entry] ?: return null
        } else {
            if (!prefs.contains(entry)) return null
            try { prefs.getString(entry, null) } catch (_: ClassCastException) { null }
        }
        return TransferLockMode.entries.firstOrNull { it.name == wire } ?: TransferLockMode.ONCE_PER_PROCESS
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
        storedMode(exactKey)?.let { return@synchronized it }
        val legacy = RemoteTransferPrivacyScope.legacyForScope(scope)
            ?: return@synchronized TransferLockMode.NEVER
        val oldKey = key(legacy)
        val previous = storedMode(oldKey) ?: return@synchronized TransferLockMode.NEVER
        if (previous == TransferLockMode.NEVER) return@synchronized previous
        save(mapOf(exactKey to previous.name))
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
        if (current == mode) return@synchronized unconfirmedRestore.isEmpty() || restoreConfirmedPolicy()
        if (current != TransferLockMode.NEVER && !authenticatedForChange)
            return@synchronized false
        try {
            if (mode != TransferLockMode.NEVER) io.github.gamesbyian.chunks.discovery.FeedIntakeNotice.clear(app)
            if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && mode != TransferLockMode.NEVER) {
                WatchedFolderNotice.clear(app)
                LocalCompletionNotices.withdraw(app)
            }
            val digest = digest(scope)
            val exactKey = POLICY + digest
            val updates = mutableMapOf<String, Any?>(exactKey to mode.name)
            if (mode == TransferLockMode.NEVER) {
                // A migrated lock needs a durable disabled marker to override the legacy policy.
                val legacy = RemoteTransferPrivacyScope.legacyForScope(scope)
                if (legacy == null || storedMode(key(legacy)) == null) updates[exactKey] = null
                updates[METHOD + digest] = null
                updates[CONFIRM + digest] = null
            }
            save(updates)
        } catch (_: RuntimeException) {
            false
        }
    }

    /** How this scope is unlocked. An unreadable value means Android's own default, never a missing check. */
    fun method(scope: String): TransferUnlockMethod = synchronized(policyWriteLock) { methodAt(digest(scope)) }

    private fun methodAt(digest: String): TransferUnlockMethod {
        val entry = METHOD + digest
        val wire = if (entry in unconfirmedRestore) unconfirmedRestore[entry]
            else try { prefs.getString(entry, null) } catch (_: ClassCastException) { null }
        return TransferUnlockMethod.entries.firstOrNull { it.name == wire } ?: TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK
    }

    /** Ask again before deleting files, removing several jobs or changing logins. On unless turned off. */
    fun confirmsSensitive(scope: String): Boolean = synchronized(policyWriteLock) { confirmsAt(digest(scope)) }

    private fun confirmsAt(digest: String): Boolean {
        val entry = CONFIRM + digest
        if (entry in unconfirmedRestore) return unconfirmedRestore[entry] as? Boolean ?: true
        return try { prefs.getBoolean(entry, true) } catch (_: ClassCastException) { true }
    }

    fun setMethod(scope: String, method: TransferUnlockMethod, authenticatedForChange: Boolean): Boolean =
        setOption(scope, authenticatedForChange, METHOD, method.name)

    fun setConfirmsSensitive(scope: String, on: Boolean, authenticatedForChange: Boolean): Boolean =
        setOption(scope, authenticatedForChange, CONFIRM, on)

    private fun setOption(scope: String, authenticatedForChange: Boolean, field: String, value: Any): Boolean =
        synchronized(policyWriteLock) {
            if (mode(scope) != TransferLockMode.NEVER && !authenticatedForChange) return@synchronized false
            save(mapOf(field + digest(scope) to value))
        }

    /** Android can publish a failed commit in its process cache. Read only the last confirmed policy. */
    private fun save(updates: Map<String, Any?>): Boolean {
        if (unconfirmedRestore.isNotEmpty() && !restoreConfirmedPolicy()) return false
        val raw = try { prefs.all } catch (_: RuntimeException) { return false }
        val before = updates.keys.associateWith { raw[it] }
        if (applyAndVerify(updates)) {
            changed()
            return true
        }
        unconfirmedRestore.putAll(before)
        restoreConfirmedPolicy()
        return false
    }

    private fun restoreConfirmedPolicy(): Boolean {
        if (!applyAndVerify(unconfirmedRestore)) return false
        unconfirmedRestore.clear()
        return true
    }

    private fun applyAndVerify(values: Map<String, Any?>): Boolean = try {
        val editor = prefs.edit()
        for ((key, value) in values) {
            when (value) {
                null -> editor.remove(key)
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> {
                    require(value.all { it is String })
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                }
                else -> error(tr("privacy.transfer_privacy_policy_store.unsupported_privacy_preference_value",
                    "Unsupported privacy preference value"))
            }
        }
        editor.commit() && prefs.all.let { observed -> values.all { (key, value) -> observed[key] == value } }
    } catch (_: RuntimeException) {
        false
    }

    /**
     * The unlock methods a sensitive action must pass; empty when none is asked for. With no [scope]
     * the action is not bound to one client (a mixed batch, or a login not signed in yet), so every
     * enabled lock counts.
     */
    fun sensitiveMethods(scope: String?): Set<TransferUnlockMethod> = synchronized(policyWriteLock) {
        val digests = if (scope != null) {
            if (mode(scope) == TransferLockMode.NEVER) emptyList() else listOf(digest(scope))
        } else {
            val raw = prefs.all
            val confirmed = if (unconfirmedRestore.isEmpty()) raw else raw + unconfirmedRestore
            confirmed.filter { (key, value) ->
                key.startsWith(POLICY) && value != null && value != TransferLockMode.NEVER.name
            }.keys.map { it.removePrefix(POLICY) }
        }
        val asked = digests.filter(::confirmsAt).map(::methodAt).toSet()
        // A stricter single method also satisfies "either".
        if (asked.size > 1) asked - TransferUnlockMethod.BIOMETRIC_OR_SCREEN_LOCK else asked
    }

    /** A new controller always starts enabled scopes locked. */
    fun loadInto(session: TransferPrivacySession, scope: String): Boolean =
        session.configure(scope, mode(scope), authenticatedForChange = false)
}
