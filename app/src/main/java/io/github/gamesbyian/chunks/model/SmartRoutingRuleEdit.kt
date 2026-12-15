package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.routing.RoutingCondition

/** Pure rule edit: changing destination or kind never reassigns ID, priority or confidence. */
internal object SmartRoutingRuleEdit {
    /** Build the same ordered rule list for offline comparison and for an explicitly saved edit. */
    fun draft(rules: List<SmartRoutingPreview.Rule>, editId: String?, newId: String,
              kind: SmartRoutingPreview.Kind?, target: String, conditions: List<RoutingCondition>,
              minimumConfidence: Int = 60):
        List<SmartRoutingPreview.Rule>? {
        if (kind == null && conditions.isEmpty()) return null
        if (editId != null) return replace(rules, editId, kind, target, conditions)
        if (rules.size >= 500 || rules.any { it.id == newId } || minimumConfidence !in 0..100) return null
        val added = SmartRoutingPreview.Rule(newId, 0, kind, minimumConfidence, target, conditions)
        return (rules + added).mapIndexed { index, rule -> rule.copy(priority = rules.size + 1 - index) }
    }

    fun replace(
        rules: List<SmartRoutingPreview.Rule>,
        ruleId: String,
        kind: SmartRoutingPreview.Kind?,
        targetEnvironmentId: String,
        conditions: List<RoutingCondition>? = null
    ): List<SmartRoutingPreview.Rule>? {
        if (rules.none { it.id == ruleId }) return null
        return rules.map { rule ->
            if (rule.id == ruleId) rule.copy(kind = kind, targetEnvironmentId = targetEnvironmentId,
                conditions = conditions ?: rule.conditions)
            else rule
        }
    }
}
