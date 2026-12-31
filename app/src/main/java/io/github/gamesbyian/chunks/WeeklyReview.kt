package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.*
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun WeeklyReviewOptions() {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }) { Text(if (open) tr("weekly_review.hide_weekly_review", "Hide weekly review") else tr("weekly_review.weekly_local_review",
        "Weekly Local review…")) }
    if (open) WeeklyReview(null) {}
}

@Composable
internal fun WeeklyReview(snapshot: EnvironmentTransferSnapshot?, applyFilter: (UnifiedTransferFilter) -> Unit) {
    val context = LocalContext.current.applicationContext
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(snapshot)
    val apply by rememberUpdatedState(applyFilter)
    var rules by remember(policy, lifecycle, visibility) { mutableStateOf(emptyList<WeeklyTransferReview>()) }
    var selected by remember(policy, visibility) { mutableStateOf<UUID?>(null) }
    var adding by remember(policy, visibility) { mutableStateOf(false) }
    var ready by remember(policy, lifecycle, visibility) { mutableStateOf(false) }
    var failure by remember(policy, lifecycle, visibility) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun current() = policy == TransferPrivacyPolicyStore.revision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision && visibility == TransferPrivacyRuntime.visibilityRevision
    LaunchedEffect(policy, lifecycle, visibility) {
        try {
            rules = withContext(Dispatchers.IO) {
                if (LocalCompletionNotices.activityVisible(context)) WeeklyTransferReview.readAll(context) else emptyList()
            }
            ready = true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failure = true }
    }
    if (failure) {
        Text(tr("weekly_review.weekly_review_unavailable_reopen_to_check_the", "Weekly review unavailable. Reopen to check the schedule."))
        return
    }
    if (!ready) return
    val expected = rules
    var offer by remember(expected, snapshot, policy, lifecycle, visibility) {
        mutableStateOf<WeeklyTransferReview.Offer?>(null)
    }
    if (snapshot != null && expected.isNotEmpty()) {
        LaunchedEffect(snapshot, expected, policy, lifecycle, visibility) {
            while (current()) {
                val next = withContext(Dispatchers.Default) {
                    val worker = currentCoroutineContext()
                    WeeklyTransferReview.firstOffer(expected, snapshot, System.currentTimeMillis()) { worker.ensureActive() }
                } ?: break
                if (!current()) break
                val remaining = next.expiresAt - System.currentTimeMillis()
                if (remaining > 0) {
                    offer = next
                    delay(remaining)
                    offer = null
                }
            }
        }
    }
    val before = when {
        snapshot != null -> offer?.rule
        adding -> null
        else -> expected.find { it.id == selected } ?: expected.firstOrNull()
    }
    fun change(next: WeeklyTransferReview?, show: Boolean = false) {
        if (busy || !current()) return
        val updated = when {
            next == null -> expected.filterNot { it == before }
            before == null -> expected + next
            else -> expected.map { if (it == before) next else it }
        }
        busy = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    WeeklyTransferReview.replace(context, expected, updated) {
                        job.isActive && current() && LocalCompletionNotices.activityVisible(context) &&
                            (snapshot == null || latest?.let { fresh ->
                                val now = System.currentTimeMillis()
                                now / WeeklyTransferReview.DAY == next?.handled && before?.matches(fresh, now) != null
                            } == true)
                    }
                }
                if (saved && current()) {
                    rules = updated
                    selected = next?.id
                    adding = false
                    if (show && before != null && LocalCompletionNotices.activityVisible(context)) {
                        val at = System.currentTimeMillis()
                        if (next?.handled == at / WeeklyTransferReview.DAY &&
                            latest?.let { before.matches(it, at) } != null) apply(before.filter)
                    }
                } else failure = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failure = true }
            finally { busy = false }
        }
    }
    val button = Modifier.heightIn(min = 48.dp)
    if (snapshot != null) {
        val shown = offer ?: return
        val reviewed = shown.rule
        if (shown.expiresAt <= System.currentTimeMillis()) return
        Text(tr("weekly_review.weekly_local_review_through_utc",
            "Weekly Local review {index} · {reviewLabel} · {shownCount} · through {until} UTC",
            shown.index + 1, reviewLabel(reviewed.filter), shown.count, reviewed.until))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ change(reviewed.decide(shown.day, true), true) }, place, enabled = !busy) { Text(tr("weekly_review.apply_this_local_filter",
                "Apply this Local filter")) }
            OutlinedButton({ change(reviewed.decide(shown.day, false)) }, place, enabled = !busy) { Text(tr("weekly_review.skip_today",
                "Skip today")) }
        }
        return
    }
    Text(tr("weekly_review.once_per_selected_utc_day_transfers_offers",
        "Once per selected UTC day, Transfers offers a Local filter when a fresh list meets your minimum. Only while viewing " +
        "Transfers with Local visible. Missed days are skipped. No job will start or stop."))
    if (expected.isNotEmpty()) {
        for ((index, item) in expected.withIndex()) {
            FilterChip(item == before, { selected = item.id; adding = false }, enabled = !busy, label = {
                Text(tr("weekly_review.utc_paused",
                    "{index} · {reviewLabel} · {time} UTC{paused, select, yes { · Paused} other {}}",
                    index + 1, reviewLabel(item.filter), item.time, item.paused))
            })
        }
        if (!adding && expected.size < WeeklyTransferReview.LIMIT) {
            OutlinedButton({ adding = true }, button, enabled = !busy) { Text(tr("weekly_review.add_another_review", "Add another review")) }
        }
        if (adding) OutlinedButton({ adding = false }, button, enabled = !busy) { Text(tr("weekly_review.cancel_new_review",
            "Cancel new review")) }
    }
    var editing by remember(before) { mutableStateOf(false) }
    if (before != null && !editing) {
        Text(tr("weekly_review.from_through_utc_at_least",
            "{days} from {time} through {until} UTC · {reviewLabel} · at least {minimum}",
            before.days.sorted().joinToString(), before.time, before.until, reviewLabel(before.filter), before.minimum))
        if (before.history.isNotEmpty()) {
            var showHistory by remember(before.id) { mutableStateOf(false) }
            OutlinedButton({ showHistory = !showHistory }, button) {
                Text(if (showHistory) tr("weekly_review.hide_decisions", "Hide decisions") else tr("weekly_review.recent_decisions",
                    "Recent decisions ({historyCount})",
                    before.history.size))
            }
            if (showHistory) for (entry in before.history) {
                Text(tr("weekly_review.utc_filter_requested",
                    "{day} UTC · {reviewLabel} · {requested, select, yes {Filter requested} other {Skipped}}",
                    LocalDate.ofEpochDay(entry.day), reviewLabel(entry.filter), entry.requested))
            }
        } else if (before.handled >= 0) Text(tr("weekly_review.last_reviewed_or_skipped_utc",
            "Last reviewed or skipped · {handled} UTC",
            LocalDate.ofEpochDay(before.handled)))
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ change(before.copy(paused = !before.paused)) }, place, enabled = !busy) {
                Text(if (before.paused) tr("weekly_review.resume_weekly_review", "Resume weekly review") else tr("weekly_review.pause_weekly_review", "Pause weekly review"))
            }
            OutlinedButton({ editing = true }, place, enabled = !busy) { Text(tr("weekly_review.edit_schedule_and_condition",
                "Edit schedule and condition")) }
            OutlinedButton({ change(null) }, place, enabled = !busy) { Text(tr("weekly_review.remove_weekly_review", "Remove weekly review")) }
        }
    } else key(before) {
        WeeklyReviewEditor(before, busy, { editing = false }) { change(it) }
    }
}

