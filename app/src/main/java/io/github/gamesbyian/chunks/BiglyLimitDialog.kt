package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.BiglyBtLimits
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.BiglyLimit
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun BiglyLimitDialog(account: BiglyAccount, notice: String, report: Map<String, Long>?, close: () -> Unit) {
    val rpc = remember(account) { BiglyBtRpc(account.credentials) }
    val comparisonReport = rememberSettingsComparison(rpc, "BiglyBT")
    LaunchedEffect(rpc) { comparisonReport.value = report }
    val scope = rememberCoroutineScope()
    val ticket = remember(rpc) { RemoteCredentialLock.capture() }
    val privacy = remember(rpc) { TransferPrivacyPolicyStore.revision }
    val lifecycle = remember(rpc) { TransferPrivacyRuntime.lifecycleRevision }
    fun current() = RemoteCredentialLock.current(ticket) && privacy == TransferPrivacyPolicyStore.revision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision
    var limits by remember(rpc) { mutableStateOf<BiglyBtLimits?>(null) }
    var busy by remember(rpc) { mutableStateOf(true) }
    var message by remember(rpc) { mutableStateOf("") }
    var comparison by remember(rpc) { mutableStateOf<UnconfirmedSetting<BiglyLimit>?>(null) }
    val context = LocalContext.current
    var reads by remember(rpc) { mutableIntStateOf(0) }
    val saved by produceState<TimedSwitchTarget?>(null, account) {
        value = if (account.saved == null) null else withContext(Dispatchers.IO) { AriaStallClient.saved(context, account.id) }
    }
    suspend fun refresh() {
        limits = null
        message = ""
        try {
            val observed = withTimeoutOrNull(45_000) { rpc.limits() }
            if (current()) limits = observed
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Report only the fixed text below. */ }
        finally { busy = false }
    }
    LaunchedEffect(rpc) { refresh() }
    ReviewableAlertDialog(onDismissRequest = close, title = { Text(tr("bigly_limit_dialog.biglybt_client_settings",
        "BiglyBT client settings")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(notice)
            Text(tr("bigly_limit_dialog.these_settings_affect_this_entire_client_xmwebui",
                "These settings affect this entire client. XMWebUI has no independent seeding or checking limit here."))
            if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            val before = limits
            if (!busy && current()) comparison?.let { check ->
                val field = check.field
                val value = before?.takeIf { field in it.reported }?.get(field)
                Text(check.describe(field.label, field::display, value),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            when {
                busy -> Text(tr("bigly_limit_dialog.checking_biglybt_settings", "Checking BiglyBT settings…"))
                before == null || !current() -> Text(tr("bigly_limit_dialog.refresh_or_reconnect_before_making_another_change",
                    "Refresh or reconnect before making another change."))
                else -> {
                    val rows = before.reported.map { field -> field.label + " · " + field.display(before[field]) } +
                        listOfNotNull(tr("bigly_limit_dialog.queue_size", "Queue size · {rowsCount}", before.queue.rows.size), before.queue.seedCount?.let {
                            tr("bigly_limit_dialog.separate_queues_downloads_seeds",
                                "Separate queues · {rowsCount} downloads · {value} seeds",
                                before.queue.rows.size - it, it)
                        }, before.folder?.let { tr("common.default_folder", "Default folder · {value}", it) }, before.peersGlobal?.let { tr("bigly_limit_dialog.reported_global_peer_limit_read_only",
                            "Reported global peer limit · {value} (read-only)",
                            it) },
                        before.peersPerTransfer?.let { tr("bigly_limit_dialog.reported_peers_per_transfer_read_only",
                            "Reported peers per transfer · {value} (read-only)",
                            it) }) + before.readOnlyDetails
                    CopyableClientSettingValues(before, rows, tr("bigly_limit_dialog.copy_biglybt_limits", "Copy BiglyBT limits")) {
                        current() && !busy && limits === before
                    }
                    var portableDraft by remember(before) { mutableStateOf<NativeSettingsDraft?>(null) }
                    PortableNativeSettingsControls(PortableNativeSettings.Client.BIGLYBT, before,
                        PortableNativeSettings.capture(before),
                        comparison = comparisonReport,
                        reviewable = { field, value -> PortableNativeSettings.reviewable(before, field, value) },
                        onReview = { portableDraft = it }) { current() && !busy && limits === before }
                    before.folder?.let { shown ->
                        BiglyDefaultFolderForm(before, shown) { chosen ->
                            if (busy || !current() || limits !== before) return@BiglyDefaultFolderForm
                            busy = true
                            message = ""
                            comparison = null
                            scope.launch {
                                val result = withTimeoutOrNull(60_000L) {
                                    withContext(RemoteWriteOwnerFence(::current)) {
                                        rpc.folderEditor(::current).apply(before, Unit, chosen)
                                    }
                                }
                                if (current()) {
                                    limits = (result as? SettingEditOutcome.Verified)?.observed
                                    message = biglyOutcome(result, tr("bigly_limit_dialog.default_folder",
                                        "Default folder · {chosen}",
                                        chosen))
                                }
                                busy = false
                            }
                        }
                    }
                    saved?.let {
                        TimedLimitStatus(it, reads) { bytes -> "${bytes / 1024} KiB/s" }
                        PhoneSpeedRuleSection(it, reads) { bytes -> "${bytes / 1024} KiB/s" }
                    }
                    BiglyLimitForm(before, portableDraft, timed = saved != null) { field, count, until ->
                        if (busy || !current() || limits !== before) return@BiglyLimitForm
                        busy = true
                        message = ""
                        scope.launch {
                            val result = withTimeoutOrNull(60_000L) {
                                withContext(RemoteWriteOwnerFence(::current)) {
                                    rpc.limitEditor(::current).apply(before, field, count)
                                }
                            }
                            val note = saved?.let { client -> OverallRateClient.field(field)?.let { rate ->
                                OverallRateClient.rates(before)?.let { was ->
                                    TimedLimits.recordOverall(context, client, rate, was, count * 1024, until,
                                        (result as? SettingEditOutcome.Verified)?.observed?.let { OverallRateClient.rates(it) })
                                }
                            } }
                            reads++
                            if (current()) {
                                comparison = UnconfirmedSetting.after(result, field, before[field], count)
                                limits = (result as? SettingEditOutcome.Verified)?.observed
                                message = biglyOutcome(result, "${field.label} · ${field.display(count)}") + note?.let { " $it" }.orEmpty()
                            }
                            busy = false
                        }
                    }
                }
            }
            limits?.takeIf { !busy && current() }?.let { read ->
                ForegroundTrafficPanel(rpc, "BiglyBT", ::current, rpc::trafficTotals)
                PeerFilterSettings("BiglyBT", "BiglyBT", remember(rpc) {
                    io.github.gamesbyian.chunks.rpc.PeerFilterEditor(io.github.gamesbyian.chunks.rpc.BiglyBtPeerFilter(rpc, ::current)) }, ::current)
                ClientPortFromHere("BiglyBT", rpc, ::current) {
                    val host = java.net.URI(account.credentials.endpoint).host?.removePrefix("[")?.removeSuffix("]")
                    if (host == null) null else read.listenPort?.let { RemotePeerSource.listener(host, it, "BiglyBT") }
                }
                io.github.gamesbyian.chunks.snapshots.ListedClientInventory(
                    remember(rpc) { io.github.gamesbyian.chunks.snapshots.InventoryRoster.of(rpc) }, "BiglyBT", ::current)
            }
            ClientCannotSection(io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT)
            OutlinedButton(enabled = !busy && current(), onClick = {
                busy = true
                scope.launch { refresh() }
            }, modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("bigly_limit_dialog.refresh_biglybt_settings",
                "Refresh BiglyBT settings")) }
        }
    }, confirmButton = {
        OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.back_to_inventory",
            "Back to inventory")) }
    })
}

