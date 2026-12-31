package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.CompletionHandoff
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private class MonitorRow(val id: String, val label: String, val binding: String?, val entry: RemoteBackgroundMonitor.Entry?,
                         val automatable: Boolean = false, val handsOff: Boolean = false, val traffic: Boolean = false,
                         val overhead: Boolean = false,
                         /** An older background consent for this kind of client did not name feed intake. */
                         val feedsAskedLater: Boolean = false, val routes: Boolean = true,
                         /** Its traffic is counted for each job. */
                         val perJob: Boolean = false) {
    /** Saved job copies (O153) reach every client that is a Smart Routing destination. */
    val copiesLater get() = automatable && routes
}

private class MonitorView(val rows: List<MonitorRow>, val readable: Boolean, val notificationsAllowed: Boolean)

/**
 * O097: consent and status for background monitoring of one saved client. Without [client] it shows only what no saved
 * client's settings can: choices that cannot be read, and monitoring left on for a client that is no longer listed.
 */
@Composable
internal fun RemoteBackgroundMonitorSection(client: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var view by remember { mutableStateOf<MonitorView?>(null) }
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { refresh++ }
    var confirming by remember { mutableStateOf<MonitorRow?>(null) }
    var automating by remember { mutableStateOf<MonitorRow?>(null) }
    var notice by remember { mutableStateOf("") }
    LaunchedEffect(refresh, client) {
        view = withContext(Dispatchers.IO) {
            val entries = RemoteBackgroundMonitor.Store(context).entriesOrNull()
            // Keep the schedule in step with the saved choices, including after an app update.
            RemoteBackgroundMonitor.sync(context)
            val saved = try {
                RemoteBackgroundMonitor.savedClients(context).filter(RemoteBackgroundMonitor::eligible).map { p ->
                    MonitorRow(p.id, p.label, CompletionHandoff.clientBinding(p), entries?.firstOrNull { it.profileId == p.id },
                        RemoteBackgroundMonitor.takesFeeds(p), RemoteBackgroundMonitor.handsOff(p),
                        RemoteBackgroundMonitor.tracksTraffic(p),
                        p.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.RTORRENT,
                        RemoteBackgroundMonitor.takesFeeds(p) && !RemoteBackgroundMonitor.automatable(p),
                        p.backend != io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT,
                        perJob = p.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2)
                }
            } catch (_: Exception) { null }
            // Monitoring left on for a client that is no longer listed stays visible so it can be turned off.
            val orphans = entries.orEmpty().filter { e -> saved != null && saved.none { it.id == e.profileId } }
                .map { MonitorRow(it.profileId, tr("remote_background_monitor_section.client_no_longer_available",
                    "Client no longer available"), null, it) }
            MonitorView(if (client == null) orphans else saved.orEmpty().filter { it.id == client }, entries != null, RemoteBackgroundMonitor.notificationsAllowed(context))
        }
    }
    fun set(row: MonitorRow, on: Boolean) {
        scope.launch {
            notice = withContext(Dispatchers.IO) {
                val store = RemoteBackgroundMonitor.Store(context)
                if (!on) RemoteBackgroundMonitor.clearUnreachable(context, row.id)
                when {
                    !store.set(row.id, if (on) row.binding else null) -> tr("remote_background_monitor_section.could_not_save_the_background_monitoring_choice",
                        "Could not save the background monitoring choice.")
                    RemoteBackgroundMonitor.sync(context) -> ""
                    // Android refused the schedule: keep the switch truthful.
                    on -> { store.set(row.id, null); tr("remote_background_monitor_section.android_did_not_accept_the_background_check",
                        "Android did not accept the background check, so monitoring stays off.") }
                    else -> tr("remote_background_monitor_section.monitoring_is_off_but_android_has_not",
                        "Monitoring is off, but Android has not cancelled the check yet. It reads nothing for this client.")
                }
            }
            refresh++
        }
    }
    fun setAutomation(row: MonitorRow, on: Boolean) {
        scope.launch {
            notice = if (withContext(Dispatchers.IO) { RemoteBackgroundMonitor.Store(context).setAutomation(row.id, on) }) ""
                else tr("remote_background_monitor_section.could_not_save_the_background_automation_choice",
                    "Could not save the background automation choice.")
            refresh++
        }
    }
    fun setPhone(row: MonitorRow, unmetered: Boolean, charging: Boolean) {
        scope.launch {
            notice = if (withContext(Dispatchers.IO) { RemoteBackgroundMonitor.Store(context).setPhone(row.id, unmetered, charging) }) ""
                else tr("remote_background_monitor_section.could_not_save_the_device_conditions", "Could not save the device conditions.")
            refresh++
        }
    }
    fun setAlerts(row: MonitorRow, alerts: RemoteBackgroundMonitor.Alerts) {
        scope.launch {
            notice = if (withContext(Dispatchers.IO) {
                RemoteBackgroundMonitor.Store(context).setAlerts(row.id, alerts).also {
                    if (it && !alerts.unreachable) RemoteBackgroundMonitor.clearUnreachable(context, row.id)
                }
            }) "" else tr("remote_background_monitor_section.could_not_save_the_notification_choice",
                "Could not save the notification choice.")
            refresh++
        }
    }
    fun setTraffic(row: MonitorRow, on: Boolean) {
        scope.launch {
            notice = if (withContext(Dispatchers.IO) { RemoteBackgroundMonitor.Store(context).setTraffic(row.id, on) }) ""
                else tr("remote_background_monitor_section.could_not_save_the_traffic_history_choice",
                    "Could not save the traffic history choice.")
            refresh++
        }
    }
    fun enable(row: MonitorRow) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        set(row, true)
    }
    val current = view ?: return
    if (current.rows.isEmpty() && current.readable) {
        if (client != null) Text(tr("remote_background_monitor_section.sign_in_to_this_client_once_to",
            "Sign in to this client once to allow background checks."), style = MaterialTheme.typography.bodySmall)
        return
    }
    var about by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (client == null) Text(tr("common.background_checks", "Background checks"), style = MaterialTheme.typography.titleSmall)
        else AboutToggle(tr("remote_background_monitor_section.background_checks", "background checks"), about) { about = !about }
        if (about) Text(tr("remote_background_monitor_section.off_by_default_android_checks_a_chosen",
            "Off by default. Android checks a chosen client about every 30 minutes when a network is available, and may delay or skip " +
            "checks to save battery. A check only reads the transfer list and notifies you of finished transfers, and of new errors " +
            "where the client lists them. It never changes a transfer unless you also allow automatic intake and handoffs for that " +
            "client in the background."), style = MaterialTheme.typography.bodySmall)
        if (!current.readable) {
            Text(tr("remote_background_monitor_section.chunks_cannot_read_its_background_monitoring_choices",
                "Chunks cannot read its background monitoring choices, so no client is checked."),
                color = MaterialTheme.colorScheme.error)
            TextButton(onClick = {
                scope.launch {
                    notice = if (withContext(Dispatchers.IO) { RemoteBackgroundMonitor.Store(context).reset() &&
                            RemoteBackgroundMonitor.sync(context) }) "" else tr("remote_background_monitor_section.could_not_reset_background_monitoring",
                                "Could not reset background monitoring.")
                    refresh++
                }
            }) { Text(tr("remote_background_monitor_section.turn_background_monitoring_off_for_all_clients",
                "Turn background monitoring off for all clients")) }
        }
        if (current.rows.any { it.entry != null } && !current.notificationsAllowed)
            Text(tr("remote_background_monitor_section.notifications_are_off_for_chunks_so_background",
                "Notifications are off for Chunks, so background results show only here."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
        current.rows.forEach { row ->
            val on = row.entry != null
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(on, enabled = on || row.binding != null && current.readable, role = Role.Switch) {
                    if (it) confirming = row else set(row, false)
                },
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (client == null) row.label else tr("remote_background_monitor_section.check_this_client_about_every_30_minutes",
                    "Check this client about every 30 minutes"), Modifier.weight(1f))
                ChunksSwitch(identity = "background-client", checked = on, onCheckedChange = null)
            }
            row.entry?.let { entry ->
                val status = when {
                    entry.problem != null -> entry.problem
                    entry.lastSuccessMillis > 0 -> tr("remote_background_monitor_section.last_background_check",
                        "Last background check {formatFormat}: {summary}",
                        format.format(Date(entry.lastSuccessMillis)), entry.summary)
                    else -> tr("remote_background_monitor_section.no_background_check_yet", "No background check yet.")
                }
                Text(status, style = MaterialTheme.typography.bodySmall,
                    color = if (entry.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (entry.problem != null && entry.lastSuccessMillis > 0)
                    Text(tr("remote_background_monitor_section.last_successful_check",
                        "Last successful check {formatFormat}: {summary}",
                        format.format(Date(entry.lastSuccessMillis)), entry.summary),
                        style = MaterialTheme.typography.bodySmall)
                if (row.binding != null) MonitorAlerts(entry.alerts, !row.overhead, current.readable) { setAlerts(row, it) }
                if (row.binding != null && row.handsOff) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(entry.automation, enabled = current.readable, role = Role.Switch) {
                        if (it) automating = row else setAutomation(row, false)
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Text(if (row.automatable && (!entry.automation || entry.feeds || !row.feedsAskedLater))
                            tr("remote_background_monitor_section.also_run_automatic_intake_and_handoffs_in",
                                "Also run automatic intake and handoffs in the background")
                        else if (row.automatable) tr("remote_background_monitor_section.also_run_completion_handoffs_in_the_background",
                            "Also run completion handoffs in the background. To include automatic intake, turn this off and on again")
                        else tr("remote_background_monitor_section.also_run_completion_handoffs_in_the_background_2",
                            "Also run completion handoffs in the background"), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium)
                    ChunksSwitch(identity = "background-automation", checked = entry.automation, onCheckedChange = null)
                }
                if (row.binding != null && row.handsOff && entry.automation)
                    MonitorPhoneConditions(entry, current.readable) { unmetered, charging -> setPhone(row, unmetered, charging) }
                if (row.binding != null && row.traffic) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(entry.traffic, enabled = current.readable, role = Role.Switch) { setTraffic(row, it) },
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("remote_background_monitor_section.keep_a_traffic_history_from_these_checks",
                            "Keep a traffic history from these checks"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        ChunksSwitch(identity = "background-traffic", checked = entry.traffic, onCheckedChange = null)
                    }
                    if (entry.traffic) RemoteTrafficSummary(row.id, row.binding, entry.lastAttemptMillis, row.overhead, row.perJob)
                }
            }
        }
        if (notice.isNotEmpty()) Text(notice, color = MaterialTheme.colorScheme.error)
    }
    automating?.let { row ->
        ReviewableAlertDialog(onDismissRequest = { automating = null },
            title = { Text(tr("remote_background_monitor_section.run_automation_for_in_the_background",
                "Run automation for {rowLabel} in the background?",
                row.label)) },
            text = { Text(tr("remote_background_monitor_section.started_again_or_announced_there_if_you",
                "{detail}started again or announced there if you allowed that for it. Each still needs its own rule and consents, " +
                "sends each item at most once and never resends an unconfirmed one. A transfer lock, a changed login or turning this " +
                "off stops it.",
                (if (row.automatable) tr("remote_background_monitor_section.during_background_checks_feed_intake_rules_for",
                "During background checks, feed intake rules for this client can add transfers, and completion handoff rules can " +
                "contact Sonarr, Radarr or a webhook, without Chunks being open. ")
                else tr("remote_background_monitor_section.during_background_checks_completion_handoff_rules_for",
                    "During background checks, completion handoff rules for this client can contact Sonarr, Radarr or a webhook, " +
                    "without Chunks being open. ")) +
                (if (row.copiesLater) tr("remote_background_monitor_section.a_job_copy_you_allowed_for_a",
                    "A job copy you allowed for a magnet can also be added to it, stopped. ") else "") +
                (if (row.copiesLater) tr("remote_background_monitor_section.automatic_copies_to_a_folder_here_also",
                    "Automatic copies to a folder here also run if their rule allows it. ") else "") + tr("remote_background_monitor_section.a_download_you_watch_for_stalls_can",
                    "A download you watch for stalls can also be stopped, "))) },
            confirmButton = { TextButton(onClick = { automating = null; setAutomation(row, true) }) { Text(tr("common.allow", "Allow")) } },
            dismissButton = { TextButton(onClick = { automating = null }) { Text(tr("common.cancel", "Cancel")) } })
    }
    confirming?.let { row ->
        ReviewableAlertDialog(onDismissRequest = { confirming = null },
            title = { Text(tr("remote_background_monitor_section.monitor_in_the_background",
                "Monitor {rowLabel} in the background?",
                row.label)) },
            text = { Text(tr("remote_background_monitor_section.chunks_will_sign_in_to_this_client",
                "Chunks will sign in to this client with its saved login from the background and read its transfer list, using " +
                "network data. Nothing is changed. Notifications show counts only, not names. Turning this off stops the checks.")) },
            confirmButton = { TextButton(onClick = { confirming = null; enable(row) }) { Text(tr("remote_background_monitor_section.monitor",
                "Monitor")) } },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(tr("common.cancel", "Cancel")) } })
    }
}

