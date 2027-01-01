package io.github.gamesbyian.chunks

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.MediaActivityStep
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UniversalAddDisplayStage
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One thing under way, or its brief result. [done] of [total] only when both are really known. */
internal data class StripItem(
    val id: String, val text: String, val running: Boolean, val done: Int? = null, val total: Int? = null,
    val problem: Boolean = false, val details: List<String> = emptyList(),
    /** What the person just did, said for a few seconds ahead of anything that runs by itself. */
    val justNow: Boolean = false, val action: StripAction? = null, val dismiss: (() -> Unit)? = null, val tag: String? = null,
    /** Goes to the exact place where this is under way or its result is kept. */
    val open: StripOpening? = null
)

/** [usable] is false once the place it leads to is gone; tapping then only shows the details. */
internal class StripOpening(val usable: () -> Boolean, val spoken: String, val run: () -> Unit)

internal class StripAction(val label: String, val spoken: String, val tag: String? = null, val run: () -> Unit)

/**
 * What Chunks is doing now, in its own space directly above the footer. It takes no room when nothing is going
 * on. It only repeats what the owners of each operation report: it starts nothing, asks nothing and is never
 * the only place a lasting problem is shown.
 */
@Composable
internal fun ActivityStrip(items: List<StripItem>, modifier: Modifier = Modifier) {
    AnimatedVisibility(items.isNotEmpty(), modifier, enter = expandVertically(), exit = shrinkVertically()) {
        // The caller omits unauthorized operations. Their names must disappear even during the exit animation.
        StripContent(items)
    }
}

