package io.github.gamesbyian.chunks

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.time.Instant
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal class WatchedOrigin private constructor(val folder: Uri, val entry: LocalWatchedFolder.Entry) {
    companion object {
        private val portable = Regex("[A-Za-z0-9][A-Za-z0-9 ._-]{0,99}")
        private fun portableName(name: String) = portable.matches(name) && !name.endsWith('.') && !name.endsWith(' ')

        // Called on the document reader's IO lane. Exclude tracker, web seed and DHT node lists.
        fun eligible(folder: Uri, entry: LocalWatchedFolder.Entry, p: LocalMetainfoPreview, bytes: ByteArray): WatchedOrigin? {
            if (p.isPrivate || p.trackerCount != 0 || p.name.isBlank() ||
                LocalOwnedAddFolder.normalizedName(p.name) != p.name) return null
            val members = p.files.filterNot { it.padding }
            val directory = members.size > 1
            if (directory) {
                if (members.size > 32 || !portableName(p.name) ||
                    (p.v2InfoHash == null && members.size != p.files.size)) return null
                // Only validated hybrid alignment padding may be absent from the reviewed payload list.
                for (file in p.files.filter { it.padding }) {
                    val prefix = p.name + "/.pad/"
                    if (!file.path.startsWith(prefix) ||
                        !Regex("(?:[0-9]+-)?${file.sizeBytes}").matches(file.path.removePrefix(prefix))) return null
                }
                val names = mutableSetOf<String>()
                for (file in members) {
                    val leaf = file.path.removePrefix(p.name + "/")
                    if (leaf == file.path || !portableName(leaf) || file.sizeBytes <= 0 ||
                        !names.add(leaf.lowercase())) return null
                }
            } else if (p.fileCount != 1 || (p.infoHashV1 != null && p.files.isNotEmpty())) return null
            if (TorrentMetainfoReader.publicLinks(bytes, p.identity) == null) return null
            if (p.v2InfoHash != null) {
                return runCatching {
                    TorrentMetainfoReader.checkScheduledV2(bytes, p.identity)
                    WatchedOrigin(folder, entry)
                }.getOrNull()
            }
            val copy = runCatching {
                if (directory) TorrentMetainfoReader.checkScheduledV1Folder(bytes)
                TorrentMetainfoReader.infoOnlyCopy(bytes)
            }.getOrNull() ?: return null
            if (copy.namesSource || copy.droppedKeys.any { it !in setOf("created by", "creation date", "comment", "encoding") })
                return null
            return WatchedOrigin(folder, entry)
        }
    }
}

