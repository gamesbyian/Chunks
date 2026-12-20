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
import java.io.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.*

/** An in-app offer for one UTC day. No background polling, job mutation or saved transfer list. */
internal data class WeeklyTransferReview(
    val id: UUID, val days: Set<DayOfWeek>, val filter: UnifiedTransferFilter, val minimum: Int, val handled: Long = -1,
    val paused: Boolean = false, val startMinute: Int = 0
) {
    init { require(days.isNotEmpty() && minimum in 1..500 && handled in -1L..(Long.MAX_VALUE / DAY)) }
    init { require(filter != UnifiedTransferFilter.ALL && startMinute in 0..1439) }
    val label get() = reviewLabel(filter)
    val time get() = java.time.LocalTime.ofSecondOfDay(startMinute * 60L).toString()

    fun matches(snapshot: EnvironmentTransferSnapshot, now: Long): Int? {
        val date = now / DAY
        val observed = snapshot.observedAtEpochMillis ?: return null
        if (paused || snapshot.environment != EnvironmentSnapshots.LOCAL || !snapshot.canClaimCompleteLiveInventory ||
            observed !in (now - 15_000)..now || observed / DAY != date || observed % DAY < startMinute * 60_000L ||
            date <= handled || LocalDate.ofEpochDay(date).dayOfWeek !in days) return null
        return snapshot.transfers.count { filter.includes(it) }.takeIf { it >= minimum }
    }

    companion object {
        const val DAY = 86_400_000L
        val local = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL))
        private fun storage(context: Context) = AtomicFile(File(context.noBackupFilesDir, "weekly-transfer-review"))
        @Synchronized fun read(context: Context): WeeklyTransferReview? {
            val file = storage(context)
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
            return DataInputStream(file.openRead()).use { input ->
                val version = input.readInt()
                check(version in 1..3)
                val result = if (!input.readBoolean()) null else {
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
                        startMinute = if (version >= 3) input.readInt() else 0)
                }
                check(input.read() == -1)
                result
            }
        }

        @Synchronized fun change(context: Context, before: WeeklyTransferReview?, after: WeeklyTransferReview?,
                                 current: () -> Boolean): Boolean {
            if (!current() || read(context) != before) return false
            val file = storage(context)
            val stream = file.startWrite()
            try {
                val out = DataOutputStream(stream)
                out.writeInt(3)
                out.writeBoolean(after != null)
                if (after != null) {
                    out.writeLong(after.id.mostSignificantBits)
                    out.writeLong(after.id.leastSignificantBits)
                    out.writeInt(after.days.fold(0) { bits, day -> bits or (1 shl day.ordinal) })
                    out.writeUTF(after.filter.name)
                    out.writeInt(after.minimum)
                    out.writeLong(after.handled)
                    out.writeBoolean(after.paused)
                    out.writeInt(after.startMinute)
                }
                out.flush()
                stream.fd.sync()
                check(current())
                file.finishWrite(stream)
            } catch (failure: Exception) {
                file.failWrite(stream)
                throw failure
            }
            return read(context) == after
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
    var rule by remember(policy, lifecycle) { mutableStateOf<WeeklyTransferReview?>(null) }
    var ready by remember(policy, lifecycle) { mutableStateOf(false) }
    var failure by remember(policy, lifecycle) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    fun current() = policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    LaunchedEffect(policy, lifecycle) {
        try {
            rule = withContext(Dispatchers.IO) {
                if (LocalCompletionNotices.activityVisible(context)) WeeklyTransferReview.read(context) else null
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
    val before = rule
    fun change(next: WeeklyTransferReview?, show: Boolean = false) {
        if (busy || !current()) return
        busy = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    WeeklyTransferReview.change(context, before, next) {
                        job.isActive && current() && LocalCompletionNotices.activityVisible(context) &&
                            (snapshot == null || latest?.let { fresh ->
                                val now = System.currentTimeMillis()
                                now / WeeklyTransferReview.DAY == next?.handled && before?.matches(fresh, now) != null
                            } == true)
                    }
                }
                if (saved && current()) {
                    rule = next
                    if (show && before != null) apply(before.filter)
                } else failure = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failure = true }
            finally { busy = false }
        }
    }
    val button = Modifier.heightIn(min = 48.dp)
    if (snapshot != null) {
        val now = System.currentTimeMillis()
        val count = before?.matches(snapshot, now) ?: return
        val done = before.copy(handled = now / WeeklyTransferReview.DAY)
        Text("Weekly Local review · ${before.label} · $count")
        OutlinedButton({ change(done, true) }, button, enabled = !busy) { Text("Apply this Local filter") }
        OutlinedButton({ change(done) }, button, enabled = !busy) { Text("Skip today") }
        return
    }
    Text("Once per selected UTC day, Transfers offers a Local filter when a fresh list meets your minimum. " +
        "Only while viewing Transfers with Local visible. Missed days are skipped. No job will start or stop.")
    var editing by remember(before) { mutableStateOf(false) }
    if (before != null && !editing) {
        Text(before.days.sorted().joinToString() + " from ${before.time} UTC · ${before.label} · at least ${before.minimum}")
        if (before.handled >= 0) Text("Last reviewed or skipped · ${LocalDate.ofEpochDay(before.handled)} UTC")
        OutlinedButton({ change(before.copy(paused = !before.paused)) }, button, enabled = !busy) {
            Text(if (before.paused) "Resume weekly review" else "Pause weekly review")
        }
        OutlinedButton({ editing = true }, button, enabled = !busy) { Text("Edit schedule and condition") }
        OutlinedButton({ change(null) }, button, enabled = !busy) { Text("Remove weekly review") }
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
    UnifiedTransferFilter.ALL -> error("Choose a condition")
}

@Composable
private fun WeeklyReviewEditor(before: WeeklyTransferReview?, busy: Boolean, cancel: () -> Unit,
                               save: (WeeklyTransferReview) -> Unit) {
    var days by remember { mutableStateOf(before?.days ?: setOf(DayOfWeek.MONDAY)) }
    var filter by remember { mutableStateOf(before?.filter ?: UnifiedTransferFilter.STOPPED) }
    var time by remember { mutableStateOf(before?.time ?: "00:00") }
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
        label = { Text("From UTC time (HH:mm) until midnight") })
    Text("If at least this many Local jobs match")
    for (choice in UnifiedTransferFilter.values().filterNot { it == UnifiedTransferFilter.ALL }) {
        FilterChip(filter == choice, { filter = choice }, label = { Text(reviewLabel(choice)) }, enabled = !busy)
    }
    OutlinedTextField(threshold, { threshold = it.take(3) }, enabled = !busy, singleLine = true,
        label = { Text("Minimum jobs (1–500)") })
    val minimum = threshold.toIntOrNull() ?: 0
    Text("Then · Offer the matching Local filter")
    if (before?.paused == true) Text("Saving keeps this review paused.")
    OutlinedButton({
        if (minute != null) save(WeeklyTransferReview(before?.id ?: UUID.randomUUID(), days, filter, minimum,
            before?.handled ?: -1L, before?.paused ?: false, minute))
    }, button, enabled = !busy && minute != null && days.isNotEmpty() && minimum in 1..500) {
        Text(if (before == null) "Enable weekly review" else "Save review changes")
    }
    if (before != null) OutlinedButton(cancel, button, enabled = !busy) { Text("Cancel edit") }
}