private fun biglyOutcome(result: SettingEditOutcome<BiglyBtLimits>?, change: String) = when (result) {
    is SettingEditOutcome.Verified -> tr("bigly_limit_dialog.verified_on_biglybt", "Verified on BiglyBT · {change}", change)
    is SettingEditOutcome.Unchanged -> tr("common.already_set_nothing_sent", "Already set. Nothing sent.")
    is SettingEditOutcome.Refused, is SettingEditOutcome.ChangedSinceReview ->
        tr("bigly_limit_dialog.no_change_sent_review_the_latest_settings", "No change sent. Review the latest settings and jobs.")
    else -> tr("bigly_limit_dialog.change_unconfirmed_refresh_before_another_edit_no",
        "Change unconfirmed. Refresh before another edit. No automatic retry.")
}

@Composable
internal fun BiglyDefaultFolderForm(owner: Any, shown: String, apply: (String) -> Unit) {
    var draft by remember(owner) { mutableStateOf<String?>(null) }
    var review by remember(owner) { mutableStateOf(false) }
    val typed = draft
    val button = Modifier.heightIn(min = 48.dp)
    if (typed == null) {
        OutlinedButton(onClick = { draft = shown }, modifier = button) { GlyphLabel(R.drawable.chunks_glyph_folder, tr("bigly_limit_dialog.change_default_folder",
            "Change Default folder")) }
        return
    }
    val valid = BiglyBtRpc.validFolder(typed) && typed != shown
    if (review && valid) {
        Text(tr("bigly_limit_dialog.default_folder_2", "Default folder · {shown} → {typed}", shown, typed))
        Text(tr("bigly_limit_dialog.other_apps_adding_to_this_client_use",
            "Other apps adding to this client use this folder. Unfinished files go there too. Current jobs are not moved. Chunks does " +
            "not check that the folder exists or can be written."))
        Button(onClick = { apply(typed) }, modifier = button) { Text(tr("bigly_limit_dialog.apply_biglybt_folder", "Apply BiglyBT folder")) }
    } else {
        OutlinedTextField(value = typed, onValueChange = { draft = it.take(1024) }, singleLine = true,
            label = { Text(tr("bigly_limit_dialog.default_folder_on_biglybt", "Default folder on BiglyBT")) }, isError = !BiglyBtRpc.validFolder(typed))
        Button(onClick = { review = true }, enabled = valid, modifier = button) { Text(tr("bigly_limit_dialog.review_biglybt_folder",
            "Review BiglyBT folder")) }
    }
    TextButton(onClick = { review = false; draft = null }, modifier = button) { Text(tr("common.cancel_folder_change",
        "Cancel folder change")) }
}

