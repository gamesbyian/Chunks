package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.*
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.*

/** An in-app offer for one UTC day. No background polling, job mutation or saved transfer list. */
internal data class WeeklyTransferReview(
    val id: UUID, val days: Set<DayOfWeek>, val filter: UnifiedTransferFilter, val minimum: Int, val handled: Long = -1,
    val paused: Boolean = false, val startMinute: Int = 0, val lastMinute: Int = 1439,
    val history: List<Decision> = emptyList()
) {
    data class Decision(val day: Long, val filter: UnifiedTransferFilter, val requested: Boolean)
    init {
        require(lastMinute in startMinute..1439 && history.size <= 14)
        require(history.all { it.day in 0..handled && it.filter != UnifiedTransferFilter.ALL })
        require(history.zipWithNext().all { (a, b) -> a.day > b.day })
    }
    fun decide(day: Long, requested: Boolean): WeeklyTransferReview {
        require(day > handled)
        return copy(handled = day, history = (listOf(Decision(day, filter, requested)) + history).take(14))
    }
    val until get() = java.time.LocalTime.ofSecondOfDay(lastMinute * 60L).toString()
    init { require(days.isNotEmpty() && minimum in 1..500 && handled in -1L..(Long.MAX_VALUE / DAY)) }
    init { require(filter != UnifiedTransferFilter.ALL && startMinute in 0..1439) }
    val label get() = reviewLabel(filter)
    val time get() = java.time.LocalTime.ofSecondOfDay(startMinute * 60L).toString()

    fun matches(snapshot: EnvironmentTransferSnapshot, now: Long): Int? {
        val observed = freshLocalTime(snapshot, now) ?: return null
        if (!scheduled(observed, now)) return null
        return snapshot.transfers.count(filter::includes).takeIf { it >= minimum }
    }

    private fun scheduled(observed: Long, now: Long): Boolean {
        val date = now / DAY
        return !paused && date > handled && LocalDate.ofEpochDay(date).dayOfWeek in days &&
            observed % DAY >= startMinute * 60_000L && now % DAY < (lastMinute + 1) * 60_000L
    }

    data class Offer(val rule: WeeklyTransferReview, val index: Int, val day: Long, val count: Int, val expiresAt: Long)

    companion object {
        const val DAY = 86_400_000L
        val local = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL))
        private fun storage(context: Context) = AtomicFile(File(context.noBackupFilesDir, "weekly-transfer-review"))
        const val LIMIT = 8

        private fun freshLocalTime(snapshot: EnvironmentTransferSnapshot, now: Long): Long? {
            val observed = snapshot.observedAtEpochMillis ?: return null
            return observed.takeIf {
                snapshot.environment == EnvironmentSnapshots.LOCAL && snapshot.canClaimCompleteLiveInventory &&
                    observed in (now - 15_000)..now && observed / DAY == now / DAY
            }
        }

        /** Saved order determines which offer appears first. Only due filters need a roster count. */
        fun firstOffer(rules: List<WeeklyTransferReview>, snapshot: EnvironmentTransferSnapshot, now: Long): Offer? {
            val observed = freshLocalTime(snapshot, now) ?: return null
            val counts = mutableMapOf<UnifiedTransferFilter, Int>()
            for ((index, rule) in rules.withIndex()) {
                if (!rule.scheduled(observed, now)) continue
                val count = counts.getOrPut(rule.filter) { snapshot.transfers.count(rule.filter::includes) }
                if (count >= rule.minimum) {
                    val expiresAt = minOf(observed + 15_001, now - now % DAY + (rule.lastMinute + 1) * 60_000L)
                    return Offer(rule, index, now / DAY, count, expiresAt)
                }
            }
            return null
        }

        @Synchronized fun readAll(context: Context): List<WeeklyTransferReview> {
            val file = storage(context)
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
            return DataInputStream(file.openRead().buffered()).use { input ->
                val version = input.readInt()
                check(version in 1..5)
                val count = input.readUnsignedByte()
                check(count in 0..(if (version < 5) 1 else LIMIT))
                val result = List(count) {
                    val id = UUID(input.readLong(), input.readLong())
                    val value = input.readInt()
                    val days = if (version == 1) setOf(DayOfWeek.of(value)) else {
                        check(value in 1..127)
                        DayOfWeek.values().filter { value and (1 shl it.ordinal) != 0 }.toSet()
                    }
                    val filter = if (version >= 3) UnifiedTransferFilter.valueOf(input.readUTF())
                        else if (input.readBoolean()) UnifiedTransferFilter.ATTENTION else UnifiedTransferFilter.STOPPED
                    WeeklyTransferReview(id, days, filter, input.readInt(), input.readLong(),
                        paused = version >= 2 && input.readUnsignedByte().also { check(it in 0..1) } == 1,
                        startMinute = if (version >= 3) input.readInt() else 0,
                        lastMinute = if (version >= 4) input.readInt() else 1439,
                        history = if (version < 4) emptyList() else List(input.readUnsignedByte().also { check(it <= 14) }) {
                            Decision(input.readLong(), UnifiedTransferFilter.valueOf(input.readUTF()),
                                input.readUnsignedByte().also { check(it in 0..1) } == 1)
                        })
                }
                check(input.read() == -1 && result.distinctBy { it.id }.size == count)
                result
            }
        }

        @Synchronized fun replace(context: Context, expected: List<WeeklyTransferReview>,
                                  updated: List<WeeklyTransferReview>, current: () -> Boolean): Boolean {
            if (!current() || updated.size > LIMIT || updated.distinctBy { it.id }.size != updated.size ||
                readAll(context) != expected) return false
            val file = storage(context)
            file.writeDurableRecord(beforeCommit = { check(current()) }) { out ->
                out.writeInt(5)
                out.writeByte(updated.size)
                for (after in updated) {
                    out.writeLong(after.id.mostSignificantBits)
                    out.writeLong(after.id.leastSignificantBits)
                    out.writeInt(after.days.fold(0) { bits, day -> bits or (1 shl day.ordinal) })
                    out.writeUTF(after.filter.name)
                    out.writeInt(after.minimum)
                    out.writeLong(after.handled)
                    out.writeBoolean(after.paused)
                    out.writeInt(after.startMinute)
                    out.writeInt(after.lastMinute)
                    out.writeByte(after.history.size)
                    after.history.forEach {
                        out.writeLong(it.day)
                        out.writeUTF(it.filter.name)
                        out.writeBoolean(it.requested)
                    }
                }
            }
            return readAll(context) == updated
        }
    }
}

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
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(snapshot)
    val apply by rememberUpdatedState(applyFilter)
    var rules by remember(policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(emptyList<WeeklyTransferReview>()) }
    var selected by remember(policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<UUID?>(null) }
    var adding by remember(policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    var ready by remember(policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    var failure by remember(policy, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun current() = policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    LaunchedEffect(policy, lifecycle) {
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
    val offer = snapshot?.let { WeeklyTransferReview.firstOffer(expected, it, System.currentTimeMillis()) }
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
        var expired by remember(shown.expiresAt) { mutableStateOf(false) }
        LaunchedEffect(shown.expiresAt) {
            delay((shown.expiresAt - System.currentTimeMillis()).coerceAtLeast(1))
            expired = true
        }
        if (expired) return
        Text("Weekly Local review ${shown.index + 1} · ${reviewed.label} · ${shown.count} · through ${reviewed.until} UTC")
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
                Text("${index + 1} · ${item.label} · ${item.time} UTC" + if (item.paused) " · Paused" else "")
            })
        }
        if (!adding && expected.size < WeeklyTransferReview.LIMIT) {
            OutlinedButton({ adding = true }, button, enabled = !busy) { Text("Add another review") }
        }
        if (adding) OutlinedButton({ adding = false }, button, enabled = !busy) { Text("Cancel new review") }
    }
    var editing by remember(before) { mutableStateOf(false) }
    if (before != null && !editing) {
        Text(before.days.sorted().joinToString() + " from ${before.time} through ${before.until} UTC · ${before.label} · at least ${before.minimum}")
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
