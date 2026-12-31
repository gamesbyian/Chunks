package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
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
import io.github.gamesbyian.chunks.l10n.tr

internal fun archiveRuleTitle(rule: LocalArchiveRule): String = when (rule) {
    is LocalArchiveRule.Place -> when (rule.kind) {
        LocalPlaceKind.PUBLIC_DOWNLOADS -> tr("local_archive_rules.downloads",
            "Downloads/{publicFOLDERNAME}",
            LocalDownloadPlaces.PUBLIC_FOLDER_NAME)
        LocalPlaceKind.APP_STORAGE -> tr("local_archive_rules.the_chunks_app_folder", "the Chunks app folder")
        LocalPlaceKind.REMOVABLE_APP_STORAGE -> tr("local_archive_rules.the_sd_card_folder", "the SD card folder")
    }
    is LocalArchiveRule.Collection -> tr("local_archive_rules.the_collection", "the collection {ruleName}", rule.name)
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
                LocalEngineHolder.current()?.baseInventory().orEmpty().mapNotNull { it.seedingIdentity() }
                    .flatMap { memberships.forTransfer(scope, it) }
            val collections = CollectionMembershipRules.ordered(names.toSet())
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
            message = tr("local_archive_rules.could_not_read_the_archive_rules", "Could not read the archive rules.")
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
                    !saved -> tr("local_archive_rules.could_not_confirm_the_archive_rule_no",
                        "Could not confirm the archive rule. No rule applies until one is saved.")
                    present -> tr("local_archive_rules.rule_added_for", "Rule added for {archiveRuleTitle}.", archiveRuleTitle(rule))
                    else -> tr("local_archive_rules.rule_removed_for_files_already_saved_stay",
                        "Rule removed for {archiveRuleTitle}. Files already saved stay.",
                        archiveRuleTitle(rule))
                }
                reads++
            } finally { busy = false }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(onClick = { open = !open; message = null }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (open) tr("local_archive_rules.hide_archive_rules", "Hide archive rules") else tr("local_archive_rules.review_archive_rules", "Review archive rules"))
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
    Text(tr("local_archive_rules.a_rule_allows_automatic_extraction_for_every",
        "A rule allows automatic extraction for every Local transfer in a folder or collection, now and later, including after a " +
        "restart. The switches above still decide whether and when it runs. You can turn off a single transfer in its archive review."), style = MaterialTheme.typography.bodySmall)
    if (choices.saved.isEmpty()) Text(tr("local_archive_rules.no_archive_rules", "No archive rules."), style = MaterialTheme.typography.bodyMedium)
    choices.saved.forEach { rule ->
        if (rule is LocalArchiveRule.Place) Text(rule.root, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { change(rule, false) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("local_archive_rules.remove_rule_for", "Remove rule for {archiveRuleTitle}", archiveRuleTitle(rule)))
        }
    }
    choices.available.forEach { rule ->
        OutlinedButton(onClick = { change(rule, true) }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("local_archive_rules.always_extract_in", "Always extract in {archiveRuleTitle}", archiveRuleTitle(rule)))
        }
    }
}