/** One foreground consent. Consumed even if the provider fails or submission loses its reply. */
internal class WatchedAddSchedule(
    private val draft: PendingLocalAdd,
    private val destination: File,
    private val due: Long,
    val conditions: LocalTransferConditions = LocalTransferConditions(),
    val waitForConditions: Boolean = false,
    private val waitForNextSample: suspend (Long, List<String>) -> Unit = { left, _ -> delay(minOf(left, 10_000L)) },
    private val wallClock: () -> Instant = Instant::now,
    private val readDevice: (LocalTransferConditions) -> DeviceTransferConditions = { DeviceTransferConditions(null, null, null, null) }
) {
    init { require(!waitForConditions || conditions.enabled) }

    private val taken = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    fun remaining(now: Long): Long = (due - now).coerceAtLeast(0)
    var unmet: List<String> = emptyList()
        private set

    fun cancel() { cancelled.set(true) }

    companion object {
        /** Check again on the materialized Place, after Add admission and immediately before the native boundary. */
        fun destinationClear(expected: File, actual: File, name: String): Boolean = try {
            expected.absoluteFile == actual.absoluteFile && actual.absoluteFile == actual.canonicalFile &&
                Files.notExists(File(actual, name).toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.io.IOException) { false }
          catch (_: SecurityException) { false }
    }

    suspend fun dispatch(store: LocalWatchedFolder, now: () -> Long, current: () -> Boolean, mayRead: () -> Boolean, submit: () -> Unit): Boolean {
        val expires = due + if (waitForConditions) 300_000L else 30_000L
        fun live() = !cancelled.get() && now() in due..expires
        if (now() < due || !taken.compareAndSet(false, true) || !live() || !current()) return false
        val origin = draft.watchedOrigin ?: return false
        if (waitForConditions) {
            // Wait only on device readings. Never repeat a document review or an Add.
            while (true) {
                if (!live() || !current()) return false
                unmet = withContext(Dispatchers.IO) { conditions.unmet(readDevice(conditions), wallClock()) }
                if (!live() || !current()) return false
                if (unmet.isEmpty()) break
                val left = expires - now()
                if (left <= 0L) return false
                waitForNextSample(left, unmet)
            }
        }
        val checked = withContext(Dispatchers.IO) {
            try {
                val fresh = store.review(origin.folder, origin.entry) { live() && mayRead() }?.readOnlyReview
                val verified = fresh?.watchedOrigin != null && fresh.preview == draft.preview &&
                    draft.sameReviewedSource(fresh) && draft.stillMatchesReviewedSource(draft.bytes) &&
                    destinationClear(destination, destination, draft.preview.name)
                if (verified && conditions.enabled) unmet = conditions.unmet(readDevice(conditions), wallClock())
                verified
            } catch (_: SecurityException) { false }
        }
        if (!checked || unmet.isNotEmpty() || !live() || !current()) return false
        // Main may have been busy while the final provider read completed.
        if (!live()) return false
        if (conditions.activityWindow?.allows(wallClock()) == false) {
            unmet = listOf("the Local activity window")
            return false
        }
        submit()
        return true
    }
}

@Composable
private fun WatchedWindowChoice(selected: LocalActivityWindow?, choose: (LocalActivityWindow?) -> Unit) {
    val context = LocalContext.current
    var available by remember { mutableStateOf<LocalActivityWindow?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        try {
            available = withContext(Dispatchers.IO) { LocalTransferConditionStore(context).read().activityWindow }
        } catch (_: RuntimeException) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            failed = true
        }
    }
    if (failed) Text(tr("watched_add_schedule.could_not_load_the_saved_local_activity", "Could not load the saved Local activity window."))
    val window = selected ?: available ?: return
    FilterChip(selected != null, { choose(if (selected == null) window else null) },
        { Text(tr("watched_add_schedule.require_the_displayed_local_activity_window", "Require the displayed Local activity window")) })
    Text(window.timerDescription())
    Text(tr("watched_add_schedule.this_copies_only_the_time_window_for",
        "This copies only the time window for this Add. Later edits to saved conditions do not change this timer."))
}

private fun LocalActivityWindow.timerDescription() =
    tr("watched_add_schedule.starts_on_to_the_next_day",
        "Starts on {days} · {start} to {end}{end2, select, yes { the next day} other {}} · {id}",
        days.sorted().joinToString { it.name.lowercase().replaceFirstChar { c -> c.uppercaseChar() } }, start, end, end < start, zone.id)