@Composable
private fun StripContent(items: List<StripItem>) {
    var open by remember { mutableStateOf(false) }
    val running = items.filter { it.running }
    val lead = items.firstOrNull { it.justNow } ?: running.firstOrNull() ?: items.firstOrNull { it.problem } ?: items.firstOrNull() ?: return
    val more = items.size > 1 || items.any { it.details.isNotEmpty() }
    Surface(color = ChunksColors.Surface, contentColor = ChunksColors.Text) {
        Column(Modifier.fillMaxWidth().testTag(ChunksSemantics.ACTIVITY_STRIP)) {
            StripProgress(running)
            if (open && more) Column(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items.forEach { item ->
                    if (items.size > 1) Text(item.summary(), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    item.details.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (item.id != lead.id || items.size > 1) item.open?.takeIf { it.usable() }?.let { opening ->
                        TextButton(opening.run, Modifier.heightIn(min = 48.dp).semantics { contentDescription = opening.spoken }) {
                            Text(tr("common.open", "Open"))
                        }
                    }
                    if (item.id != lead.id) Row {
                        item.action?.let { action ->
                            TextButton(action.run, stripActionModifier(action)) { Text(action.label) }
                        }
                        StripDismiss(item)
                    }
                }
            }
            val opening = lead.open?.takeIf { items.size == 1 && it.usable() }
            val toggle = if (opening != null) Modifier.clickable(onClickLabel = opening.spoken, role = Role.Button, onClick = opening.run)
                else if (!more) Modifier else Modifier.clickable(role = Role.Button) { open = !open }
                .semantics { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
            Row(Modifier.fillMaxWidth().then(toggle).heightIn(min = if (more || opening != null) 48.dp else 36.dp).padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(lead.summary(), Modifier.weight(1f).then(lead.tag?.let { Modifier.testTag(it) } ?: Modifier)
                    // Spoken when something ends. Progress is there to read, not announced step by step.
                    .semantics { if (running.isEmpty() || lead.justNow) liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (lead.problem) MaterialTheme.colorScheme.error else ChunksColors.Text)
                lead.action?.let { action ->
                    TextButton(action.run, stripActionModifier(action).heightIn(min = 48.dp)) { Text(action.label) } }
                StripDismiss(lead)
                if (items.size > 1) Text("+${items.size - 1}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                if (opening != null) Text("›", style = MaterialTheme.typography.labelLarge)
                else if (more) Text(if (open) "▾" else "▴", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

private fun stripActionModifier(action: StripAction) =
    (action.tag?.let { Modifier.testTag(it) } ?: Modifier).semantics { contentDescription = action.spoken }

@Composable
private fun StripDismiss(item: StripItem) {
    val dismiss = item.dismiss ?: return
    IconButton(dismiss, Modifier.semantics { contentDescription = tr("activity_strip.dismiss", "Dismiss {itemText}", item.text) }) { Text("×") }
}

private fun StripItem.summary() = text + when {
    done != null && total != null -> tr("activity_strip.of", " · {done} of {total}", done, total)
    done != null && done > 0 -> tr("activity_strip.done", " · {done} done", done)
    else -> ""
}

@Composable
private fun StripProgress(running: List<StripItem>) {
    val only = running.singleOrNull()
    val bar = Modifier.fillMaxWidth()
    if (only?.done != null && only.total != null && only.total > 0) LinearProgressIndicator({ only.done.toFloat() / only.total }, bar,
        color = ChunksColors.Cyan, trackColor = ChunksColors.Muted)
    else if (running.isNotEmpty()) LinearProgressIndicator(bar, color = ChunksColors.Cyan, trackColor = ChunksColors.Muted)
}

/** True for a moment after [active] ends, and only if it was seen active here. */
@Composable
private fun justEnded(active: Boolean): Boolean {
    var seen by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (active) seen = true
        else if (seen) { delay(TERMINAL_MS); seen = false }
    }
    return seen && !active
}

private const val TERMINAL_MS = 4_000L

@Composable
internal fun rememberRecoveryStripItem(owner: Any?, visibility: Int): MutableState<StripItem?> {
    val state = remember(owner, visibility) { mutableStateOf<StripItem?>(null) }
    val item = state.value
    LaunchedEffect(item) {
        if (item?.justNow == true) {
            delay(TERMINAL_MS)
            if (state.value === item) state.value = null
        }
    }
    return state
}

/** Artwork work for the transfers that may be shown now. Anything else, such as a locked client's, is left out. */
@Composable
internal fun artworkActivity(steps: Map<MediaTransferKey, MediaActivityStep>, sources: Collection<EnvironmentTransferSnapshot>): StripItem? {
    val names = remember(steps.keys, sources) {
        if (steps.isEmpty()) emptyMap()
        else sources.flatMap { it.transfers }.associate { MediaTransferKey.of(it.key) to it.displayName }.filterKeys { it in steps }
    }
    val shown = steps.filterKeys { it in names }
    val active = shown.values.any { it.active }
    val ended = justEnded(active)
    return if (active || ended) artworkStripItem(shown, names) else null
}

internal fun artworkStripItem(shown: Map<MediaTransferKey, MediaActivityStep>, names: Map<MediaTransferKey, String>): StripItem {
    val active = shown.values.any { it.active }
    val count = shown.values.groupingBy { it }.eachCount()
    val details = shown.entries.sortedByDescending { it.value.active }.take(30).map { (key, step) -> "${names[key]}: " + when (step) {
        MediaActivityStep.QUEUED -> tr("activity_strip.waiting_for_its_turn", "waiting for its turn")
        MediaActivityStep.IDENTIFYING -> "identifying"
        MediaActivityStep.RETRIEVING -> tr("activity_strip.getting_artwork", "getting artwork")
        MediaActivityStep.FOUND -> tr("activity_strip.artwork_found", "artwork found")
        MediaActivityStep.UNAVAILABLE -> tr("activity_strip.no_artwork_available", "no artwork available")
        MediaActivityStep.FAILED -> tr("activity_strip.failed_will_be_tried_again", "failed, will be tried again")
        MediaActivityStep.DEFERRED -> tr("activity_strip.waiting_until_its_possible", "waiting until it's possible")
    } }
    // New transfers can join while this runs, so there is no total to promise.
    if (active) return StripItem("artwork", if (count.keys.any { it == MediaActivityStep.RETRIEVING }) tr("activity_strip.getting_artwork_2",
        "Getting artwork") else tr("activity_strip.identifying_artwork",
        "Identifying artwork"),
        true, done = shown.values.count { !it.active }, details = details)
    val parts = listOfNotNull(count[MediaActivityStep.FOUND]?.let { tr("activity_strip.found", "{value} found", it) }, count[MediaActivityStep.UNAVAILABLE]?.let { tr("activity_strip.unavailable",
        "{value} unavailable",
        it) },
        count[MediaActivityStep.FAILED]?.let { tr("activity_strip.failed", "{value} failed", it) }, count[MediaActivityStep.DEFERRED]?.let { tr("activity_strip.to_try_later",
            "{value} to try later",
            it) })
    return StripItem("artwork", tr("activity_strip.artwork", "Artwork: {parts}", parts.joinToString(", ")), false, problem = MediaActivityStep.FAILED in count, details = details)
}

/** The Transfers screen's own operations, from the state each of them already keeps. */
@Composable
internal fun transferActivity(
    refresh: ListRefresh, removals: List<RemovalRun>, sources: Collection<EnvironmentTransferSnapshot>,
    visible: (EnvironmentId) -> Boolean, batchRunning: Boolean, quickName: String?, priority: SelectedFilePriorityRun, localChange: Boolean
): List<StripItem> {
    val steps by (io.github.gamesbyian.chunks.media.LocalTransferMediaController.current?.activity ?: NO_STEPS).collectAsState()
    val artwork = artworkActivity(steps, sources)
    val removing = removals.filter { visible(it.key.environment) }
    return buildList {
        removing.forEach { add(removalStripItem(it, refresh::start)) }
        if (priority.running) add(StripItem("priority", tr("activity_strip.setting_file_priority", "Setting file priority"), true, priority.results.size, priority.files.size))
        else if (batchRunning) add(StripItem("batch", tr("activity_strip.changing_the_selected_transfers",
            "Changing the selected transfers"), true))
        if (quickName != null) add(StripItem("quick", tr("activity_strip.changing", "Changing {quickName}", quickName), true))
        if (localChange && none { it.id.startsWith("remove") }) add(StripItem("local", tr("activity_strip.changing_a_transfer_on_this_device",
            "Changing a transfer on this device"), true))
        if (refresh.active) add(StripItem("refresh", tr("activity_strip.refreshing_the_list", "Refreshing the list"), true))
        artwork?.let(::add)
        refresh.failed?.let { add(if (it == 0) StripItem("refresh", tr("activity_strip.list_refreshed", "List refreshed"), false)
            else StripItem("refresh", if (it == 1) tr("activity_strip.1_list_could_not_be_refreshed", "1 list could not be refreshed") else tr("activity_strip.lists_could_not_be_refreshed",
                "{value} lists could not be refreshed",
                it), false, problem = true)) }
    }
}

private fun removalStripItem(run: RemovalRun, refresh: () -> Unit): StripItem {
    val name = run.name.take(48)
    val id = tr("activity_strip.remove", "remove {rowKeyText}", rowKeyText(run.key))
    val text = when (run.phase) {
        RemovalPhase.RUNNING -> tr("activity_strip.removing", "Removing {name}", name)
        RemovalPhase.REMOVED -> tr("activity_strip.removed", "Removed {name}", name)
        RemovalPhase.REMOVED_WITH_FILES -> tr("activity_strip.removed_and_deleted_its_files", "Removed {name} and deleted its files", name)
        RemovalPhase.REMOVED_FILES_UNCONFIRMED -> tr("activity_strip.removed_file_deletion_unconfirmed",
            "Removed {name} · file deletion unconfirmed",
            name)
        RemovalPhase.NOT_REMOVED -> tr("activity_strip.couldnt_remove", "Couldn’t remove {name}", name)
        RemovalPhase.UNCONFIRMED -> tr("activity_strip.removal_unconfirmed", "Removal unconfirmed · {name}", name)
    }
    val problem = run.phase == RemovalPhase.REMOVED_FILES_UNCONFIRMED ||
        run.phase == RemovalPhase.NOT_REMOVED || run.phase == RemovalPhase.UNCONFIRMED
    if (run.phase == RemovalPhase.RUNNING) return StripItem(id, text, true)
    return StripItem(id, text, false, problem = problem, details = listOf(run.name, run.text, run.key.storedIdentity()),
        justNow = !problem,
        action = if (!problem) null else StripAction(tr("common.refresh", "Refresh"), tr("activity_strip.refresh_transfers_after_removal",
            "Refresh transfers after removal")) { refresh() },
        dismiss = if (!problem) null else ({ TransferRemovals.dismiss(run.key) }))
}

@Composable
internal fun addStripItem(receipt: UniversalAddTransferReceipt, review: (EnvironmentId) -> Unit): StripItem? {
    val stage = receipt.display.stage
    val running = stage == UniversalAddDisplayStage.SUBMITTING || stage == UniversalAddDisplayStage.REGISTERED_CHECKING
    var dismissed by remember(receipt.key, receipt.display) { mutableStateOf(false) }
    if (dismissed || stage == UniversalAddDisplayStage.VERIFIED) return null
    return StripItem(tr("activity_strip.add", "add {rowKeyText}", rowKeyText(receipt.key)), receipt.display.title, running, problem = !running,
        details = listOf(receipt.display.explanation, receipt.key.storedIdentity()),
        action = StripAction(tr("common.review", "Review"), tr("activity_strip.review_add_on", "Review Add on {clientLabel}", receipt.clientLabel),
            ChunksSemantics.TRANSFERS_ADD_REVIEW + "." + receipt.key.environment.value) { review(receipt.key.environment) },
        dismiss = if (running) null else ({ dismissed = true }), tag = ChunksSemantics.TRANSFERS_ADD_RECEIPT)
}

/**
 * Keep receipt projection and keyed Compose work out of ChunksApp's very large DEX method.
 * This is a view of the retained Add owner, never a new owner or a dispatch path.
 */
internal fun rootActivityEnvironment(id: String?): EnvironmentId? = id?.let { EnvironmentId(it) }

internal fun collectRootAddReceipts(
    owner: LocalAddAttemptOwner,
    remote: EnvironmentId?,
    aliasScope: String,
    activeAddDisplayName: String?,
    profiles: List<CombinedReadOnlyProtocolProfile>
): List<UniversalAddTransferReceipt> {
    val controller = owner.attempts
    val local = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
    val localAttempt = owner.session
    val protocol = owner.protocolAttempt
    return buildList {
        val localSubmitting = controller.isSubmitting(local)
        controller.observationRevision(local)
        localAttempt.coordinator.transferReceipt(local, tr("common.local", "Local"), localSubmitting,
            localAttempt.registrationFromThisSubmission)?.let(::add)
        if (remote != null) owner.remoteSessions.existingForAccount(aliasScope)?.let { attempt ->
            controller.observationRevision(remote)
            val submitting = attempt.submitting || controller.isSubmitting(remote)
            attempt.coordinator.transferReceipt(remote,
                attempt.submittedDisplayName ?: activeAddDisplayName ?: "rTorrent", submitting)?.let(::add)
        }
        // Observe the exact retained attempt even if its profile is not selected.
        val protocolBusy = protocol.busy
        val profileId = protocol.profileId
        if (profileId != null) {
            val profile = profiles.singleOrNull { it.id == profileId }
            if (profile != null) {
                controller.observationRevision(profile.environment)
                val submitting = protocolBusy || controller.isSubmitting(profile.environment)
                protocol.coordinator(profileId)
                    .transferReceipt(profile.environment, profile.label, submitting)?.let(::add)
            }
        }
    }
}

@Composable
internal fun rootAddActivityItems(
    owner: LocalAddAttemptOwner,
    remote: EnvironmentId?,
    aliasScope: String,
    activeAddDisplayName: String?,
    profiles: List<CombinedReadOnlyProtocolProfile>,
    review: (EnvironmentId) -> Unit
): List<Pair<EnvironmentId, StripItem>> {
    val items = ArrayList<Pair<EnvironmentId, StripItem>>()
    for (receipt in collectRootAddReceipts(owner, remote, aliasScope, activeAddDisplayName, profiles)) {
        val item = androidx.compose.runtime.key(receipt.key) { addStripItem(receipt, review) }
        if (item != null) items.add(receipt.key.environment to item)
    }
    return items
}

/** Composition-held display state only; the existing operation owners retain their receipts. */
internal class RootOperationActivityState(
    val local: MutableState<StripItem?>,
    val remoteLifecycle: MutableState<StripItem?>,
    val remoteCopy: MutableState<StripItem?>
)

@Composable
internal fun rememberRootOperationActivity(
    server: io.github.gamesbyian.chunks.rpc.RTorrentRemote?,
    aliasScope: String
): RootOperationActivityState {
    val local = remember { mutableStateOf<StripItem?>(null) }
    val remoteScope = server to aliasScope
    val lifecycle = rememberRecoveryStripItem(remoteScope, TransferPrivacyRuntime.visibilityRevision)
    val copy = rememberRecoveryStripItem(remoteScope, TransferPrivacyRuntime.visibilityRevision)
    return remember(local, lifecycle, copy) { RootOperationActivityState(local, lifecycle, copy) }
}

@Composable
internal fun RootTransferActivityForSection(
    section: Section,
    adds: List<Pair<EnvironmentId, StripItem>>,
    reveal: AddReveal?,
    review: (EnvironmentId) -> Unit,
    remote: EnvironmentId?,
    aliasScope: String,
    profiles: List<CombinedReadOnlyProtocolProfile>,
    verifiedProfileId: String?,
    refresh: () -> Unit,
    operations: RootOperationActivityState
) {
    if (section == Section.COMBINED) return
    RootTransferActivity(adds, reveal, review, remote, aliasScope,
        profiles.filter { it.id == verifiedProfileId }, refresh,
        operations.local.value.takeIf { section == Section.LOCAL },
        if (section == Section.TRANSFERS) listOfNotNull(operations.remoteLifecycle.value, operations.remoteCopy.value)
        else emptyList())
}

private val NO_STEPS = kotlinx.coroutines.flow.MutableStateFlow(emptyMap<MediaTransferKey, MediaActivityStep>())

private data class FooterTransferAdmission(
    val labels: Map<EnvironmentId, String> = emptyMap(),
    val showLocalAction: Boolean = false,
    val showRemoteAction: Boolean = false
)

/** The app footer may show an exact receipt outside a client gate only for an unlocked-by-policy scope. */
@Composable
internal fun RootTransferActivity(
    adds: List<Pair<EnvironmentId, StripItem>>,
    reveal: AddReveal?,
    review: (EnvironmentId) -> Unit,
    remote: EnvironmentId?,
    aliasScope: String,
    profiles: List<CombinedReadOnlyProtocolProfile>,
    refresh: () -> Unit,
    localActivity: StripItem?,
    remoteActivity: List<StripItem> = emptyList()
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val revision = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val activity = LocalActivity.current
    val admission = androidx.compose.runtime.key(context, revision, visibility, remote, aliasScope, profiles) {
        val admitted by produceState(FooterTransferAdmission()) {
            value = withContext(Dispatchers.IO) {
                val store = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore(context)
                fun canShow(scope: String?) = scope != null &&
                    store.mode(scope) == io.github.gamesbyian.chunks.privacy.TransferLockMode.NEVER
                val localScope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
                val localUnlockedByPolicy = canShow(localScope)
                val labels = buildMap {
                    if (localUnlockedByPolicy) put(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, tr("common.this_device",
                        "this device"))
                    if (remote != null && canShow(io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope
                            .fromAuthenticatedAliasScope(aliasScope))) put(remote, "rTorrent")
                    for (profile in profiles)
                        if (canShow(CombinedReadOnlyProtocolAdmission.privacyScope(profile)))
                            put(profile.environment, profile.label)
                }
                val remoteScope = remote?.let {
                    io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope.fromAuthenticatedAliasScope(aliasScope)
                }
                FooterTransferAdmission(labels,
                    localUnlockedByPolicy || TransferPrivacyVisibility.current(context, activity, localScope).mayShow,
                    remoteScope != null && TransferPrivacyVisibility.current(context, activity, remoteScope).mayShow)
            }
        }
        admitted
    }
    val labels = admission.labels
    val added = addedStripItem(reveal, labels::get, review, waitForList = false)
    ActivityStrip(buildList {
        added?.let(::add)
        if (admission.showLocalAction) localActivity?.let(::add)
        if (admission.showRemoteAction) addAll(remoteActivity)
        adds.forEach { (environment, item) -> if (environment in labels) add(item) }
        TransferRemovals.runs.forEach { run ->
            if (run.key.environment in labels) add(removalStripItem(run, refresh))
        }
    })
}

@Composable
internal fun LocalTransferOperationActivity(
    message: String?, needsAttention: Boolean, shared: MutableState<StripItem?>?, dismissed: () -> Unit
) {
    val dismiss by androidx.compose.runtime.rememberUpdatedState(dismissed)
    val item = remember(message, needsAttention) {
        message?.let {
            StripItem("local-screen", it, running = false, problem = needsAttention, justNow = !needsAttention,
                details = if (needsAttention) listOf(it) else emptyList(),
                dismiss = if (needsAttention) ({ dismiss() }) else null)
        }
    }
    LaunchedEffect(item) {
        if (item?.justNow == true) {
            delay(TERMINAL_MS)
            dismiss()
        }
    }
    if (shared == null) ActivityStrip(listOfNotNull(item))
    else {
        SideEffect { shared.value = item }
        DisposableEffect(shared) { onDispose { shared.value = null } }
    }
}