/** O165: which results of one client's checks notify. */
@Composable
private fun MonitorAlerts(alerts: RemoteBackgroundMonitor.Alerts, listsErrors: Boolean, enabled: Boolean,
                          save: (RemoteBackgroundMonitor.Alerts) -> Unit) {
    Column {
        listOfNotNull(
            Triple(tr("remote_background_monitor_section.notify_when_transfers_finish", "Notify when transfers finish"), alerts.finished) { on: Boolean -> save(alerts.copy(finished = on)) },
            // rTorrent does not list errors.
            if (listsErrors) Triple(tr("remote_background_monitor_section.notify_about_new_errors", "Notify about new errors"), alerts.errors) { on: Boolean -> save(alerts.copy(errors = on)) } else null,
            Triple(tr("remote_background_monitor_section.notify_when_it_cannot_be_reached_twice",
                "Notify when it cannot be reached twice in a row"), alerts.unreachable) { on: Boolean -> save(alerts.copy(unreachable = on)) }
        ).forEach { (label, on, change) ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = change),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                ChunksSwitch(identity = label, checked = on, onCheckedChange = null)
            }
        }
    }
}

/** O040: explicit phone conditions for one client's background automation. */
@Composable
private fun MonitorPhoneConditions(entry: RemoteBackgroundMonitor.Entry, enabled: Boolean, save: (Boolean, Boolean) -> Unit) {
    Column {
        listOf(
            Triple(tr("remote_background_monitor_section.only_while_this_device_is_on_an",
                "Only while this device is on an unmetered network"), entry.phoneUnmetered) { on: Boolean -> save(on, entry.phoneCharging) },
            Triple(tr("remote_background_monitor_section.only_while_this_device_is_charging", "Only while this device is charging"), entry.phoneCharging) { on: Boolean -> save(entry.phoneUnmetered, on) }
        ).forEach { (label, on, change) ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = change),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                ChunksSwitch(identity = label, checked = on, onCheckedChange = null)
            }
        }
        if (entry.phone.enabled) Text(tr("remote_background_monitor_section.this_depends_on_this_device_and_on",
            "This depends on this device and on Android running the check. The client's own transfers continue either " +
            "way.{waitingFor}",
            (entry.waitingFor?.let { tr("remote_background_monitor_section.at_the_last_check_automation_waited_for",
                " At the last check, automation waited for {value}.",
                it) } ?: "")),
            style = MaterialTheme.typography.bodySmall)
    }
}

