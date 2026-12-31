package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * User-created, empty-or-populated Collection *names* on this device.
 * A registry entry grants no storage permission, membership or write action.
 *
 * Keys use the same remote endpoint/account scope as transfer membership;
 * the local libtorrent engine uses its own reserved scope. Collection names
 * from unloaded remote views remain visible once explicitly registered.
 */
internal class CollectionNameRegistry(context: Context) {
    private companion object {
        // Several activities/tests may construct independent registry instances
        // sharing one Preferences file. Per-instance @Synchronized would lose
        // read/modify/write updates from concurrent instances in this process.
        val editLock = Any()
        val unconfirmedRuleKeys = mutableSetOf<String>()
        val unconfirmedNames = mutableMapOf<String, List<String>>()
    }
    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_collection_names_v1", Context.MODE_PRIVATE
    )

    data class NameRule(val id: UUID, val phrase: String, val collection: String) {
        init {
            require(validPhrase(phrase) && CollectionMembershipRules.cleanName(collection) == collection)
        }

        fun matches(originalName: String): Boolean = originalName.contains(phrase, ignoreCase = true)

        companion object {
            fun validPhrase(value: String) = value == value.trim() && value.length in 2..96 &&
                value.none(Char::isISOControl)
        }
    }

    fun nameRules(scope: String): List<NameRule>? = synchronized(editLock) {
        val ruleKey = key(scope) + "_original_name_rules"
        if (ruleKey in unconfirmedRuleKeys) return@synchronized null
        try { readRules(ruleKey) } catch (_: Exception) { null }
    }

    fun saveNameRule(scope: String, phrase: String, collection: String, authorized: () -> Boolean): Boolean =
        synchronized(editLock) {
            val previous = nameRules(scope) ?: return@synchronized false
            if (!NameRule.validPhrase(phrase) || editableNames(key(scope))?.contains(collection) != true ||
                !authorized()) return@synchronized false
            if (previous.any { it.phrase.equals(phrase, true) && it.collection == collection }) return@synchronized true
            if (previous.size >= 16) return@synchronized false
            writeRules(scope, previous + NameRule(UUID.randomUUID(), phrase, collection))
        }

    fun removeNameRule(scope: String, exact: NameRule, authorized: () -> Boolean): Boolean = synchronized(editLock) {
        val previous = nameRules(scope) ?: return@synchronized false
        if (exact !in previous || !authorized()) return@synchronized false
        writeRules(scope, previous - exact)
    }

    private fun readRules(ruleKey: String): List<NameRule> {
        val saved = prefs.getString(ruleKey, null) ?: return emptyList()
        require(saved.length in 1..16_384)
        val root = JSONObject(saved)
        require(root.get("version") == 1 && root.length() == 2)
        val entries = root.getJSONArray("rules")
        require(entries.length() <= 16)
        return List(entries.length()) { index ->
            val row = entries.getJSONObject(index)
            require(row.length() == 3)
            NameRule(UUID.fromString(row.get("id") as String), row.get("phrase") as String, row.get("collection") as String)
        }.also { require(it.distinctBy(NameRule::id).size == it.size) }
    }

    private fun writeRules(scope: String, values: List<NameRule>): Boolean {
        val ruleKey = key(scope) + "_original_name_rules"
        val updated = JSONObject().put("version", 1).put("rules", JSONArray().apply {
            values.forEach { rule -> put(JSONObject().put("id", rule.id.toString())
                .put("phrase", rule.phrase).put("collection", rule.collection)) }
        }).toString()
        unconfirmedRuleKeys.add(ruleKey)
        return try {
            val verified = prefs.edit().putString(ruleKey, updated).commit() && readRules(ruleKey) == values
            if (verified) unconfirmedRuleKeys.remove(ruleKey)
            verified
        } catch (_: Exception) { false }
    }

    /** Reuse only names from the editor's confirmed membership readback. */
    suspend fun registerConfirmedNames(scope: String, confirmedNames: List<String>): List<String> =
        withContext(Dispatchers.IO) {
            synchronized(editLock) {
                val key = key(scope)
                val previous = editableNames(key) ?: return@synchronized displayedNames(key)
                val updated = CollectionNameRegistryRules.registerConfirmed(previous, confirmedNames)
                if (updated == previous || writeNames(key, previous, updated)) updated else previous
            }
        }

    fun names(scope: String): List<String> = synchronized(editLock) { displayedNames(key(scope)) }

    private fun displayedNames(key: String): List<String> =
        unconfirmedNames[key] ?: CollectionMembershipRules.ordered(storedNames(key).orEmpty())

    private fun storedNames(key: String): Set<String>? = try {
        prefs.getStringSet(key, null)?.toSet().orEmpty()
    } catch (_: ClassCastException) {
        null
    }

    private fun editableNames(key: String): List<String>? {
        if (key in unconfirmedNames) return null
        val stored = storedNames(key) ?: return null
        if (stored.size > CollectionNameRegistryRules.MAX_NAMES) return null
        val names = CollectionMembershipRules.ordered(stored)
        return names.takeIf { it.toSet() == stored }
    }

    fun importNames(scope: String, expected: List<String>, additions: List<String>,
                    current: () -> Boolean): Boolean = synchronized(editLock) {
        val key = key(scope)
        val stored = editableNames(key) ?: return@synchronized false
        if (stored.toSet() != expected.toSet() || additions.isEmpty() ||
            CollectionNameRegistryRules.additions(expected, additions.joinToString("\n")) != additions ||
            !current()) return@synchronized false
        writeNames(key, stored, stored + additions)
    }

    /** True only if the validated name was already present or was saved. */
    fun create(scope: String, proposed: String): Boolean = synchronized(editLock) {
        val key = key(scope)
        val previous = editableNames(key) ?: return@synchronized false
        val updated = CollectionNameRegistryRules.add(previous, proposed)
            ?: return@synchronized false
        updated == previous || writeNames(key, previous, updated)
    }

    /**
     * Forget a reusable name, not any membership. Transfers carrying this
     * Collection are unaffected and may still show the same name.
     */
    fun forget(scope: String, name: String): Boolean = synchronized(editLock) {
        val key = key(scope)
        val previous = editableNames(key) ?: return@synchronized false
        val updated = previous.filterNot { it.equals(name, ignoreCase = true) }
        updated != previous && writeNames(key, previous, updated)
    }

    private fun writeNames(key: String, before: List<String>, after: List<String>): Boolean {
        fun replace(names: List<String>): Boolean = try {
            val values = names.toSet()
            val edit = prefs.edit()
            if (values.isEmpty()) edit.remove(key)
            else edit.putStringSet(key, values)
            edit.commit() && storedNames(key) == values
        } catch (_: RuntimeException) { false }

        if (replace(after)) return true
        // SharedPreferences can publish the attempted values in memory even when commit fails.
        if (!replace(before)) unconfirmedNames[key] = before
        return false
    }

    private fun key(scope: String): String {
        require(scope.isNotBlank() && scope.length <= 8192) { tr("collection_name_registry.invalid_collection_scope",
            "Invalid Collection scope") }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray(Charsets.UTF_8))
        return "scope_" + digest.toHexString()
    }
}
