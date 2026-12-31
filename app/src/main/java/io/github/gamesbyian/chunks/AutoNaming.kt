package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.TransferMediaAssignment
import io.github.gamesbyian.chunks.media.rememberConfirmedMediaAssignments
import io.github.gamesbyian.chunks.model.AliasReviewPlanner
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** When the explanation is shown again: a week without automatic naming having changed a name. */
internal const val NAMING_FAMILIAR_MS = 168L * 60 * 60 * 1000

/** How long a tap waits for another one. A single tap starts after this, so it stays short. */
internal const val NAMING_TAP_MS = 260L
private const val NAMING_UNDO_MS = 10_000L
private const val NAMING_NOTE_MS = 4_000L

internal val AUTO_NAME_HELP: String get() = tr("auto_naming.the_magic_pencil_above_the_transfers_gives",
    "The magic pencil above the transfers gives suggested names to the transfers in the current list. Tap it three times quickly to " +
    "undo the last time it changed names.")

/** A clock that was set back counts as a long absence, which only means one explanation more. */
internal fun namingReminderDue(last: Long?, now: Long, wanted: Boolean): Boolean =
    wanted && (last == null || now < last || now - last >= NAMING_FAMILIAR_MS)

/** Best existing suggestion of each row, for transfers whose exact owner may be named here. Reads nothing remote. */
internal fun automaticNames(
    rows: List<UnifiedTransferObservation>, scopes: Map<EnvironmentId, String>,
    confirmed: Map<MediaTransferKey, TransferMediaAssignment>, store: TransferAliasStore, checkActive: () -> Unit = {}
): List<TransferAliasStore.AutomaticName> {
    val owned = rows.mapNotNull { row ->
        val key = row.aliasOwner?.takeIf { row.metadataPending != true && !row.localIdentityUnresolved } ?: return@mapNotNull null
        scopes[key.environment]?.takeIf { it.isNotBlank() }?.let { Triple(it, key.storedIdentity(), row) }
    }
    val open = store.withoutChoice(owned.map { it.first to it.second })
    // The review of names in Options offers the same first suggestion.
    return owned.filter { (it.first to it.second) in open }.groupBy { it.first }.flatMap { (scope, members) ->
        members.chunked(AliasReviewPlanner.MAX_REVIEW_ITEMS).flatMap { part ->
            checkActive()
            AliasReviewPlanner.discoverFrom(part, { it.second }, { it.third.originalName }, hasAlias = { false },
                identified = { identifiedMediaNameSuggestions(confirmed[MediaTransferKey.of(it.third.key)], it.third.originalName) },
                validIdentity = { true })
        }.map { TransferAliasStore.AutomaticName(scope, it.hash, it.originalName, it.suggestedName) }
    }
}

private fun names(count: Int) = if (count == 1) "1 transfer" else tr("common.transfers_2", "{count} transfers", count)

internal fun namingSummary(considered: Int, result: TransferAliasStore.AutomaticResult): String = when {
    result.failed -> tr("auto_naming.couldnt_save_the_names_nothing_was_changed", "Couldn’t save the names. Nothing was changed.")
    result.changed == 0 -> tr("auto_naming.no_transfers_here_need_a_suggested_name", "No transfers here need a suggested name")
    considered > result.changed -> tr("auto_naming.named_left_as_they_were",
        "Named {names} · {considered} left as they were",
        names(result.changed), considered - result.changed)
    else -> tr("auto_naming.named", "Named {names}", names(result.changed))
}

internal fun namingUndoSummary(result: TransferAliasStore.AutomaticResult?): String = when {
    result == null -> tr("auto_naming.no_automatic_naming_to_undo", "No automatic naming to undo")
    result.failed -> tr("auto_naming.couldnt_undo_the_names_nothing_was_changed", "Couldn’t undo the names. Nothing was changed.")
    result.changed == 0 -> tr("auto_naming.every_one_of_those_names_has_changed",
        "Every one of those names has changed since, so nothing was undone")
    result.skipped > 0 -> tr("auto_naming.restored_changed_since_and_kept",
        "Restored {names} · {skipped} changed since and kept",
        names(result.changed), result.skipped)
    else -> tr("auto_naming.restored", "Restored {names}", names(result.changed))
}

/** What one run may name, taken together so a later list, account or lock cannot be mixed in. */
internal class NamingView(
    val rows: List<UnifiedTransferObservation>, val scopes: Map<EnvironmentId, String>,
    val current: () -> Boolean
)