/** O080: this client's own counters over the last day and week, with what the checks could not cover. */
@Composable
private fun RemoteTrafficSummary(profileId: String, binding: String, checkedAt: Long, overhead: Boolean, perJob: Boolean) {
    val context = LocalContext.current
    var lines by remember(profileId, binding) { mutableStateOf<List<Pair<String, RemoteTrafficHistory.Report>>?>(null) }
    LaunchedEffect(profileId, binding, checkedAt) {
        lines = withContext(Dispatchers.IO) {
            val samples = RemoteTrafficHistory.Store(context).samples(profileId, binding)
            val now = System.currentTimeMillis()
            val day = 24L * 60 * 60_000
            val reports = RemoteTrafficHistory.reports(samples, now, listOf(day, 7 * day))
            listOf("Last 24 hours", "Last 7 days").zip(reports) { label, report ->
                RemoteTrafficHistory.describe(label, report) to report
            }
        }
    }
    Text(tr("remote_background_monitor_section.saved_on_this_device_from_this_clients",
        "Saved on this device from this client's own {detail} at each background check, for up to 35 days. Other clients are never " +
        "added in. Turning this off deletes it.{perJob, select, yes { aria2 does not report how much it received, so no download " +
        "amount is shown. What a job sent before the first check that found it running is not counted.} other {}}",
        (if (overhead) tr("remote_background_monitor_section.total_traffic_counters_which_include_protocol_overhead",
        "total traffic counters, which include protocol overhead,") else if (perJob) tr("remote_background_monitor_section.count_of_what_each_torrent_job_sent",
            "count of what each torrent job sent") else tr("remote_background_monitor_section.payload_counters",
            "payload counters")), perJob), style = MaterialTheme.typography.bodySmall)
    lines?.forEach { (line, report) -> Text(line, style = MaterialTheme.typography.bodySmall, modifier = Modifier.exactValues {
        report.downloaded?.let { bytes(tr("remote_background_monitor_section.counted_downloaded", "Counted downloaded"), it) }; bytes(tr("remote_background_monitor_section.counted_uploaded",
            "Counted uploaded"), report.uploaded)
    }) }
}
