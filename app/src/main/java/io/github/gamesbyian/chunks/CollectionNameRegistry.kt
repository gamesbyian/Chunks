package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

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
    }
    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_collection_names_v1", Context.MODE_PRIVATE
    )

    data class NameRule(val id: UUID, val phrase: String, val collection: String) {
        init {
            require(validPhrase(phrase) && CollectionNameRegistryRules.add(emptyList(), collection)?.singleOrNull() == collection)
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
            if (!NameRule.validPhrase(phrase) || collection !in names(scope) || !authorized()) return@synchronized false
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
                val previous = readNames(key)
                val updated = confirmedNames.fold(previous) { names, name ->
                    CollectionNameRegistryRules.add(names, name) ?: names
                }
                if (updated == previous || writeNames(key, updated)) updated else previous
            }
        }

    fun names(scope: String): List<String> = synchronized(editLock) { readNames(key(scope)) }

    private fun readNames(key: String): List<String> {
        val stored = try { prefs.getStringSet(key, null).orEmpty() }
        catch (_: ClassCastException) { emptySet() }
        return CollectionNameRegistryRules.ordered(stored)
    }

    fun importNames(scope: String, expected: List<String>, additions: List<String>,
                    current: () -> Boolean): Boolean = synchronized(editLock) {
        val key = key(scope)
        val stored = prefs.getStringSet(key, null)?.toSet().orEmpty()
        if (stored != expected.toSet() || additions.isEmpty() ||
            CollectionNameRegistryRules.additions(expected, additions.joinToString("\n")) != additions ||
            !current()) return@synchronized false
        writeNames(key, stored + additions)
    }

    /** True only if the validated name was already present or was saved. */
    fun create(scope: String, proposed: String): Boolean = synchronized(editLock) {
        val key = key(scope)
        val previous = readNames(key)
        val updated = CollectionNameRegistryRules.add(previous, proposed)
            ?: return@synchronized false
        updated == previous || writeNames(key, updated)
    }

    /**
     * Forget a reusable name, not any membership. Transfers carrying this
     * Collection are unaffected and may still show the same name.
     */
    fun forget(scope: String, name: String): Boolean = synchronized(editLock) {
        val key = key(scope)
        val previous = readNames(key)
        if (previous.none { it.equals(name, ignoreCase = true) }) return@synchronized false
        writeNames(key, previous.filterNot { it.equals(name, ignoreCase = true) })
    }

    private fun writeNames(key: String, names: Collection<String>): Boolean {
        val updated = names.toSet()
        val edit = prefs.edit()
        if (updated.isEmpty()) edit.remove(key)
        else edit.putStringSet(key, updated)
        return edit.commit() && prefs.getStringSet(key, null).orEmpty() == updated
    }

    private fun key(scope: String): String {
        require(scope.isNotBlank() && scope.length <= 8192) { "Invalid Collection scope" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray(Charsets.UTF_8))
        return "scope_" + digest.toHexString()
    }
}
