package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.storage.ExactPreferenceRecord
import io.github.gamesbyian.chunks.storage.ConfirmedPreferenceEdits
import android.content.Context
import android.content.SharedPreferences
import io.github.gamesbyian.chunks.routing.RoutingCondition
import io.github.gamesbyian.chunks.routing.RoutingFallback
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single persisted owner for Smart Routing's *proposed* destinations.
 *
 * Rules select candidate exact environment IDs only. No method in this store
 * can Add, Start, Move, authenticate, inspect a network, or override the
 * Universal Add ticket. Options and Add read the last confirmed revision.
 *
 * Persistence contains no tracker URL, account name, authentication principal,
 * magnet, infohash, raw source filename or server URL. Server target IDs must
 * be EnvironmentSnapshots' SHA-256 opaque IDs, never an endpoint address.
 */
internal class SmartRoutingPolicyStore(context: Context) {
    data class Policy(
        val enabled: Boolean = false,
        val fallback: RoutingFallback = RoutingFallback.Ask,
        /** Order is user authority when priorities tie. */
        val rules: List<SmartRoutingPreview.Rule> = emptyList(),
        /**
         * Explicit opt-in: Universal Add PRE-SELECTS a confident suggestion's
         * exact client (once per reviewed source, never over the person's own
         * choice). It never submits an Add; the Add tap stays the authority.
         */
        val autoSelect: Boolean = false,
        val leaveInPlace: Boolean = false
    ) {
        val ruleOrder by lazy { SmartRoutingPreview.RuleOrder(rules) }
        val fallbackEnvironmentId get() = (fallback as? RoutingFallback.Target)?.environment?.value
    }

    sealed class Read {
        data class Ready(val revision: Long, val policy: Policy) : Read()
        /** Unknown schema, corruption or storage type. Preserve raw bytes. */
        object Unavailable : Read()
    }

    enum class Save {
        SAVED, STALE_REVISION, UNAVAILABLE, INVALID, STORAGE_FAILED
    }

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private val observedPolicy = ExactPreferenceRecord(prefs, KEY, DEFAULT_POLICY, ::decode)

    companion object {
        private const val PREFERENCES = "chunks-smart-routing-policy"
        private const val KEY = "routing-policy-v1"
        private const val LEGACY_SCHEMA = 1
        private const val SCHEMA = 2
        private const val DEFAULT_POLICY = """{"schema":2,"revision":0,"enabled":false,"fallback":"ASK","rules":[]}"""
        private const val MAX_RULES = 500
        private const val MAX_STORED_CHARS = 250_000
        private val safeRuleId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,119}")
        private val persistence = ConfirmedPreferenceEdits<Read.Ready>()

