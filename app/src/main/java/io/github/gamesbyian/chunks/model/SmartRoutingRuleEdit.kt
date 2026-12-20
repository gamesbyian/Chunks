package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.routing.RoutingCondition

/** Pure rule edit: changing destination or kind never reassigns ID, priority or confidence. */
internal object SmartRoutingRuleEdit {
    /** Build the same ordered rule list for offline comparison and for an explicitly saved edit. */
    fun draft(rules: List<SmartRoutingPreview.Rule>, editId: String?, newId: String,
              kind: SmartRoutingPreview.Kind?, target: String, conditions: List<RoutingCondition>,
              minimumConfidence: Int? = null):
        List<SmartRoutingPreview.Rule>? {
        if (kind == null && conditions.isEmpty()) return null
        if (minimumConfidence != null && minimumConfidence !in 0..100) return null
        if (editId != null) return replace(rules, editId, kind, target, conditions, minimumConfidence)
        if (rules.size >= 500 || rules.any { it.id == newId }) return null
        val added = SmartRoutingPreview.Rule(newId, 0, kind, minimumConfidence ?: 60, target, conditions)
        return (rules + added).mapIndexed { index, rule -> rule.copy(priority = rules.size + 1 - index) }
    }

    fun replace(
        rules: List<SmartRoutingPreview.Rule>,
        ruleId: String,
        kind: SmartRoutingPreview.Kind?,
        targetEnvironmentId: String,
        conditions: List<RoutingCondition>? = null,
        minimumConfidence: Int? = null
    ): List<SmartRoutingPreview.Rule>? {
        if (minimumConfidence != null && minimumConfidence !in 0..100) return null
        if (rules.none { it.id == ruleId }) return null
        return rules.map { rule ->
            if (rule.id == ruleId) rule.copy(kind = kind, targetEnvironmentId = targetEnvironmentId,
                conditions = conditions ?: rule.conditions, minimumConfidence = minimumConfidence ?: rule.minimumConfidence)
            else rule
        }
    }
}
