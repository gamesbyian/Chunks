package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import org.json.JSONObject

internal typealias Aria2PresetChanges = List<Pair<Aria2Limit, Long>>

/** O042 for aria2: fixed, stated defaults for new transfers. More only raises a value and Lighter only lowers it. */
internal enum class Aria2ConnectionPreset(val label: String, val reason: String, private val raises: Boolean, private val values: Map<Aria2Limit, Long>) {
    LIGHTER("Lighter on the client", "Fewer peers and server connections for each new transfer: less load on aria2's device and network. " +
        "Large swarms are usually slower.", false, mapOf(Aria2Limit.PEERS to 30L, Aria2Limit.SPLIT to 2L, Aria2Limit.HOST to 1L)),
    MORE("More connections", "More peers and server connections for each new transfer: can help on a fast connection, and uses more of " +
        "aria2's memory and network. Some servers refuse several connections.", true,
        mapOf(Aria2Limit.PEERS to 150L, Aria2Limit.SPLIT to 8L, Aria2Limit.HOST to 4L));

    fun changes(now: Aria2GlobalLimits): Aria2PresetChanges = values.filter { (field, value) ->
        field in now.available && amount(field, now[field]).let { if (raises) it < value else it > value }
    }.toList()

    companion object {
        /** Zero peers is aria2's word for no limit. */
        private fun amount(field: Aria2Limit, value: Long) = if (field == Aria2Limit.PEERS && value == 0L) Long.MAX_VALUE else value

        fun earlier(now: Aria2GlobalLimits): Aria2PresetChanges =
            MORE.values.keys.filter { it in now.available && now[it] in it.range }.map { it to now[it] }

        fun reversal(earlier: Aria2PresetChanges, now: Aria2GlobalLimits) =
            earlier.filter { (field, value) -> field in now.available && now[field] != value }

        /** One confirmed edit at a time. The first one that is not confirmed ends the run, and nothing is sent again. */
        suspend fun run(
            reviewed: Aria2GlobalLimits, changes: Aria2PresetChanges,
            apply: suspend (Aria2GlobalLimits, Aria2Limit, Long) -> SettingEditOutcome<Aria2GlobalLimits>?
        ): Run {
            var now = reviewed
            changes.forEachIndexed { index, (field, value) ->
                now = when (val outcome = apply(now, field, value)) {
                    is SettingEditOutcome.Verified -> outcome.observed
                    is SettingEditOutcome.Unchanged -> outcome.observed
                    else -> return Run(null, index, "Stopped at ${field.label}: " + when (outcome) {
                        is SettingEditOutcome.Refused -> "nothing sent. ${outcome.reason}."
                        is SettingEditOutcome.ChangedSinceReview -> "settings or jobs changed, so nothing was sent."
                        else -> "that change is not confirmed. Refresh to check it."
                    } + " $index of ${changes.size} changes confirmed. The rest were not sent.")
                }
            }
            return Run(now, changes.size, "aria2 confirmed ${changes.joinToString(", ") { "${it.first.label} ${it.first.display(it.second)}" }}.")
        }
    }

    /** [limits] is null when aria2 must be read again. */
    data class Run(val limits: Aria2GlobalLimits?, val confirmed: Int, val message: String)
}

/** A saved client's three values from before its last preset. */
internal class Aria2PresetStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_aria2_presets_v1", Context.MODE_PRIVATE)

    fun read(key: String): Aria2PresetChanges = try {
        val row = JSONObject(prefs.getString(key, null) ?: "{}")
        row.keys().asSequence().map { name -> Aria2Limit.valueOf(name).let { field ->
            field to row.getLong(name).also { require(it in field.range) } } }.toList()
    } catch (_: Exception) { emptyList() }

    fun write(key: String, values: Aria2PresetChanges): Boolean = prefs.edit().apply {
        if (values.isEmpty()) remove(key)
        else putString(key, JSONObject().apply { values.forEach { put(it.first.name, it.second) } }.toString())
    }.commit()
}

@Composable
internal fun Aria2PresetSection(
    label: String, now: Aria2GlobalLimits, earlier: Aria2PresetChanges, enabled: Boolean,
    submit: (changes: Aria2PresetChanges, reversal: Boolean) -> Unit
) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    var plan by remember(now) { mutableStateOf<Triple<String, Aria2PresetChanges, Boolean>?>(null) }
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Connection preset for new transfers", Modifier.semantics { heading() })
    val open = plan
    if (open == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Aria2ConnectionPreset.entries.forEach { preset ->
            val changes = preset.changes(now)
            OutlinedButton(onClick = { plan = Triple(preset.reason, changes, false) }, enabled = enabled && changes.isNotEmpty(), modifier = touch) {
                Text(if (changes.isEmpty()) "${preset.label} (already set)" else "Review ${preset.label}")
            }
        }
        val back = Aria2ConnectionPreset.reversal(earlier, now)
        if (back.isNotEmpty()) OutlinedButton(enabled = enabled, modifier = touch, onClick = {
            plan = Triple("Puts back the values aria2 reported before the last preset.", back, true)
        }) { Text("Review going back") }
    } else {
        Text(open.first)
        open.second.forEach { (field, value) -> Text("${field.label} · ${field.display(now[field])} → ${field.display(value)}") }
        Text("This changes the defaults of aria2 on $label for every transfer added from now on. Existing jobs keep their settings. " +
            "Each change is confirmed before the next is sent.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { submit(open.second, open.third) }, enabled = enabled, modifier = touch) {
                Text(if (open.third) "Go back" else "Apply preset")
            }
            OutlinedButton(onClick = { plan = null }, modifier = touch) { Text("Cancel") }
        }
    }
}
