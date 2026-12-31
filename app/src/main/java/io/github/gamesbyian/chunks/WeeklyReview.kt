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

@Composable
internal fun WeeklyReviewOptions() {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = !open }) { Text(if (open) "Hide weekly review" else "Weekly Local review…") }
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
        Text("Weekly review unavailable. Reopen to check the schedule.")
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
        Text("Weekly Local review ${shown.index + 1} · ${reviewLabel(reviewed.filter)} · ${shown.count} · through ${reviewed.until} UTC")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ change(reviewed.decide(shown.day, true), true) }, place, enabled = !busy) { Text("Apply this Local filter") }
            OutlinedButton({ change(reviewed.decide(shown.day, false)) }, place, enabled = !busy) { Text("Skip today") }
        }
        return
    }
    Text("Once per selected UTC day, Transfers offers a Local filter when a fresh list meets your minimum. " +
        "Only while viewing Transfers with Local visible. Missed days are skipped. No job will start or stop.")
    if (expected.isNotEmpty()) {
        for ((index, item) in expected.withIndex()) {
            FilterChip(item == before, { selected = item.id; adding = false }, enabled = !busy, label = {
                Text("${index + 1} · ${reviewLabel(item.filter)} · ${item.time} UTC" + if (item.paused) " · Paused" else "")
            })
        }
        if (!adding && expected.size < WeeklyTransferReview.LIMIT) {
            OutlinedButton({ adding = true }, button, enabled = !busy) { Text("Add another review") }
        }
        if (adding) OutlinedButton({ adding = false }, button, enabled = !busy) { Text("Cancel new review") }
    }
    var editing by remember(before) { mutableStateOf(false) }
    if (before != null && !editing) {
        Text(before.days.sorted().joinToString() + " from ${before.time} through ${before.until} UTC · ${reviewLabel(before.filter)} · at least ${before.minimum}")
        if (before.history.isNotEmpty()) {
            var showHistory by remember(before.id) { mutableStateOf(false) }
            OutlinedButton({ showHistory = !showHistory }, button) {
                Text(if (showHistory) "Hide decisions" else "Recent decisions (${before.history.size})")
            }
            if (showHistory) for (entry in before.history) {
                Text("${LocalDate.ofEpochDay(entry.day)} UTC · ${reviewLabel(entry.filter)} · " +
                    if (entry.requested) "Filter requested" else "Skipped")
            }
        } else if (before.handled >= 0) Text("Last reviewed or skipped · ${LocalDate.ofEpochDay(before.handled)} UTC")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ change(before.copy(paused = !before.paused)) }, place, enabled = !busy) {
                Text(if (before.paused) "Resume weekly review" else "Pause weekly review")
            }
            OutlinedButton({ editing = true }, place, enabled = !busy) { Text("Edit schedule and condition") }
            OutlinedButton({ change(null) }, place, enabled = !busy) { Text("Remove weekly review") }
        }
    } else key(before) {
        WeeklyReviewEditor(before, busy, { editing = false }) { change(it) }
    }
}

private fun reviewLabel(filter: UnifiedTransferFilter) = when (filter) {
    UnifiedTransferFilter.STOPPED -> "Stopped"
    UnifiedTransferFilter.ATTENTION -> "Needs attention"
    UnifiedTransferFilter.STARTED -> "Started"
    UnifiedTransferFilter.COMPLETE -> "100% reported progress"
    UnifiedTransferFilter.TRANSFERRING -> "Uploading or downloading"
    UnifiedTransferFilter.BELOW_FULL -> "Below 100% reported progress"
    UnifiedTransferFilter.TRACKER_ERROR -> "Tracker error"
    UnifiedTransferFilter.ALL -> error("Choose a condition")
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
    Text("When · Select one or more UTC days")
    for (day in DayOfWeek.values()) {
        FilterChip(day in days, { days = if (day in days) days - day else days + day },
            label = { Text(day.name) }, modifier = button, enabled = !busy)
    }
    val minute = time.takeIf { it.matches(Regex("([01][0-9]|2[0-3]):[0-5][0-9]")) }
        ?.let { java.time.LocalTime.parse(it).toSecondOfDay() / 60 }
    OutlinedTextField(time, { time = it.take(5) }, enabled = !busy, singleLine = true, isError = minute == null,
        label = { Text("From UTC time (HH:mm)") })
    val last = end.takeIf { it.matches(Regex("([01][0-9]|2[0-3]):[0-5][0-9]")) }
        ?.let { java.time.LocalTime.parse(it).toSecondOfDay() / 60 }?.takeIf { minute != null && it >= minute }
    OutlinedTextField(end, { end = it.take(5) }, enabled = !busy, singleLine = true, isError = last == null,
        label = { Text("Through UTC minute on the same day (HH:mm)") })
    Text("The last 14 decisions keep the date, filter and choice until replaced or the review is removed.")
    Text("If at least this many Local jobs match")
    for (choice in UnifiedTransferFilter.values().filterNot { it == UnifiedTransferFilter.ALL }) {
        FilterChip(filter == choice, { filter = choice }, label = { Text(reviewLabel(choice)) }, enabled = !busy)
    }
    OutlinedTextField(threshold, { threshold = it.take(3) }, enabled = !busy, singleLine = true,
        label = { Text("Minimum jobs (1–500)") })
    val minimum = threshold.toIntOrNull() ?: 0
    Text("Then · Offer the matching Local filter")
    if (before?.paused == true) Text("Saving keeps this review paused.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({
            if (minute != null && last != null) save(WeeklyTransferReview(before?.id ?: UUID.randomUUID(), days, filter, minimum,
                before?.handled ?: -1L, before?.paused ?: false, minute, last, before?.history.orEmpty()))
        }, place, enabled = !busy && minute != null && last != null && days.isNotEmpty() && minimum in 1..500) {
            Text(if (before == null) "Enable weekly review" else "Save review changes")
        }
        if (before != null) OutlinedButton(cancel, place, enabled = !busy) { Text("Cancel edit") }
    }
}