private fun reviewLabel(filter: UnifiedTransferFilter) = when (filter) {
    UnifiedTransferFilter.STOPPED -> tr("common.stopped_2", "Stopped")
    UnifiedTransferFilter.ATTENTION -> tr("common.needs_attention", "Needs attention")
    UnifiedTransferFilter.STARTED -> tr("common.started", "Started")
    UnifiedTransferFilter.COMPLETE -> tr("weekly_review.100_reported_progress", "100% reported progress")
    UnifiedTransferFilter.TRANSFERRING -> tr("weekly_review.uploading_or_downloading", "Uploading or downloading")
    UnifiedTransferFilter.BELOW_FULL -> tr("weekly_review.below_100_reported_progress", "Below 100% reported progress")
    UnifiedTransferFilter.TRACKER_ERROR -> tr("common.tracker_error", "Tracker error")
    UnifiedTransferFilter.ALL -> error(tr("weekly_review.choose_a_condition", "Choose a condition"))
}

@Composable
private fun WeeklyReviewEditor(before: WeeklyTransferReview?, busy: Boolean, cancel: () -> Unit,
                               save: (WeeklyTransferReview) -> Unit) {
    var days by remember { mutableStateOf(before?.days ?: setOf(DayOfWeek.MONDAY)) }
    var filter by remember { mutableStateOf(before?.filter ?: UnifiedTransferFilter.STOPPED) }
    var time by remember { mutableStateOf(before?.time ?: "00:00") }
    var end by remember { mutableStateOf(before?.until ?: "23:59") }
    var threshold by remember { mutableStateOf(before?.minimum?.toString() ?: "1") }
    val button = Modifier.heightIn(min = 48.dp)
    Text(tr("weekly_review.when_select_one_or_more_utc_days", "When · Select one or more UTC days"))
    for (day in DayOfWeek.values()) {
        FilterChip(day in days, { days = if (day in days) days - day else days + day },
            label = { Text(day.name) }, modifier = button, enabled = !busy)
    }
    val minute = ClockMinute.parse(time)
    OutlinedTextField(time, { time = it.take(5) }, enabled = !busy, singleLine = true, isError = minute == null,
        label = { Text(tr("weekly_review.from_utc_time_hh_mm", "From UTC time (HH:mm)")) })
    val last = ClockMinute.parse(end)?.takeIf { minute != null && it >= minute }
    OutlinedTextField(end, { end = it.take(5) }, enabled = !busy, singleLine = true, isError = last == null,
        label = { Text(tr("weekly_review.through_utc_minute_on_the_same_day", "Through UTC minute on the same day (HH:mm)")) })
    Text(tr("weekly_review.the_last_14_decisions_keep_the_date",
        "The last 14 decisions keep the date, filter and choice until replaced or the review is removed."))
    Text(tr("weekly_review.if_at_least_this_many_local_jobs", "If at least this many Local jobs match"))
    for (choice in UnifiedTransferFilter.values().filterNot { it == UnifiedTransferFilter.ALL }) {
        FilterChip(filter == choice, { filter = choice }, label = { Text(reviewLabel(choice)) }, enabled = !busy)
    }
    OutlinedTextField(threshold, { threshold = it.take(3) }, enabled = !busy, singleLine = true,
        label = { Text(tr("weekly_review.minimum_jobs_1_500", "Minimum jobs (1–500)")) })
    val minimum = threshold.toIntOrNull() ?: 0
    Text(tr("weekly_review.then_offer_the_matching_local_filter", "Then · Offer the matching Local filter"))
    if (before?.paused == true) Text(tr("weekly_review.saving_keeps_this_review_paused", "Saving keeps this review paused."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({
            if (minute != null && last != null) save(WeeklyTransferReview(before?.id ?: UUID.randomUUID(), days, filter, minimum,
                before?.handled ?: -1L, before?.paused ?: false, minute, last, before?.history.orEmpty()))
        }, place, enabled = !busy && minute != null && last != null && days.isNotEmpty() && minimum in 1..500) {
            Text(if (before == null) tr("weekly_review.enable_weekly_review", "Enable weekly review") else tr("weekly_review.save_review_changes", "Save review changes"))
        }
        if (before != null) OutlinedButton(cancel, place, enabled = !busy) { Text(tr("common.cancel_edit", "Cancel edit")) }
    }
}