        private fun valid(policy: Policy): Boolean =
            policy.rules.size <= MAX_RULES &&
                policy.rules.map { it.id }.distinct().size == policy.rules.size &&
                (policy.fallbackEnvironmentId?.let { EnvironmentId.isStoredKey(it) } != false) &&
                policy.rules.all { rule ->
                    safeRuleId.matches(rule.id) &&
                        EnvironmentId.isStoredKey(rule.targetEnvironmentId) &&
                        rule.minimumConfidence in 0..100 && rule.conditions.all { condition ->
                            SmartRoutingConditionInput.from(condition)?.let { (type, value) -> type.parse(value) == condition } == true
                        }
                }
    }

    private fun JSONObject.strictInteger(name: String): Int {
        val value = get(name)
        require(value is Number && value.toString() == value.toInt().toString())
        return value.toInt()
    }

    private fun JSONObject.strictString(name: String): String {
        val value = get(name)
        require(value is String)
        return value
    }

    /** A malformed saved policy is not an invitation to invent defaults. */
    fun read(): Read = persistence.read(prefs) { observedPolicy.read() as? Read.Ready } ?: Read.Unavailable

    private fun decode(raw: String): Read {
        if (raw.length > MAX_STORED_CHARS) return Read.Unavailable
        return try {
            val objectValue = JSONObject(raw)
            val schema = objectValue.strictInteger("schema")
            if (schema != LEGACY_SCHEMA && schema != SCHEMA) return Read.Unavailable
            val revisionValue = objectValue.get("revision")
            if (revisionValue !is Number) return Read.Unavailable
            val revision = revisionValue.toLong()
            if (revision < 0 || revisionValue.toString() != revision.toString())
                return Read.Unavailable
            val enabledValue = objectValue.get("enabled")
            if (enabledValue !is Boolean) return Read.Unavailable
            val fallback = when (objectValue.strictString("fallback")) {
                "ASK" -> RoutingFallback.Ask
                "TARGET" -> if (schema == SCHEMA) RoutingFallback.Target(EnvironmentId(objectValue.strictString("fallbackEnvironmentId")))
                    else return Read.Unavailable
                else -> return Read.Unavailable
            }
            val jsonRules = objectValue.getJSONArray("rules")
            if (jsonRules.length() > MAX_RULES) return Read.Unavailable
            val rules = ArrayList<SmartRoutingPreview.Rule>(jsonRules.length())
            for (i in 0 until jsonRules.length()) {
                val entry = jsonRules.getJSONObject(i)
                rules.add(SmartRoutingPreview.Rule(
                    id = entry.strictString("id"),
                    priority = entry.strictInteger("priority"),
                    kind = if (schema == SCHEMA && entry.isNull("kind") && entry.has("kind")) null
                        else SmartRoutingPreview.Kind.valueOf(entry.strictString("kind")),
                    minimumConfidence = entry.strictInteger("minimumConfidence"),
                    targetEnvironmentId = entry.strictString("targetEnvironmentId"),
                    conditions = if (schema == SCHEMA) readConditions(entry.getJSONArray("conditions")) else emptyList()
                ))
            }
            // Optional (absent in policies saved before it existed = off); a
            // present non-Boolean value is corruption, never a guessed default.
            val autoSelect = if (!objectValue.has("autoSelect")) false
                else objectValue.get("autoSelect") as? Boolean ?: return Read.Unavailable
            val leave = if (!objectValue.has("leaveInPlace")) false
                else objectValue.get("leaveInPlace") as? Boolean ?: return Read.Unavailable
            val policy = Policy(enabledValue, fallback, java.util.Collections.unmodifiableList(rules), autoSelect, leave)
            if (!valid(policy)) Read.Unavailable else Read.Ready(revision, policy)
        } catch (_: Exception) {
            // Never overwrite an unknown future schema, legacy bytes, or a
            // corrupted policy with an apparently valid empty default.
            Read.Unavailable
        }
    }

    private fun readConditions(values: JSONArray): List<RoutingCondition> {
        require(values.length() <= 16)
        return java.util.Collections.unmodifiableList(List(values.length()) { index ->
            val entry = values.getJSONObject(index)
            val input = SmartRoutingConditionInput.valueOf(entry.strictString("type"))
            requireNotNull(input.parse(entry.strictString("value")))
        })
    }

    /**
     * Synchronous compare-and-set commit. Call off the UI thread.
     * A rejected update never rewrites, deletes, or "repairs" saved rules.
     */
    fun save(expectedRevision: Long, next: Policy): Save {
        if (expectedRevision < 0 || !valid(next)) return Save.INVALID
        return synchronized(persistence) {
            val existing = read() as? Read.Ready ?: return@synchronized Save.UNAVAILABLE
            if (existing.revision != expectedRevision) return@synchronized Save.STALE_REVISION
            if (existing.revision == Long.MAX_VALUE) return@synchronized Save.INVALID
            val json = JSONObject()
                .put("schema", SCHEMA)
                .put("revision", existing.revision + 1)
                .put("enabled", next.enabled)
                .put("fallback", if (next.fallback is RoutingFallback.Target) "TARGET" else "ASK")
                .put("autoSelect", next.autoSelect)
                .put("leaveInPlace", next.leaveInPlace)
            next.fallbackEnvironmentId?.let { json.put("fallbackEnvironmentId", it) }
            val entries = JSONArray()
            for (rule in next.rules) {
                entries.put(JSONObject()
                    .put("id", rule.id)
                    .put("priority", rule.priority)
                    .put("kind", rule.kind?.name ?: JSONObject.NULL)
                    .put("minimumConfidence", rule.minimumConfidence)
                    .put("targetEnvironmentId", rule.targetEnvironmentId)
                    .put("conditions", JSONArray().apply {
                        rule.conditions.forEach { condition ->
                            val (type, value) = requireNotNull(SmartRoutingConditionInput.from(condition))
                            put(JSONObject().put("type", type.name).put("value", value))
                        }
                    }))
            }
            json.put("rules", entries)
            val encoded = json.toString()
            if (encoded.length > MAX_STORED_CHARS) return@synchronized Save.INVALID
            val edit = persistence.edit(prefs, { existing }, { Read.Ready(existing.revision + 1, next) }) { _, _ ->
                putString(KEY, encoded)
            }
            if (edit.saved) Save.SAVED else Save.STORAGE_FAILED
        }
    }

    /**
     * Read-only candidate for an eventual capability-driven Add form.
     * Disabled/unknown policies always Ask; an explicitly chosen target can
     * still be checked independently, but never acquires write authority.
     */
    fun preview(
        evidence: SmartRoutingPreview.Evidence,
        destinations: List<SmartRoutingPreview.Destination>,
        explicitEnvironmentId: String? = null
    ): SmartRoutingPreview.Decision {
        val state = read() as? Read.Ready
        if (explicitEnvironmentId != null)
            return SmartRoutingPreview.decide(evidence, emptyList(), destinations,
                explicitEnvironmentId = explicitEnvironmentId)
        if (state == null || !state.policy.enabled)
            return SmartRoutingPreview.Decision(
                SmartRoutingPreview.Outcome.ASK,
                SmartRoutingPreview.classify(evidence),
                reason = if (state == null) "saved-routing-policy-unavailable"
                    else "smart-routing-disabled")
        return SmartRoutingPreview.Observation(evidence).decide(state.policy.ruleOrder, destinations,
            fallbackEnvironmentId = state.policy.fallbackEnvironmentId)
    }
}
