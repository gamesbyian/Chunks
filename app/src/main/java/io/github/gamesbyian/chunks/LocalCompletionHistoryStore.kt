package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Local completion activity and reusable templates. Neither carries an authorized job or file roster. */
internal class LocalCompletionHistoryStore(context: Context) {
    data class Receipt(val key: String, val recordedAt: Long, val outcome: LocalCompletionWatches.Outcome) {
        init {
            require(ID.matches(key) && recordedAt > 0 && outcome != LocalCompletionWatches.Outcome.WATCHING)
        }
    }

    data class Template(val id: String, val rule: LocalCompletionWatches.Rule)

    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)

    fun read(now: Long = System.currentTimeMillis()): List<Receipt> = retained(readSaved(), now)

    /** Called by the single Local completion history owner, outside its watch lock. */
    fun append(
        new: List<Receipt>, now: Long = System.currentTimeMillis(), retryUnconfirmedWrite: Boolean = false
    ): Boolean {
        val before = readSaved()
        val combined = before.associateByTo(linkedMapOf()) { it.key }
        new.forEach { receipt ->
            val previous = combined[receipt.key]
            val settlesPending = when (previous?.outcome) {
                LocalCompletionWatches.Outcome.SUBMISSION_UNVERIFIED -> receipt.outcome in setOf(
                    LocalCompletionWatches.Outcome.DELIVERED, LocalCompletionWatches.Outcome.DELIVERY_BLOCKED)
                LocalCompletionWatches.Outcome.FAILURE_SUBMISSION_UNVERIFIED -> receipt.outcome in setOf(
                    LocalCompletionWatches.Outcome.FAILURE_DELIVERED, LocalCompletionWatches.Outcome.FAILURE_DELIVERY_BLOCKED)
                LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED -> receipt.outcome in setOf(
                    LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED, LocalCompletionWatches.Outcome.WEBHOOK_NOT_SENT)
                LocalCompletionWatches.Outcome.ANDROID_APP_SUBMISSION_UNVERIFIED -> receipt.outcome in setOf(
                    LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED, LocalCompletionWatches.Outcome.ANDROID_APP_NOT_STARTED)
                LocalCompletionWatches.Outcome.PLEX_SCAN_SUBMISSION_UNVERIFIED -> receipt.outcome in setOf(
                    LocalCompletionWatches.Outcome.PLEX_SCAN_ACKNOWLEDGED, LocalCompletionWatches.Outcome.PLEX_SCAN_NOT_SENT)
                else -> false
            }
            if (previous == null || settlesPending) {
                combined[receipt.key] = receipt
            }
        }
        val kept = retained(combined.values.toList(), now)
        // A failed commit can update the process cache before it fails on disk.
        if (kept == before && !retryUnconfirmedWrite) return false
        if (!save(kept)) throw IOException("Local completion history could not be saved")
        return true
    }

    fun clear(): Boolean = prefs.edit().remove(KEY).commit() && !prefs.contains(KEY)

    fun templates(): List<Template> {
        val stored = prefs.all[TEMPLATES] ?: return emptyList()
        if (stored !is String || stored.length !in 1..MAX_WIRE_CHARS) throw IOException("Invalid completion templates")
        val root = ExactRpcJson.objectBody(stored)
        val rows = root.opt("templates") as? JSONArray ?: throw IOException("Missing completion templates")
        if (exactWireInteger(root.opt("schema")) != 1L || root.length() != 2 || rows.length() > MAX_TEMPLATES)
            throw IOException("Unsupported completion templates")
        val ids = hashSetOf<String>()
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            val id = (row.opt("id") as? String)?.takeIf { TEMPLATE_ID.matches(it) && ids.add(it) }
                ?: throw IOException("Invalid completion template identifier")
            val battery = if (row.has("battery")) exactWireInteger(row.opt("battery"))?.takeIf { it in 1..100 }?.toInt()
                ?: throw IOException("Invalid completion template battery value") else null
            val webhook = if (row.has("webhook")) requireNotNull(row.opt("webhook") as? Boolean) else null
            val android = if (row.has("androidApp")) requireNotNull(row.opt("androidApp") as? Boolean) else null
            val plex = if (row.has("plexScan")) requireNotNull(row.opt("plexScan") as? Boolean) else null
            val event = if (row.has("event")) LocalCompletionWatches.Event.valueOf(requireNotNull(row.opt("event") as? String)) else null
            require(row.length() == 6 + listOfNotNull(battery, webhook, android, plex, event).size)
            Template(id, LocalCompletionWatches.Rule(requireNotNull(row.opt("name") as? String),
                requireNotNull(row.opt("charging") as? Boolean), requireNotNull(row.opt("unmetered") as? Boolean),
                requireNotNull(row.opt("wifi") as? Boolean), LocalCompletionWatches.Rule.Match.valueOf(row.getString("match")),
                battery, offerWebhook = webhook == true, offerAndroidApp = android == true, offerPlexScan = plex == true,
                event = event ?: LocalCompletionWatches.Event.COMPLETION))
        }
    }

    fun saveTemplate(rule: LocalCompletionWatches.Rule): Boolean {
        val before = templates()
        if (before.any { it.rule == rule }) return true
        if (before.size >= MAX_TEMPLATES) return false
        return saveTemplates(before + Template(UUID.randomUUID().toString(), rule))
    }

    fun deleteTemplate(expected: Template): Boolean {
        val before = templates()
        if (expected !in before) return false
        return saveTemplates(before - expected)
    }

    /** Compare the exact template roster and save the additions together, without changing existing templates. */
    fun importTemplates(expected: List<Template>, additions: List<LocalCompletionWatches.Rule>): Boolean {
        val before = templates()
        if (before != expected || additions.isEmpty() || before.size + additions.size > MAX_TEMPLATES) return false
        return saveTemplates(before + additions.map { Template(UUID.randomUUID().toString(), it) })
    }

    private fun saveTemplates(next: List<Template>): Boolean {
        val wire = JSONObject().put("schema", 1).put("templates", JSONArray().apply {
            next.forEach { template ->
                val rule = template.rule
                put(JSONObject().put("id", template.id).put("name", rule.name)
                    .put("charging", rule.requireCharging).put("unmetered", rule.requireUnmetered)
                    .put("wifi", rule.requireWifi).put("match", rule.match.name).apply {
                        rule.minimumBatteryPercent?.let { put("battery", it) }
                        if (rule.offerWebhook) put("webhook", true)
                        if (rule.offerAndroidApp) put("androidApp", true)
                        if (rule.offerPlexScan) put("plexScan", true)
                        if (rule.event != LocalCompletionWatches.Event.COMPLETION) put("event", rule.event.name)
                    })
            }
        }).toString()
        return prefs.edit().putString(TEMPLATES, wire).commit() && templates() == next
    }

    private fun readSaved(): List<Receipt> {
        val saved = prefs.all[KEY] ?: return emptyList()
        if (saved !is String || saved.length !in 1..MAX_WIRE_CHARS) throw IOException("Invalid completion history")
        val root = ExactRpcJson.objectBody(saved)
        val rows = root.opt("receipts") as? JSONArray ?: throw IOException("Missing completion receipts")
        if (exactWireInteger(root.opt("schema")) != 1L || root.length() != 2 || rows.length() > MAX_RECEIPTS)
            throw IOException("Unsupported completion history")
        val keys = HashSet<String>()
        return List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: throw IOException("Invalid completion receipt")
            val key = (row.opt("id") as? String)?.takeIf { ID.matches(it) && keys.add(it) }
                ?: throw IOException("Invalid completion receipt identifier")
            val time = exactWireInteger(row.opt("time"))?.takeIf { it > 0 }
                ?: throw IOException("Invalid completion receipt time")
            val outcome = LocalCompletionWatches.Outcome.entries.firstOrNull {
                it != LocalCompletionWatches.Outcome.WATCHING && it.name == row.opt("result")
            } ?: throw IOException("Unknown completion receipt result")
            if (row.length() != 3) throw IOException("Unsupported completion receipt fields")
            Receipt(key, time, outcome)
        }
    }

    private fun save(receipts: List<Receipt>): Boolean {
        val wire = JSONObject().put("schema", 1).put("receipts", JSONArray().apply {
            receipts.forEach {
                put(JSONObject().put("id", it.key).put("time", it.recordedAt).put("result", it.outcome.name))
            }
        }).toString()
        return prefs.edit().putString(KEY, wire).commit() && readSaved() == receipts
    }

    private fun retained(receipts: List<Receipt>, now: Long): List<Receipt> = receipts
        .filter { it.recordedAt >= (now - RETENTION_MS).coerceAtLeast(0) }
        .sortedByDescending { it.recordedAt }
        .take(MAX_RECEIPTS)

    internal companion object {
        const val MAX_RECEIPTS = 32
        const val RETENTION_MS = 14 * 24 * 60 * 60 * 1000L
        private const val MAX_WIRE_CHARS = 8192
        private const val KEY = "history"
        private const val TEMPLATES = "templates"
        const val MAX_TEMPLATES = 24
        private val ID = Regex("[0-9a-f-]{36}\\.[1-9][0-9]{0,18}")
        private val TEMPLATE_ID = Regex("[0-9a-f-]{36}")
    }
}
