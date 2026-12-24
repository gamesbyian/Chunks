package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun archiveRuleTitle(rule: LocalArchiveRule): String = when (rule) {
    is LocalArchiveRule.Place -> when (rule.kind) {
        LocalPlaceKind.PUBLIC_DOWNLOADS -> "Downloads/${LocalDownloadPlaces.PUBLIC_FOLDER_NAME}"
        LocalPlaceKind.APP_STORAGE -> "the Chunks app folder"
        LocalPlaceKind.REMOVABLE_APP_STORAGE -> "the SD card folder"
    }
    is LocalArchiveRule.Collection -> "the collection ${rule.name}"
}

/** Rules that could be added: this device's folders and collections known on this device. Reads only. */
internal class LocalArchiveRuleChoices(val saved: List<LocalArchiveRule>, val available: List<LocalArchiveRule>) {
    companion object {
        fun read(context: Context, settings: LocalArchiveAutomaticSettings): LocalArchiveRuleChoices {
            val saved = settings.rules()
            return LocalArchiveRuleChoices(saved, scopes(context).filter { choice -> saved.none { it.same(choice) } })
        }

        /** Every folder and collection known on this device. */
        fun scopes(context: Context): List<LocalArchiveRule> {
            val places = LocalDownloadPlaces.choices(context).filter { it.verified }
                .map { LocalArchiveRule.Place(it.place.kind, it.place.root.path) }
            val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
            val memberships = TransferCollectionStore(context)
            val names = CollectionNameRegistry(context).names(scope) +
                LocalEngineHolder.current()?.list().orEmpty().mapNotNull { it.seedingIdentity() }
                    .flatMap { memberships.forTransfer(scope, it) }
            val collections = CollectionMembershipRules.ordered(names.toSet()).distinctBy { it.lowercase() }
                .map(LocalArchiveRule::Collection)
            return (places + collections).filter { choice -> LocalArchiveRule.decode(choice.encoded) == choice }
        }

        private fun LocalArchiveRule.same(other: LocalArchiveRule) = this == other ||
            this is LocalArchiveRule.Collection && other is LocalArchiveRule.Collection &&
            name.equals(other.name, ignoreCase = true)
    }
}

/** Inspect, add and remove the saved archive rules. Nothing is read until the person opens it. */
@Composable
internal fun LocalArchiveRules(settings: LocalArchiveAutomaticSettings, visible: () -> Boolean) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val epoch = settings.revocation
    var open by remember { mutableStateOf(false) }
    var reads by remember { mutableIntStateOf(0) }
    var choices by remember { mutableStateOf<LocalArchiveRuleChoices?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(open, reads, epoch) {
        if (!open) return@LaunchedEffect
        choices = try { withContext(Dispatchers.IO) { LocalArchiveRuleChoices.read(app, settings) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            message = "Could not read the archive rules."
            null
        }
    }
    fun change(rule: LocalArchiveRule, present: Boolean) {
        if (busy || !visible()) return
        busy = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { settings.setRule(rule, present, epoch) }
                message = when {
                    !saved -> "Could not confirm the archive rule. No rule applies until one is saved."
                    present -> "Rule added for ${archiveRuleTitle(rule)}."
                    else -> "Rule removed for ${archiveRuleTitle(rule)}. Files already saved stay."
                }
                reads++
            } finally { busy = false }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { open = !open; message = null }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (open) "Hide archive rules" else "Review archive rules")
        }
        val shown = choices
        if (open && shown != null) LocalArchiveRuleList(shown, !busy, ::change)
        message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun LocalArchiveRuleList(
    choices: LocalArchiveRuleChoices, enabled: Boolean, change: (LocalArchiveRule, Boolean) -> Unit
) {
    Text("A rule allows automatic extraction for every Local transfer in a folder or collection, now and later, " +
        "including after a restart. The switches above still decide whether and when it runs. You can turn off a " +
        "single transfer in its archive review.", style = MaterialTheme.typography.bodySmall)
    if (choices.saved.isEmpty()) Text("No archive rules.", style = MaterialTheme.typography.bodyMedium)
    choices.saved.forEach { rule ->
        if (rule is LocalArchiveRule.Place) Text(rule.root, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { change(rule, false) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Remove rule for ${archiveRuleTitle(rule)}")
        }
    }
    choices.available.forEach { rule ->
        OutlinedButton(onClick = { change(rule, true) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Always extract in ${archiveRuleTitle(rule)}")
        }
    }
}
