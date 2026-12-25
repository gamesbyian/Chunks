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
    ReviewableAlertDialog(onDismissRequest = close, title = { Text("BiglyBT client settings") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(notice)
            Text("These settings affect this entire client. XMWebUI has no independent seeding or checking limit here.")
            if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            val before = limits
            if (!busy && current()) comparison?.let { check ->
                val field = check.field
                val value = before?.takeIf { field in it.reported }?.get(field)
                Text(check.describe(field.label, field::display, value),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            when {
                busy -> Text("Checking BiglyBT settings…")
                before == null || !current() -> Text("Refresh or reconnect before making another change.")
                else -> {
                    val rows = before.reported.map { field -> field.label + " · " + field.display(before[field]) } +
                        listOfNotNull("Queue size · ${before.queue.rows.size}", before.queue.seedCount?.let {
                            "Separate queues · ${before.queue.rows.size - it} downloads · $it seeds"
                        }, before.folder?.let { "Default folder · $it" }, before.peersGlobal?.let { "Reported global peer limit · $it (read-only)" },
                        before.peersPerTransfer?.let { "Reported peers per transfer · $it (read-only)" }) + before.readOnlyDetails
                    CopyableClientSettingValues(before, rows, "Copy BiglyBT limits") {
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
                                    message = biglyOutcome(result, "Default folder · $chosen")
                                }
                                busy = false
                            }
                        }
                    }
                    saved?.let { client ->
                        TimedLimitStatus(client, reads) { bytes -> "${bytes / 1024} KiB/s" }
                        // Without both rates BiglyBT does not say what to put back.
                        if (OverallRateClient.rates(before) != null)
                            PhoneSpeedRuleSection(client, reads) { bytes -> "${bytes / 1024} KiB/s" }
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
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh BiglyBT settings") }
        }
    }, confirmButton = {
        OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to inventory") }
    })
}

private fun biglyOutcome(result: SettingEditOutcome<BiglyBtLimits>?, change: String) = when (result) {
    is SettingEditOutcome.Verified -> "Verified on BiglyBT · $change"
    is SettingEditOutcome.Unchanged -> "Already set. Nothing sent."
    is SettingEditOutcome.Refused, is SettingEditOutcome.ChangedSinceReview ->
        "No change sent. Review the latest settings and jobs."
    else -> "Change unconfirmed. Refresh before another edit. No automatic retry."
}

