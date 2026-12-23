package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.seeding.SeedingAddChoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val ADD_SEEDING_RULE_TAG = "chunks.add.seeding_rule"

/** Shared Add-form choice of a saved seeding rule. Absent until a rule applies to [environment]. */
@Composable
internal fun AddSeedingRuleChoice(environment: String, selected: String?, enabled: Boolean, onSelect: (String?) -> Unit) {
    val context = LocalContext.current.applicationContext
    val rules by produceState(emptyList<Pair<String, String>>(), environment) {
        value = withContext(Dispatchers.IO) { SeedingAddChoice.rulesFor(context, environment).map { it.id to it.name } }
    }
    if (rules.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag(ADD_SEEDING_RULE_TAG)) {
        Text("Seeding rule", style = MaterialTheme.typography.titleSmall)
        for ((id, name) in listOf<Pair<String?, String>>(null to "Automatic (saved rules and default)") + rules) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                selected = selected == id, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(id) }),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected == id, enabled = enabled, onClick = null)
                Text(name, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}