@Composable
internal fun BiglyLimitForm(before: BiglyBtLimits, draft: NativeSettingsDraft? = null,
    timed: Boolean = false, apply: (BiglyLimit, Long, Long?) -> Unit) {
    val proposed = draft?.takeIf { PortableNativeSettings.reviewable(before, it.key, it.value) }
    var selected by remember(before, draft) {
        mutableStateOf(proposed?.let { candidate -> before.reported.singleOrNull { it.key == candidate.key } })
    }
    var text by remember(before, draft) { mutableStateOf(proposed?.let { selected?.input(it.value) }.orEmpty()) }
    var review by remember(before, draft) { mutableStateOf(proposed != null) }
    val field = selected
    if (field == null) {
        if (before.available(BiglyLimit.DOWNLOADS).isEmpty()) {
            QueueBlockers(remember(before) { before.queue.rows.map { it.blockers() } }, before.queue::positionLabel)
            Text(tr("bigly_limit_dialog.slots_and_the_stop_ratio_can_change",
                "Slots and the stop ratio can change only while every job is stopped and identified. Slot changes also require " +
                "positive limits with downloads within the total."))
        }
        val editable = before.reported.filter { !before.available(it).isEmpty() }
        fun edit(it: BiglyLimit) { selected = it; text = it.input(before[it]); review = false }
        val readings = remember(before) { mapOf(PortableNativeSettings.Client.BIGLYBT to PortableNativeSettings.capture(before)) }
        NativeSettingSearchField(readings, { true }) { match -> editable.singleOrNull { it.key == match.key }?.let(::edit) }
        editable.forEach {
            OutlinedButton(onClick = { edit(it) },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("bigly_limit_dialog.change", "Change {label}", it.label)) }
        }
        return
    }
    if (field.isSwitch) {
        val target = 1L - before[field]
        Text("${field.label} · ${field.display(before[field])} → ${field.display(target)}")
        if (field == BiglyLimit.ENCRYPTION) Text(if (target == 1L)
            tr("bigly_limit_dialog.peers_that_cannot_encrypt_will_be_refused",
                "Peers that cannot encrypt will be refused, which can leave transfers with fewer or no peers.")
        else tr("bigly_limit_dialog.biglybt_will_also_accept_peers_that_cannot", "BiglyBT will also accept peers that cannot encrypt."))
        else Text(if (field == BiglyLimit.START)
            tr("bigly_limit_dialog.this_changes_the_default_for_additions_that",
                "This changes the default for additions that use BiglyBT’s start preference. Chunks still requests stopped Add. No " +
                "current job will be started.")
        else tr("bigly_limit_dialog.this_changes_how_biglybt_names_incomplete_files",
            "This changes how BiglyBT names incomplete files for new transfers. Other apps using this client share the default."))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            Button(onClick = { apply(field, target, null) }, modifier = place) {
                Text(tr("bigly_limit_dialog.apply_biglybt_default", "Apply BiglyBT default"))
            }
            TextButton(onClick = { selected = null }, modifier = place) { Text(tr("bigly_limit_dialog.cancel_default_change",
                "Cancel default change")) }
        }
        return
    }
    val range = before.available(field)
    val count = field.parse(text)?.takeIf { it in range && it != before[field] }
    if (review && count != null) {
        Text("${field.label} · ${field.display(before[field])} → ${field.display(count)}")
        if (field == BiglyLimit.RATIO) {
            Text(tr("bigly_limit_dialog.this_changes_biglybts_client_wide_seeding_rule",
                "This changes BiglyBT’s client-wide seeding rule. Zero disables the stop ratio. BiglyBT decides when to stop seeding. " +
                "The change may persist and does not start any jobs."))
        } else if (field.isRate) {
            Text(tr("bigly_limit_dialog.this_changes_the_client_wide_download_cap",
                "This changes the client-wide {field, select, yes {download} other {upload}} cap for every running job. BiglyBT may " +
                "persist it. No Start or other change will be requested.",
                field == BiglyLimit.RATE))
        } else if (field == BiglyLimit.PORT) {
            Text(tr("bigly_limit_dialog.peers_can_reach_this_client_only_if",
                "Peers can reach this client only if its router or firewall forwards the new port. Chunks does not change that. UDP " +
                "and tracker ports are not changed."))
        } else Text(tr("bigly_limit_dialog.all_jobs_are_stopped_this_changes_future",
            "All {rowsCount} jobs are stopped. This changes future admission for the entire client. More active transfers can use " +
            "more bandwidth. BiglyBT may persist the change.",
            before.queue.rows.size))
        var until by remember(field, count) { mutableStateOf<Long?>(null) }
        if (timed && OverallRateClient.field(field) != null) TimedSwitchChoice(until, limit = true) { until = it }
        Button(onClick = { apply(field, count, until) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("bigly_limit_dialog.apply_biglybt_limit",
            "Apply BiglyBT limit")) }
    } else {
        val ratio = field == BiglyLimit.RATIO
        OutlinedTextField(value = text, onValueChange = { raw ->
            val typed = if (ratio) raw.replace(',', '.') else raw
            if (typed.length <= (if (ratio) 7 else range.last.toString().length) &&
                typed.all { it in '0'..'9' || (ratio && it == '.') }) text = typed
        }, singleLine = true, label = { Text(when {
            ratio -> field.label
            field == BiglyLimit.RATE -> tr("bigly_limit_dialog.download_kib_s", "Download KiB/s")
            field == BiglyLimit.UPLOAD -> tr("bigly_limit_dialog.upload_kib_s", "Upload KiB/s")
            field == BiglyLimit.PORT -> tr("common.port", "Port")
            else -> tr("bigly_limit_dialog.biglybt_slots", "BiglyBT slots")
        }) })
        if (ratio) Text(tr("bigly_limit_dialog.enter_0_to_1000_with_up_to",
            "Enter 0 to 1000 with up to two decimals. Zero disables the stop ratio."))
        else if (field == BiglyLimit.PORT) Text(tr("bigly_limit_dialog.choose_to",
            "Choose {rangeFirst} to {rangeLast}.",
            range.first, range.last))
        else if (field.isRate) Text(tr("bigly_limit_dialog.enter_1_to_kib_s_or_0",
            "Enter 1 to {rangeLast} KiB/s or 0 for unlimited.",
            range.last))
        else Text(tr("bigly_limit_dialog.choose_to_downloads_cannot_exceed_overall_activity",
            "Choose {rangeFirst} to {rangeLast}. Downloads cannot exceed overall activity.",
            range.first, range.last))
        Button(onClick = { review = true }, enabled = count != null,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("bigly_limit_dialog.review_biglybt_limit", "Review BiglyBT limit")) }
    }
    TextButton(onClick = { review = false; selected = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("bigly_limit_dialog.cancel_limit_edit",
        "Cancel limit edit")) }
}
