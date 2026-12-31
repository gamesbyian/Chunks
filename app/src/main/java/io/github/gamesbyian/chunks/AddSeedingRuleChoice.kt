package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

internal const val ADD_SEEDING_RULE_TAG = "chunks.add.seeding_rule"

/** Shared Add-form choice of a saved seeding rule. Absent until a rule applies to [environment]. */
@Composable
internal fun AddSeedingRuleChoice(environment: String, selected: String?, enabled: Boolean,
    torrent: ByteArray? = null, native: Boolean = false, onSelect: (String?) -> Unit) {
    val context = LocalContext.current.applicationContext
    val options by produceState(emptyList<SeedingAddChoice.Option>(), environment, torrent, native) {
        value = withContext(Dispatchers.IO) {
            if (native) SeedingAddChoice.nativeOptions(context, environment)
            else SeedingAddChoice.options(context, environment, torrent)
        }
    }
    if (options.isEmpty()) return
    Column(Modifier.fillMaxWidth().testTag(ADD_SEEDING_RULE_TAG)) {
        Text(tr("add_seeding_rule_choice.seeding_rule", "Seeding rule"), style = MaterialTheme.typography.titleSmall)
        for ((id, name, limits, refusal) in options) {
            val usable = enabled && refusal == null
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                selected = selected == id, enabled = usable, role = Role.RadioButton, onClick = { onSelect(id) }),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton("AddSeedingRuleChoice.1", selected = selected == id, enabled = usable, onClick = null)
                Column(Modifier.padding(start = 8.dp)) {
                    Text(name)
                    Text(limits, style = MaterialTheme.typography.bodySmall)
                    refusal?.let { Text(tr("add_seeding_rule_choice.not_available", "Not available: {value}.", it), style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