@Composable
internal fun BiglyDefaultFolderForm(owner: Any, shown: String, apply: (String) -> Unit) {
    var draft by remember(owner) { mutableStateOf<String?>(null) }
    var review by remember(owner) { mutableStateOf(false) }
    val typed = draft
    val button = Modifier.heightIn(min = 48.dp)
    if (typed == null) {
        OutlinedButton(onClick = { draft = shown }, modifier = button) { Text("Change Default folder") }
        return
    }
    val valid = BiglyBtRpc.validFolder(typed) && typed != shown
    if (review && valid) {
        Text("Default folder · $shown → $typed")
        Text("Other apps adding to this client use this folder. Unfinished files go there too. Current jobs are not moved. " +
            "Chunks does not check that the folder exists or can be written.")
        Button(onClick = { apply(typed) }, modifier = button) { Text("Apply BiglyBT folder") }
    } else {
        OutlinedTextField(value = typed, onValueChange = { draft = it.take(1024) }, singleLine = true,
            label = { Text("Default folder on BiglyBT") }, isError = !BiglyBtRpc.validFolder(typed))
        Button(onClick = { review = true }, enabled = valid, modifier = button) { Text("Review BiglyBT folder") }
    }
    TextButton(onClick = { review = false; draft = null }, modifier = button) { Text("Cancel folder change") }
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
            Text("Slots and the stop ratio can change only while every job is stopped and identified. Slot changes also " +
                "require positive limits with downloads within the total.")
        }
        val editable = before.reported.filter { !before.available(it).isEmpty() }
        fun edit(it: BiglyLimit) { selected = it; text = it.input(before[it]); review = false }
        val readings = remember(before) { mapOf(PortableNativeSettings.Client.BIGLYBT to PortableNativeSettings.capture(before)) }
        NativeSettingSearchField(readings, { true }) { match -> editable.singleOrNull { it.key == match.key }?.let(::edit) }
        editable.forEach {
            OutlinedButton(onClick = { edit(it) },
                modifier = Modifier.heightIn(min = 48.dp)) { Text("Change ${it.label}") }
        }
        return
    }
    if (field.isSwitch) {
        val target = 1L - before[field]
        Text("${field.label} · ${field.display(before[field])} → ${field.display(target)}")
        if (field == BiglyLimit.ENCRYPTION) Text(if (target == 1L)
            "Peers that cannot encrypt will be refused, which can leave transfers with fewer or no peers."
        else "BiglyBT will also accept peers that cannot encrypt.")
        else Text(if (field == BiglyLimit.START)
            "This changes the default for additions that use BiglyBT’s start preference. Chunks still requests stopped Add. No current job will be started."
        else "This changes how BiglyBT names incomplete files for new transfers. Other apps using this client share the default.")
        Button(onClick = { apply(field, target, null) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Apply BiglyBT default")
        }
        TextButton(onClick = { selected = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel default change") }
        return
    }
    val range = before.available(field)
    val count = field.parse(text)?.takeIf { it in range && it != before[field] }
    if (review && count != null) {
        Text("${field.label} · ${field.display(before[field])} → ${field.display(count)}")
        if (field == BiglyLimit.RATIO) {
            Text("This changes BiglyBT’s client-wide seeding rule. Zero disables the stop ratio. " +
                "BiglyBT decides when to stop seeding. The change may persist and does not start any jobs.")
        } else if (field.isRate) {
            Text("This changes the client-wide " + (if (field == BiglyLimit.RATE) "download" else "upload") +
                " cap for every running job. BiglyBT may persist it. No Start or other change will be requested.")
        } else if (field == BiglyLimit.PORT) {
            Text("Peers can reach this client only if its router or firewall forwards the new port. " +
                "Chunks does not change that. UDP and tracker ports are not changed.")
        } else Text("All ${before.queue.rows.size} jobs are stopped. This changes future admission for the entire client. " +
            "More active transfers can use more bandwidth. BiglyBT may persist the change.")
        var until by remember(field, count) { mutableStateOf<Long?>(null) }
        if (timed && OverallRateClient.field(field) != null) TimedSwitchChoice(until, limit = true) { until = it }
        Button(onClick = { apply(field, count, until) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Apply BiglyBT limit") }
    } else {
        val ratio = field == BiglyLimit.RATIO
        OutlinedTextField(value = text, onValueChange = { raw ->
            val typed = if (ratio) raw.replace(',', '.') else raw
            if (typed.length <= (if (ratio) 7 else range.last.toString().length) &&
                typed.all { it in '0'..'9' || (ratio && it == '.') }) text = typed
        }, singleLine = true, label = { Text(when {
            ratio -> field.label
            field == BiglyLimit.RATE -> "Download KiB/s"
            field == BiglyLimit.UPLOAD -> "Upload KiB/s"
            field == BiglyLimit.PORT -> "Port"
            else -> "BiglyBT slots"
        }) })
        if (ratio) Text("Enter 0 to 1000 with up to two decimals. Zero disables the stop ratio.")
        else if (field == BiglyLimit.PORT) Text("Choose ${range.first} to ${range.last}.")
        else if (field.isRate) Text("Enter 1 to ${range.last} KiB/s or 0 for unlimited.")
        else Text("Choose ${range.first} to ${range.last}. Downloads cannot exceed overall activity.")
        Button(onClick = { review = true }, enabled = count != null,
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Review BiglyBT limit") }
    }
    TextButton(onClick = { review = false; selected = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel limit edit") }
}
