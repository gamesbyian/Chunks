package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/** A new authenticated receipt on every opening. No saved session ID or retained option dictionary. */
@Composable
internal fun Aria2Settings(profile: CombinedReadOnlyProtocolProfile) = key(profile.identityWitness) {
    val comparisonReport = rememberSettingsComparison(profile.identityWitness, "aria2")
    val scope = rememberCoroutineScope()
    val ticket = remember { RemoteCredentialLock.capture() }
    fun current() = RemoteCredentialLock.current(ticket)
    var registration by remember { mutableStateOf<Aria2Rpc.RegistrationRead?>(null) }
    var limits by remember { mutableStateOf<Aria2GlobalLimits?>(null) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var comparison by remember() { mutableStateOf<UnconfirmedSetting<Aria2Limit>?>(null) }
    val context = LocalContext.current
    var reads by remember { mutableIntStateOf(0) }
    val saved by produceState<TimedSwitchTarget?>(null) {
        value = withContext(Dispatchers.IO) { AriaStallClient.saved(context, profile.id) }
    }
    var earlier by remember { mutableStateOf<Aria2PresetChanges>(emptyList()) }
    LaunchedEffect(saved) {
        val key = saved?.presetKey ?: return@LaunchedEffect
        if (earlier.isEmpty()) earlier = withContext(Dispatchers.IO) { Aria2PresetStore(context).read(key) }
    }
    suspend fun load() {
        registration = null
        limits = null
        try {
            withTimeoutOrNull(60_000) {
                if (!current()) return@withTimeoutOrNull
                val read = profile.inspect()
                CombinedReadOnlyProtocolAdmission.accept(profile, read, System.currentTimeMillis())
                val owner = requireNotNull(read.ariaRegistration)
                val observed = owner.limits()
                if (current()) {
                    registration = owner
                    limits = observed
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { /* Only display a fixed message below. */ }
        finally { busy = false }
    }
    LaunchedEffect(Unit) { load() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EnvironmentBadge(profile.label, server = true, environment = profile.environment)
        Text(tr("aria2_settings.aria2_client_limits", "aria2 client limits"), Modifier.semantics { heading() })
        Text(tr("aria2_settings.overall_limits_apply_across_this_daemon_new",
            "Overall limits apply across this daemon. New transfer defaults also affect jobs added outside Chunks. Restarting aria2 " +
            "can restore its startup values. New torrents stop seeding at the seed ratio or seed time, whichever comes first. There " +
            "are no checking limits here."))
        val bound = registration
        val before = limits
        if (!busy && current()) comparison?.let { check ->
            val field = check.field
            val value = before?.takeIf { field in it.available }?.get(field)
            Text(check.describe(field.label, field::display, value),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (busy) Text(tr("aria2_settings.checking_aria2_settings", "Checking aria2 settings…"))
        else if (bound == null || before == null || !current()) Text(tr("aria2_settings.limits_unavailable_refresh_or_reconnect_to_this",
            "Limits unavailable. Refresh or reconnect to this account."))
        else {
            val rows = before.available.map { it.label + " · " + it.display(before[it]) } +
                tr("aria2_settings.active_waiting_or_paused",
                    "Active · {activeCount}   Waiting or paused · {rowsCount}",
                    before.queue.activeCount, before.queue.rows.size)
            CopyableClientSettingValues(before, rows, tr("aria2_settings.copy_aria2_limits", "Copy aria2 limits")) { current() && before === limits && !busy }
            var portableDraft by remember(before) { mutableStateOf<NativeSettingsDraft?>(null) }
            PortableNativeSettingsControls(PortableNativeSettings.Client.ARIA2, before,
                PortableNativeSettings.capture(before),
                comparison = comparisonReport,
                reviewable = { field, value -> PortableNativeSettings.reviewable(before, field, value) },
                onReview = { portableDraft = it }) { current() && before === limits && !busy }
            saved?.let {
                TimedLimitStatus(it, reads) { bytes -> tr("aria2_settings.bytes_s", "{bytes} bytes/s", bytes) }
                PhoneSpeedRuleSection(it, reads) { bytes -> tr("aria2_settings.bytes_s", "{bytes} bytes/s", bytes) }
            }
            Aria2PresetSection(profile.label, before, earlier, enabled = !busy) { changes, reversal ->
                if (!busy && before === limits && current()) {
                    busy = true
                    message = ""
                    scope.launch {
                        // Kept before the first change, so an interrupted run can still go back.
                        if (!reversal) earlier = Aria2ConnectionPreset.earlier(before).also { values ->
                            saved?.let { client -> withContext(Dispatchers.IO) { Aria2PresetStore(context).write(client.presetKey, values) } }
                        }
                        val editor = bound.limitEditor { current() && bound === registration }
                        val run = Aria2ConnectionPreset.run(before, changes) { now, field, value ->
                            withTimeoutOrNull(90_000) { editor.apply(now, field, value) }
                        }
                        if (reversal && run.limits != null) {
                            earlier = emptyList()
                            saved?.let { client -> withContext(Dispatchers.IO) { Aria2PresetStore(context).write(client.presetKey, earlier) } }
                        }
                        reads++
                        limits = if (current()) run.limits else null
                        busy = false
                        message = if (current()) run.message else tr("common.account_changed_reconnect_to_check_the_result",
                            "Account changed. Reconnect to check the result.")
                    }
                }
            }
            Aria2LimitForm(profile.label, before, portableDraft, timed = saved != null) { field, target, until ->
                if (!busy && before === limits && current()) {
                    busy = true
                    message = ""
                    scope.launch {
                        val outcome = withTimeoutOrNull(90_000) {
                            bound.limitEditor { current() && bound === registration }.apply(before, field, target)
                        }
                        comparison = UnconfirmedSetting.after(outcome, field, before[field], target)
                        val verified = (outcome as? SettingEditOutcome.Verified)?.observed
                        val note = saved?.let { client -> OverallRateClient.field(field)?.let { rate ->
                            TimedLimits.recordOverall(context, client, rate, OverallRateClient.rates(before), target,
                                until, verified?.let { OverallRateClient.rates(it) })
                        } }
                        reads++
                        limits = if (current()) verified else null
                        busy = false
                        message = when {
                            !current() -> tr("common.account_changed_reconnect_to_check_the_result",
                                "Account changed. Reconnect to check the result.")
                            verified != null -> tr("aria2_settings.verified_on_aria2",
                                "Verified on aria2 · {fieldLabel} · {fieldDisplay}",
                                field.label, field.display(target))
                            outcome is SettingEditOutcome.Refused -> tr("common.nothing_sent", "Nothing sent. {reason}", outcome.reason)
                            outcome is SettingEditOutcome.ChangedSinceReview -> tr("aria2_settings.settings_or_jobs_changed_or_could_not",
                                "Settings or jobs changed or could not be verified. Nothing sent.")
                            outcome is SettingEditOutcome.Unchanged -> tr("common.already_set_nothing_sent", "Already set. Nothing sent.")
                            else -> tr("aria2_settings.change_unconfirmed_refresh_to_check_the_result",
                                "Change unconfirmed. Refresh to check the result before trying again.")
                        } + note?.let { " $it" }.orEmpty()
                    }
                }
            }
        }
        if (bound != null && !busy && current())
            Aria2DefaultFolder(profile.label, bound) { current() && bound === registration }
        if (bound != null && !busy && current()) ClientPortFromHere(profile.label, bound, { current() && bound === registration }) {
            profile.host?.let { host -> bound.exactListenPort()?.let { RemotePeerSource.listener(host, it, profile.label) } }
        }
        if (bound != null && !busy && current()) io.github.gamesbyian.chunks.snapshots.ListedClientInventory(
            remember(bound) { io.github.gamesbyian.chunks.snapshots.InventoryRoster.of(bound.rpc) }, "aria2") {
            current() && bound === registration
        }
        if (bound != null && !busy && current()) profile.addOnly?.let { add ->
            io.github.gamesbyian.chunks.snapshots.ClientBackupRestore(profile, remember(bound) { add() }) {
                current() && bound === registration
            }
        }
        ClientCannotSection(io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2)
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = {
            busy = true
            message = ""
            scope.launch { load() }
        }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_refresh, tr("aria2_settings.refresh_aria2_limits",
            "Refresh aria2 limits")) }
    }
}

@Composable
internal fun Aria2LimitForm(label: String, before: Aria2GlobalLimits, draft: NativeSettingsDraft? = null,
    timed: Boolean = false, submit: (Aria2Limit, Long, Long?) -> Unit) {
    val proposed = draft?.takeIf { PortableNativeSettings.reviewable(before, it.key, it.value) }
    var editing by remember(before, draft) {
        mutableStateOf(proposed?.let { candidate -> before.available.singleOrNull { it.key == candidate.key } })
    }
    // Portable reports carry native units; the ratio field shows its decimal text.
    var input by remember(before, draft) { mutableStateOf(proposed?.let { saved ->
        if (saved.key == Aria2Limit.SEED_RATIO.key) Aria2Limit.SEED_RATIO.wire(saved.value) else saved.value.toString() }.orEmpty()) }
    var reviewing by remember(before, draft) { mutableStateOf(proposed != null) }
    val field = editing
    if (field == null) {
        if (!before.idle) Text(tr("aria2_settings.pause_all_active_and_waiting_jobs_to",
            "Pause all active and waiting jobs to change concurrency or the open file limit."))
        fun edit(choice: Aria2Limit) {
            reviewing = choice.isSwitch
            input = if (choice.isSwitch) (1L - before[choice]).toString() else ""
            editing = choice
        }
        val readings = remember(before) { mapOf(PortableNativeSettings.Client.ARIA2 to PortableNativeSettings.capture(before)) }
        NativeSettingSearchField(readings, { true }) { match ->
            before.available.singleOrNull { it.key == match.key && (!it.requiresIdle || before.idle) }?.let(::edit)
        }
        before.available.forEach { choice ->
            OutlinedButton(onClick = { edit(choice) }, modifier = Modifier.heightIn(min = 48.dp),
                enabled = !choice.requiresIdle || before.idle) { Text(tr("aria2_settings.change", "Change {choiceLabel}", choice.label)) }
        }
    } else {
        val target = (if (field == Aria2Limit.SEED_RATIO) Aria2Limit.SEED_RATIO.parse(input) else input.toLongOrNull())
            ?.takeIf { it in field.range && it != before[field] }
        if (reviewing && target != null) {
            Text(tr("aria2_settings.on",
                "{fieldLabel} on {label} · {fieldDisplay} → {fieldDisplay2}",
                field.label, label, field.display(before[field]), field.display(target)))
            if (field == Aria2Limit.CONCURRENT)
                Text(tr("aria2_settings.all_queued_jobs_are_paused_this_affects",
                    "All {rowsCount} queued jobs are paused. This affects future admissions. No Start request will be sent.",
                    before.queue.rows.size))
            else if (field == Aria2Limit.OPEN_FILES)
                Text(tr("aria2_settings.this_shared_limit_affects_multi_file_bittorrent",
                    "This shared limit affects multi-file BitTorrent and Metalink jobs. A high limit may exhaust system resources."))
            else if (field.forNewJobs) {
                Text(tr("aria2_settings.this_changes_the_default_for_future_additions",
                    "This changes the default for future additions only. Existing jobs keep their settings. Individual overrides and " +
                    "overall caps still apply."))
                if (field == Aria2Limit.STOP_TIMEOUT && target > 0)
                    Text(tr("aria2_settings.if_a_new_torrent_stays_at_zero",
                        "If a new torrent stays at zero download speed this long, aria2 can end it with an error. This is not a " +
                        "resumable pause."))
                if (field == Aria2Limit.KEEP_ALIVE)
                    Text(tr("aria2_settings.keep_alive_lets_aria2_use_the_same",
                        "Keep-alive lets aria2 use the same HTTP connection for more than one request."))
                if (field == Aria2Limit.FTP_REUSE)
                    Text(tr("aria2_settings.connection_reuse_lets_aria2_keep_the_ftp",
                        "Connection reuse lets aria2 keep the FTP control connection between requests."))
                if (field == Aria2Limit.PEER_SPEED)
                    Text(tr("aria2_settings.below_this_download_speed_aria2_may_temporarily",
                        "Below this download speed aria2 may temporarily seek more peers. This is not a rate cap."))
                if (field == Aria2Limit.LOW_SPEED && target > 0)
                    Text(tr("aria2_settings.aria2_can_close_slow_web_seed_connections",
                        "aria2 can close slow web seed connections at or below this speed. This threshold does not apply to peer " +
                        "connections."))
                if (field == Aria2Limit.NOT_FOUND && target > 0)
                    Text(tr("aria2_settings.missing_file_responses_before_receiving_any_bytes",
                        "Missing file responses before receiving any bytes can fail a whole torrent with web seeds as well as HTTP or " +
                        "FTP downloads. The attempt limit still applies."))
                Aria2ChoiceExplanation(field, target)
                if (field == Aria2Limit.MIN_SPLIT)
                    Text(tr("aria2_settings.aria2_needs_at_least_bytes_in_a",
                        "aria2 needs at least {value} bytes in a range to split it.",
                        2 * target))
                if (field == Aria2Limit.RETRY && target > 0) Text(tr("aria2_settings.aria2_will_also_retry_http_503_responses",
                    "aria2 will also retry HTTP 503 responses."))
                if (field == Aria2Limit.SEED_RATIO) Text(if (target == 0L) tr("aria2_settings.new_torrents_seed_until_the_seed_time",
                    "New torrents seed until the seed time, if one is set, or until removed.") else tr("aria2_settings.new_torrents_stop_seeding_at_this_share",
                        "New torrents stop seeding at this share ratio or the seed time, whichever comes first."))
                if (field == Aria2Limit.SEED_TIME) Text(if (target == 0L) tr("aria2_settings.new_torrents_stop_after_completion_without_seeding",
                    "New torrents stop after completion without seeding.")
                    else tr("aria2_settings.new_torrents_stop_seeding_after_this_time",
                        "New torrents stop seeding after this time or at the seed ratio, whichever comes first."))
            }
            else Text(tr("aria2_settings.the_new_rate_applies_immediately_across_the",
                "The new rate applies immediately across the whole daemon."))
            if (before[field] !in field.range)
                Text(tr("aria2_settings.the_current_value_exceeds_the_range_chunks",
                    "The current value exceeds the range Chunks can restore. You would need to restore it in aria2."))
            var until by remember(field, target) { mutableStateOf<Long?>(null) }
            if (timed && OverallRateClient.field(field) != null && before[field] in field.range)
                TimedSwitchChoice(until, limit = true) { until = it }
            Button(onClick = { submit(field, target, until) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("aria2_settings.apply_aria2_limit",
                "Apply aria2 limit")) }
        } else if (field.choices != null) {
            Aria2Choices(field, before[field]) { input = it.toString(); reviewing = true }
        } else {
            OutlinedTextField(input, { typed ->
                    val text = if (field == Aria2Limit.SEED_RATIO) typed.replace(',', '.') else typed
                    if (text.length <= 10 && text.all { c -> c in '0'..'9' ||
                        (field == Aria2Limit.SEED_RATIO && c == '.') }) input = text },
                label = { Text(field.label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = if (field == Aria2Limit.SEED_RATIO) KeyboardType.Decimal else KeyboardType.Number))
            Text(when (field) {
                Aria2Limit.STOP_TIMEOUT -> tr("aria2_settings.enter_1_to_604_800_seconds_or", "Enter 1 to 604,800 seconds or 0 to disable.")
                Aria2Limit.TRACKER_INTERVAL -> tr("aria2_settings.enter_1_to_86_400_seconds_or",
                    "Enter 1 to 86,400 seconds or 0 to follow the tracker.")
                Aria2Limit.CONCURRENT -> tr("aria2_settings.enter_1_to_10_000_downloads", "Enter 1 to 10,000 downloads.")
                Aria2Limit.OPEN_FILES -> tr("aria2_settings.enter_1_to_1_024_open_files", "Enter 1 to 1,024 open files for the daemon.")
                Aria2Limit.LOW_SPEED -> tr("common.enter_0_to_2_147_483_647",
                    "Enter 0 to 2,147,483,647 bytes/s. Zero disables this threshold.")
                Aria2Limit.NOT_FOUND -> tr("common.enter_1_to_1_000_missing_file",
                    "Enter 1 to 1,000 missing file responses or 0 to disable.")
                Aria2Limit.MIN_SPLIT -> tr("aria2_settings.enter_1_048_576_to_1_073",
                    "Enter 1,048,576 to 1,073,741,824 bytes (1 to 1,024 MiB).")
                Aria2Limit.SEED_RATIO -> tr("aria2_settings.enter_a_ratio_from_0_to_1000",
                    "Enter a ratio from 0 to 1000 with up to two decimals. 0 seeds regardless of ratio.")
                Aria2Limit.SEED_TIME -> tr("aria2_settings.enter_0_to_525_600_minutes_0",
                    "Enter 0 to 525,600 minutes. 0 stops new torrents after completion.")
                Aria2Limit.PEERS -> tr("aria2_settings.enter_1_to_10_000_peers_or", "Enter 1 to 10,000 peers or 0 for unlimited.")
                Aria2Limit.SPLIT -> tr("aria2_settings.enter_1_to_16_connections_host_and",
                    "Enter 1 to 16 connections. Host and file size limits still apply.")
                Aria2Limit.TRIES -> tr("aria2_settings.enter_1_to_1_000_attempts_or",
                    "Enter 1 to 1,000 attempts or 0 for unlimited retries.")
                Aria2Limit.RETRY -> tr("aria2_settings.enter_0_to_600_seconds_zero_means", "Enter 0 to 600 seconds. Zero means no delay.")
                Aria2Limit.HOST -> tr("aria2_settings.enter_1_to_16_connections_per_http",
                    "Enter 1 to 16 connections per HTTP or FTP host for each download.")
                Aria2Limit.PEER_SPEED -> tr("common.enter_0_to_2_147_483_647",
                    "Enter 0 to 2,147,483,647 bytes/s. Zero disables this threshold.")
                Aria2Limit.TRACKER_CONNECT, Aria2Limit.TRACKER_TIMEOUT,
                Aria2Limit.CONNECT, Aria2Limit.TIMEOUT -> tr("common.enter_1_to_600_seconds", "Enter 1 to 600 seconds.")
                else -> tr("aria2_settings.enter_1_to_2_147_483_647", "Enter 1 to 2,147,483,647 bytes/s or 0 for unlimited.")
            })
            Button(onClick = { reviewing = true }, enabled = target != null, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("aria2_settings.review_aria2_limit", "Review aria2 limit"))
            }
        }
        TextButton(onClick = { editing = null; reviewing = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
            "Cancel")) }
    }
}

@Composable
internal fun Aria2RangeExplanation() {
    Text(tr("aria2_settings.this_controls_http_and_ftp_ranges_including",
        "This controls HTTP and FTP ranges, including HTTP web seeds. Peer requests are separate. Default reduces new connections. " +
        "Earlier ranges first favours the start of the file. Geometric spacing starts near the beginning and increases the gaps. The " +
        "server must support ranges. Parallel requests may finish out of order."))
}

/** What a named or switched torrent default does, once [target] is chosen (null while choosing). */
@Composable
private fun Aria2ChoiceExplanation(field: Aria2Limit, target: Long?) {
    when (field) {
        Aria2Limit.SELECTOR -> Aria2RangeExplanation()
        Aria2Limit.REQUIRE_ENCRYPTION -> Text(if (target == 1L) tr("aria2_settings.new_torrents_refuse_peers_that_cannot_encrypt",
            "New torrents refuse peers that cannot encrypt the handshake. Fewer peers may connect.")
            else tr("aria2_settings.new_torrents_also_take_peers_that_do", "New torrents also take peers that do not encrypt."))
        Aria2Limit.ENCRYPTION_LEVEL -> Text(tr("aria2_settings.handshake_only_leaves_the_rest_of_a",
            "Handshake only leaves the rest of a connection as the peers agree. All peer traffic encrypts it with ARC4, and has full " +
            "effect together with {requireENCRYPTIONLabel}.",
            Aria2Limit.REQUIRE_ENCRYPTION.label.lowercase()))
        Aria2Limit.PEER_EXCHANGE -> Text(tr("aria2_settings.peers_tell_each_other_about_more_peers",
            "Peers tell each other about more peers. Private torrents never use it."))
        Aria2Limit.LOCAL_DISCOVERY -> Text(tr("aria2_settings.aria2_looks_for_peers_on_its_own",
            "aria2 looks for peers on its own local network. Private torrents never use it."))
        Aria2Limit.PIECE_PRIORITY -> Text(tr("aria2_settings.aria2_asks_for_the_first_or_last",
            "aria2 asks for the first or last 1 MiB of each file first, which lets some players open a file early. It does not " +
            "download the rest in order."))
        Aria2Limit.TRACKER_INTERVAL -> if (target != 0L) Text(tr("aria2_settings.aria2_then_ignores_the_interval_that_trackers",
            "aria2 then ignores the interval that trackers ask for. Some trackers refuse requests that come too often."))
        Aria2Limit.ALLOCATION -> Text(tr("aria2_settings.reserving_space_first_avoids_a_full_disk",
            "Reserving space first avoids a full disk part way and a scattered file. Writing zeros can take long for large files. " +
            "Reserving by the file system needs ext4, btrfs, XFS or NTFS, and otherwise blocks aria2 until it is done."))
        else -> Unit
    }
}

@Composable
private fun Aria2Choices(field: Aria2Limit, current: Long, choose: (Long) -> Unit) {
    if (field == Aria2Limit.SELECTOR) return Aria2RangeChoices(current, choose)
    Aria2ChoiceExplanation(field, null)
    for (value in field.range) {
        OutlinedButton(onClick = { choose(value) }, enabled = value != current,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(field.display(value)) }
    }
}

@Composable
internal fun Aria2RangeChoices(current: Long, choose: (Long) -> Unit) {
    Aria2RangeExplanation()
    val field = Aria2Limit.SELECTOR
    for (value in field.range) {
        OutlinedButton(onClick = { choose(value) }, enabled = value != current,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(field.display(value)) }
    }
}

private val TimedSwitchTarget.presetKey get() = "$profileId:$binding"