@Composable
internal fun WatchedAddTimer(
    draft: PendingLocalAdd, place: LocalDownloadPlace, destination: File, start: Boolean, artwork: Boolean,
    current: () -> Boolean, submit: (File) -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestCurrent by rememberUpdatedState(current)
    val latestSubmit by rememberUpdatedState(submit)
    var review by remember(draft, place, destination, start, artwork, lifecycle) { mutableStateOf<FolderDisclosure?>(null) }
    OutlinedButton(onClick = {
        val disclosure = folderDisclosure(context)
        if (current() && currentFolderDisclosure(context, disclosure)) review = disclosure
    }) { Text(tr("watched_add_schedule.schedule_this_add_once", "Schedule this Add once")) }
    val disclosure = review ?: return
    var timer by remember(disclosure) { mutableStateOf<WatchedAddSchedule?>(null) }
    var minutes by remember(disclosure) { mutableStateOf(1) }
    var conditions by remember(disclosure) { mutableStateOf(LocalTransferConditions()) }
    var waitForConditions by remember(disclosure, conditions.enabled) { mutableStateOf(false) }
    var waiting by remember(disclosure) { mutableStateOf<String?>(null) }
    var seconds by remember(disclosure) { mutableStateOf(0L) }
    var refused by remember(disclosure) { mutableStateOf(false) }
    // The permission a timer runs under: taken when Schedule is pressed, never carried over from before leaving.
    var granted by remember(disclosure) { mutableStateOf(disclosure) }
    fun close() {
        timer?.cancel()
        review = null
    }
    DisposableEffect(lifecycle, disclosure) {
        val observer = LifecycleEventObserver { _, event ->
            // The timer runs only while this review is visible; the chosen time and conditions stay.
            if (event == Lifecycle.Event.ON_PAUSE) { timer?.cancel(); timer = null; waiting = null; refused = false }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            timer?.cancel()
        }
    }
    fun active() = review === disclosure && lifecycle.currentState == Lifecycle.State.RESUMED &&
        currentFolderDisclosure(context, granted) && latestCurrent()
    /** Renews the permission only while nothing was locked and no privacy setting changed since this review opened. */
    fun renew(): Boolean {
        val now = folderDisclosure(context)
        if (now.copy(lifecycle = disclosure.lifecycle) != disclosure) return false
        granted = now
        return active()
    }
    LaunchedEffect(timer) {
        val scheduled = timer ?: return@LaunchedEffect
        while (true) {
            val remaining = scheduled.remaining(SystemClock.elapsedRealtime())
            seconds = (remaining + 999) / 1000
            if (remaining == 0L) break
            delay(minOf(remaining, 1000L))
        }
        if (scheduled.dispatch(LocalWatchedFolder(context), SystemClock::elapsedRealtime, ::active,
                { currentFolderDisclosure(context, granted) }, { latestSubmit(destination) }))
            close()
        else if (timer === scheduled) refused = true
    }
    ReviewableAlertDialog(
        onDismissRequest = ::close,
        title = { Text(if (refused) tr("watched_add_schedule.schedule_expired", "Schedule expired") else if (timer == null) tr("watched_add_schedule.schedule_add", "Schedule Add?") else tr("watched_add_schedule.waiting_to_add",
            "Waiting to add")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(draft.watchedOrigin!!.entry.name)
                draft.preview.infoHashV1?.let { Text(tr("common.v1_3", "V1 · {value}", it)) }
                draft.preview.v2InfoHash?.let { Text(tr("watched_add_schedule.v2", "V2 · {value}", it)) }
                Text(tr("watched_add_schedule.this_device", "This device · {placeTitle}", place.title))
                Text(File(destination, draft.preview.name).path)
                val members = draft.preview.files.filterNot { it.padding }
                if (members.size > 1) {
                    Text(tr("watched_add_schedule.all_files_in_a_new_folder_chunks",
                        "All {membersCount} files in a new folder. Chunks checks that the folder is absent before Add. Keep this " +
                        "location unused.",
                        members.size))
                    members.forEach { file -> Text(tr("watched_add_schedule.bytes", "{path} · {sizeBytes} bytes", file.path, file.sizeBytes)) }
                }
                Text(if (start) tr("watched_add_schedule.start_after_adding_download_and_upload_may",
                    "Start after adding. Download and upload may use data.") else tr("watched_add_schedule.keep_stopped",
                    "Keep stopped."))
                Text(if (artwork) tr("watched_add_schedule.automatic_artwork_on", "Automatic artwork on.") else tr("watched_add_schedule.automatic_artwork_off", "Automatic artwork off."))
                val scheduled = timer
                if (scheduled == null) {
                    Text(tr("watched_add_schedule.delay_in_minutes", "Delay in minutes"))
                    Column {
                        for (choice in listOf(1, 5, 15)) {
                            FilterChip(minutes == choice, { minutes = choice }, { Text(tr("watched_add_schedule.min",
                                "{choice} min",
                                choice)) })
                        }
                    }
                    Text(tr("watched_add_schedule.optional_requirements_at_submission_only_all_selected",
                        "Optional requirements at submission only. All selected conditions must be confirmed."))
                    FilterChip(conditions.requireWifi, {
                        conditions = conditions.copy(requireWifi = !conditions.requireWifi)
                    }, { Text(tr("common.require_wi_fi", "Require Wi-Fi")) })
                    FilterChip(conditions.requireUnmetered, {
                        conditions = conditions.copy(requireUnmetered = !conditions.requireUnmetered)
                    }, { Text(tr("watched_add_schedule.require_unmetered_connection", "Require unmetered connection")) })
                    FilterChip(conditions.requireCharging, {
                        conditions = conditions.copy(requireCharging = !conditions.requireCharging)
                    }, { Text(tr("common.require_charging", "Require charging")) })
                    Text(tr("watched_add_schedule.minimum_battery", "Minimum battery"))
                    for (percent in listOf(25, 50, 75)) {
                        val chosen = conditions.minimumBatteryPercent == percent
                        FilterChip(chosen, {
                            conditions = conditions.copy(minimumBatteryPercent = if (chosen) null else percent)
                        }, { Text(tr("watched_add_schedule.or_higher", "{percent}% or higher", percent)) })
                    }
                    WatchedWindowChoice(conditions.activityWindow) {
                        conditions = conditions.copy(activityWindow = it)
                    }
                    if (conditions.enabled) {
                        FilterChip(waitForConditions, { waitForConditions = !waitForConditions },
                            { Text(tr("watched_add_schedule.wait_up_to_5_more_minutes_for", "Wait up to 5 more minutes for conditions")) })
                        Text(if (waitForConditions) tr("watched_add_schedule.after_the_delay_check_about_every_10",
                            "After the delay, check about every 10 seconds. Submit once when all requirements are confirmed.")
                            else tr("watched_add_schedule.if_any_requirement_is_missing_or_unknown",
                                "If any requirement is missing or unknown at the scheduled check, the timer expires."))
                    }
                } else if (!refused) {
                    Text(if (seconds > 0) tr("watched_add_schedule.checking_in_seconds", "Checking in {seconds} seconds", seconds) else waiting ?: tr("common.checking", "Checking…"))
                    if (scheduled.waitForConditions) Text(tr("watched_add_schedule.may_wait_up_to_5_more_minutes",
                        "May wait up to 5 more minutes after the delay."))
                    scheduled.conditions.minimumBatteryPercent?.let { Text(tr("watched_add_schedule.requires_battery_at_or_higher",
                        "Requires battery at {value}% or higher",
                        it)) }
                    scheduled.conditions.activityWindow?.let { Text(tr("watched_add_schedule.required_window",
                        "Required window · {timerDescription}",
                        it.timerDescription())) }
                    if (scheduled.conditions.requireWifi) Text(tr("watched_add_schedule.requires_wi_fi", "Requires Wi-Fi"))
                    if (scheduled.conditions.requireUnmetered) Text(tr("watched_add_schedule.requires_unmetered_connection",
                        "Requires unmetered connection"))
                    if (scheduled.conditions.requireCharging) Text(tr("watched_add_schedule.requires_charging", "Requires charging"))
                } else if (scheduled.unmet.isNotEmpty()) {
                    Text(tr("watched_add_schedule.could_not_confirm", "Could not confirm {unmet}", scheduled.unmet.joinToString()))
                }
                Text(tr("watched_add_schedule.keep_this_review_open_chunks_checks_the",
                    "Keep this review open. Chunks checks the file again and keeps the original. Leaving before submission cancels " +
                    "the timer. Once submitted, Add can finish after you leave."))
                if (refused) Text(tr("watched_add_schedule.checks_failed_or_the_time_window_passed",
                    "Checks failed or the time window passed. Nothing was submitted."))
            }
        },
        confirmButton = {
            if (timer == null) TextButton(onClick = {
                if (renew()) timer = WatchedAddSchedule(draft, destination, SystemClock.elapsedRealtime() + minutes * 60_000L,
                    conditions, waitForConditions && conditions.enabled, waitForNextSample = { left, missing ->
                        waiting = tr("watched_add_schedule.waiting_for_up_to_seconds_left",
                            "Waiting for {missing} · up to {left} seconds left",
                            missing.joinToString(), (left + 999) / 1000)
                        delay(minOf(left, 10_000L))
                        waiting = null
                    }) { it.observeDevice(context) }
                else close()
            }) { Text(if (start) tr("watched_add_schedule.schedule_add_and_start", "Schedule Add and Start") else tr("watched_add_schedule.schedule_stopped_add", "Schedule stopped Add")) }
        },
        dismissButton = { TextButton(onClick = ::close) { Text(if (refused) tr("common.close", "Close") else tr("common.cancel", "Cancel")) } }
    )
}