/** The magic pencil of one Transfers screen. Tells one tap from three, runs one thing at a time and reports it. */
internal class AutoNaming(
    private val context: Context, private val coroutines: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val store = TransferAliasStore(context)
    var asking by mutableStateOf(false)
        private set
    var report by mutableStateOf<StripItem?>(null)
    var working by mutableStateOf(false)
        private set
    private var taps by mutableIntStateOf(0)
    private var waiting: Job? = null

    /** One or two quick taps name once; the third undoes and names nothing. */
    fun tap(view: () -> NamingView?, confirmed: () -> Map<MediaTransferKey, TransferMediaAssignment>) {
        waiting?.cancel()
        if (++taps >= 3) {
            taps = 0
            undo()
            return
        }
        waiting = coroutines.launch {
            delay(NAMING_TAP_MS)
            taps = 0
            val last = withContext(Dispatchers.IO) { store.lastAutomaticNaming() }
            if (namingReminderDue(last, now(), DisplayOption.NAMING_REMINDER.on)) asking = true
            else name(view(), confirmed())
        }
    }

    fun cancel() { asking = false }

    fun proceed(view: NamingView?, confirmed: Map<MediaTransferKey, TransferMediaAssignment>) {
        asking = false
        name(view, confirmed)
    }

    private fun name(view: NamingView?, confirmed: Map<MediaTransferKey, TransferMediaAssignment>) = run {
        if (view == null) return@run StripItem(ID, tr("auto_naming.the_list_is_still_loading_try_again",
            "The list is still loading. Try again in a moment."), false)
        val result = withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            store.saveAutomatic(automaticNames(view.rows, view.scopes, confirmed, store) { task.ensureActive() }, now()) {
                task.isActive && view.current()
            }
        }
        StripItem(ID, namingSummary(view.rows.size, result), false, problem = result.failed, justNow = !result.failed,
            action = if (result.changed == 0) null
                else StripAction(tr("auto_naming.undo", "Undo"), tr("auto_naming.undo_automatic_naming", "Undo automatic naming"), "auto-name-undo") { undo() })
    }

    fun undo() = run {
        val result = withContext(Dispatchers.IO) { store.undoAutomatic() }
        StripItem(ID, namingUndoSummary(result), false, problem = result?.failed == true, justNow = result?.failed != true)
    }

    private fun run(work: suspend () -> StripItem) {
        if (working) return
        working = true
        coroutines.launch {
            try {
                report = try { work() } catch (cancel: CancellationException) { throw cancel } catch (_: RuntimeException) {
                    StripItem(ID, tr("auto_naming.couldnt_change_the_names", "Couldn’t change the names."), false, problem = true)
                }
            } finally { working = false }
        }
    }

    private companion object { const val ID = "auto-name" }
}

@Composable
internal fun rememberAutoNaming(): AutoNaming {
    val context = LocalContext.current.applicationContext
    val coroutines = rememberCoroutineScope()
    val naming = remember(context) { AutoNaming(context, coroutines) }
    val accessibility = LocalAccessibilityManager.current
    val report = naming.report
    LaunchedEffect(report) {
        if (report == null) return@LaunchedEffect
        val action = report.action != null
        val usual = if (action) NAMING_UNDO_MS else NAMING_NOTE_MS
        delay(accessibility?.calculateRecommendedTimeoutMillis(usual, containsText = true, containsControls = action) ?: usual)
        if (naming.report === report) naming.report = null
    }
    return naming
}

@Composable
internal fun AutoNameButton(naming: AutoNaming, enabled: Boolean, view: () -> NamingView?) {
    val confirmed by rememberUpdatedState(rememberConfirmedMediaAssignments().value)
    val latest by rememberUpdatedState(view)
    ToolbarButton("auto-name", R.drawable.chunks_glyph_auto_name, false, enabled,
        Modifier.testTag("transfers-auto-name").semantics {
            contentDescription = tr("auto_naming.auto_name_transfers", "Auto-name transfers")
            stateDescription = if (naming.working) tr("auto_naming.working", "Working") else tr("common.ready", "Ready")
            // A triple tap is no gesture a screen reader or switch can make.
            customActions = listOf(CustomAccessibilityAction(tr("auto_naming.undo_last_automatic_naming", "Undo last automatic naming")) { naming.undo(); true })
        }) { naming.tap({ latest() }, { confirmed }) }
    if (naming.asking) AutoNameReminder(naming::cancel) { naming.proceed(latest(), confirmed) }
}

@Composable
private fun AutoNameReminder(onCancel: () -> Unit, onProceed: () -> Unit) = ChunksModal(tr("auto_naming.auto_name_transfers",
    "Auto-name transfers"), onCancel, tall = false,
    footer = { ModalActions(tr("common.cancel", "Cancel"), onCancel, tr("auto_naming.proceed", "Proceed"), true, onProceed) }) { place ->
    Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("auto_naming.transfers_in_the_current_list_that_were",
            "Transfers in the current list that were never renamed get their suggested name, including those further down."))
        Text(tr("auto_naming.names_you_chose_or_restored_stay_as",
            "Names you chose or restored stay as they are. Files and folders are not renamed."))
        Text(tr("auto_naming.tap_the_pencil_three_times_quickly_to",
            "Tap the pencil three times quickly to undo the last time it changed names."))
    }
}

/** The naming preference with the same Undo as the pencil, for as long as there is something to undo. */
@Composable
internal fun NamingOptionsCard() = SettingsCard {
    val context = LocalContext.current
    val coroutines = rememberCoroutineScope()
    val naming = remember(context) { AutoNaming(context.applicationContext, coroutines) }
    val revision = TransferAliasStore.revision
    val undoable by produceState(false, revision, naming.report) {
        value = withContext(Dispatchers.IO) { TransferAliasStore(context).hasAutomaticBatch() }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("auto_naming.naming", "Naming"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        DisplayOptionSwitch(DisplayOption.NAMING_REMINDER)
        Text(AUTO_NAME_HELP, style = MaterialTheme.typography.bodySmall)
        if (undoable) OutlinedButton(onClick = naming::undo, enabled = !naming.working,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("naming-undo")) { Text(tr("auto_naming.undo_last_automatic_naming",
                "Undo last automatic naming")) }
        naming.report?.let { SelectableMessage(it.text, style = MaterialTheme.typography.bodySmall) }
    }
}
