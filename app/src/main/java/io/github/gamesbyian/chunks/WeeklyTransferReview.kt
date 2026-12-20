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
    val id: UUID, val day: DayOfWeek, val attention: Boolean, val minimum: Int, val handled: Long = -1
) {
    init { require(minimum in 1..500 && handled in -1L..(Long.MAX_VALUE / DAY)) }
    val label get() = if (attention) "Needs attention" else "Stopped"
    val filter get() = if (attention) UnifiedTransferFilter.ATTENTION else UnifiedTransferFilter.STOPPED

    fun matches(snapshot: EnvironmentTransferSnapshot, now: Long): Int? {
        val date = now / DAY
        val observed = snapshot.observedAtEpochMillis ?: return null
        if (snapshot.environment != EnvironmentSnapshots.LOCAL || !snapshot.canClaimCompleteLiveInventory ||
            observed !in (now - 15_000)..now || observed / DAY != date ||
            date <= handled || LocalDate.ofEpochDay(date).dayOfWeek != day) return null
        return snapshot.transfers.count { if (attention) it.hasError else it.started == false }.takeIf { it >= minimum }
    }

    companion object {
        const val DAY = 86_400_000L
        val local = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL))
        private fun storage(context: Context) = AtomicFile(File(context.noBackupFilesDir, "weekly-transfer-review"))
        @Synchronized fun read(context: Context): WeeklyTransferReview? {
            val file = storage(context)
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
            return DataInputStream(file.openRead()).use { input ->
                check(input.readInt() == 1)
                val result = if (!input.readBoolean()) null else WeeklyTransferReview(
                    UUID(input.readLong(), input.readLong()), DayOfWeek.of(input.readInt()),
                    input.readBoolean(), input.readInt(), input.readLong())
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
                out.writeInt(1)
                out.writeBoolean(after != null)
                if (after != null) {
                    out.writeLong(after.id.mostSignificantBits)
                    out.writeLong(after.id.leastSignificantBits)
                    out.writeInt(after.day.value)
                    out.writeBoolean(after.attention)
                    out.writeInt(after.minimum)
                    out.writeLong(after.handled)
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
        OutlinedButton({ change(done) }, button, enabled = !busy) { Text("Skip this week") }
        return
    }
    Text("On the chosen UTC day, Transfers offers a Local filter when a fresh list meets your minimum. " +
        "Only while viewing Transfers with Local visible. Missed days are skipped. No job will start or stop.")
    if (before != null) {
        Text("Every ${before.day} UTC · ${before.label} · at least ${before.minimum}")
        if (before.handled >= 0) Text("Last reviewed or skipped · ${LocalDate.ofEpochDay(before.handled)} UTC")
        OutlinedButton({ change(null) }, button, enabled = !busy) { Text("Remove weekly review") }
    } else {
        var day by remember { mutableStateOf(DayOfWeek.MONDAY) }
        var attention by remember { mutableStateOf(false) }
        var threshold by remember { mutableStateOf("1") }
        OutlinedButton({ day = day.plus(1) }, button, enabled = !busy) { Text("Day · $day UTC · Change") }
        OutlinedButton({ attention = !attention }, button, enabled = !busy) {
            Text(if (attention) "If needs attention · Change" else "If stopped · Change")
        }
        OutlinedTextField(threshold, { threshold = it.take(3) }, enabled = !busy, singleLine = true,
            label = { Text("Minimum jobs (1–500)") })
        val minimum = threshold.toIntOrNull() ?: 0
        OutlinedButton({ change(WeeklyTransferReview(UUID.randomUUID(), day, attention, minimum)) },
            button, enabled = !busy && minimum in 1..500) { Text("Enable weekly review") }
    }
}
