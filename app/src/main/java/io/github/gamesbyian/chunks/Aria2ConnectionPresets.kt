package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

internal typealias Aria2PresetChanges = List<Pair<Aria2Limit, Long>>

/** O042 for aria2: fixed, stated defaults for new transfers. More only raises a value and Lighter only lowers it. */
internal enum class Aria2ConnectionPreset(private val labelMessage: Message, private val reasonMessage: Message, private val raises: Boolean, private val values: Map<Aria2Limit, Long>) {
    LIGHTER(message("common.lighter_on_the_client", "Lighter on the client"), message("aria2_connection_presets.fewer_peers_and_server_connections_for_each",
        "Fewer peers and server connections for each new transfer: less load on aria2's device and network. Large swarms are usually " +
        "slower."), false, mapOf(Aria2Limit.PEERS to 30L, Aria2Limit.SPLIT to 2L, Aria2Limit.HOST to 1L)),
    MORE(message("common.more_connections", "More connections"), message("aria2_connection_presets.more_peers_and_server_connections_for_each",
        "More peers and server connections for each new transfer: can help on a fast connection, and uses more of aria2's memory and " +
        "network. Some servers refuse several connections."), true,
        mapOf(Aria2Limit.PEERS to 150L, Aria2Limit.SPLIT to 8L, Aria2Limit.HOST to 4L));
    val label: String get() = labelMessage.text
    val reason: String get() = reasonMessage.text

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
                    else -> return Run(null, index, tr("aria2_connection_presets.stopped_at_of_changes_confirmed_the_rest",
                        "Stopped at {fieldLabel}: {outcome} {index} of {changesCount} changes confirmed. The rest were not sent.",
                        field.label, when (outcome) {
                        is SettingEditOutcome.Refused -> tr("aria2_connection_presets.nothing_sent",
                            "nothing sent. {reason}.",
                            outcome.reason)
                        is SettingEditOutcome.ChangedSinceReview -> tr("aria2_connection_presets.settings_or_jobs_changed_so_nothing_was",
                            "settings or jobs changed, so nothing was sent.")
                        else -> tr("aria2_connection_presets.that_change_is_not_confirmed_refresh_to",
                            "that change is not confirmed. Refresh to check it.")
                    }, index, changes.size))
                }
            }
            return Run(now, changes.size, tr("aria2_connection_presets.aria2_confirmed",
                "aria2 confirmed {changes}.",
                changes.joinToString(", ") { "${it.first.label} ${it.first.display(it.second)}" }))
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
    Text(tr("aria2_connection_presets.connection_preset_for_new_transfers", "Connection preset for new transfers"), Modifier.semantics { heading() })
    val open = plan
    if (open == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Aria2ConnectionPreset.entries.forEach { preset ->
            val changes = preset.changes(now)
            OutlinedButton(onClick = { plan = Triple(preset.reason, changes, false) }, enabled = enabled && changes.isNotEmpty(), modifier = touch) {
                Text(if (changes.isEmpty()) tr("common.already_set", "{presetLabel} (already set)", preset.label) else tr("common.review_2", "Review {presetLabel}", preset.label))
            }
        }
        val back = Aria2ConnectionPreset.reversal(earlier, now)
        if (back.isNotEmpty()) OutlinedButton(enabled = enabled, modifier = touch, onClick = {
            plan = Triple(tr("aria2_connection_presets.puts_back_the_values_aria2_reported_before",
                "Puts back the values aria2 reported before the last preset."), back, true)
        }) { Text(tr("aria2_connection_presets.review_going_back", "Review going back")) }
    } else {
        Text(open.first)
        open.second.forEach { (field, value) -> Text("${field.label} · ${field.display(now[field])} → ${field.display(value)}") }
        Text(tr("aria2_connection_presets.this_changes_the_defaults_of_aria2_on",
            "This changes the defaults of aria2 on {label} for every transfer added from now on. Existing jobs keep their settings. " +
            "Each change is confirmed before the next is sent.",
            label))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { submit(open.second, open.third) }, enabled = enabled, modifier = touch) {
                Text(if (open.third) tr("common.go_back", "Go back") else tr("common.apply_preset", "Apply preset"))
            }
            OutlinedButton(onClick = { plan = null }, modifier = touch) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}
