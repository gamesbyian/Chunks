package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.ClockMinute
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimits
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimits.Rates
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimits.Window
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimitsEditor
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimitsTarget
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private val touch = Modifier.heightIn(min = 48.dp)

internal fun rTorrentDailyLimitsLines(window: Window): List<String> {
    fun rate(kib: Long) = if (kib == 0L) "unlimited" else "$kib KiB/s"
    fun rates(value: Rates) = "Download ${rate(value.downKiB)} · Upload ${rate(value.upKiB)}"
    return listOf("From ${ClockMinute.format(window.from)} · ${rates(window.during)}", "From ${ClockMinute.format(window.to)} · ${rates(window.after)}")
}

/**
 * The daily limits last confirmed on each rTorrent account. rTorrent forgets them when it restarts, so Chunks offers to
 * review and set them again. Never applied by itself.
 */
internal class RTorrentDailyLimitsMemory(context: android.content.Context) {
    private val app = context.applicationContext
    private val prefs get() = app.getSharedPreferences(FILE, android.content.Context.MODE_PRIVATE)
    fun read(profileId: String): Window? = runCatching { prefs.getString(profileId, null) }.getOrNull()
        ?.let(RTorrentDailyLimits::parse)?.window
    /** After a confirmed change; null when the person removed the daily limits. */
    fun keep(profileId: String, window: Window?) =
        prefs.edit().apply { if (window == null) remove(profileId) else putString(profileId, window.record()) }.apply()

    companion object {
        const val FILE = "chunks_rtorrent_daily_limits_v1"
        fun forget(context: android.content.Context, profileId: String) = RTorrentDailyLimitsMemory(context).keep(profileId, null)
    }
}

private data class DailyLimitsReading(val native: RTorrentDailyLimits, val previous: Window?)

/** The two daily limit changes rTorrent's own scheduler makes for Chunks. */
@Composable
internal fun RTorrentDailyLimitsSettings(label: String, editor: RTorrentDailyLimitsEditor, profileId: String, ownerCurrent: () -> Boolean) {
    val app = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val setting = remember(editor, label, profileId) {
        val memory = RTorrentDailyLimitsMemory(app)
        ReviewedClientSetting<DailyLimitsReading, Boolean, RTorrentDailyLimitsTarget>(
            title = "rTorrent · Daily speed limits", noun = "daily speed limits",
            read = {
                editor.read()?.let { native ->
                    // A missing native record can mean rTorrent restarted. Offer the earlier choice for review only.
                    val previous = if (native.stored) null else withContext(Dispatchers.IO) { memory.read(profileId) }
                    DailyLimitsReading(native, previous)
                }
            },
            apply = { review, _, target ->
                editor.apply(review.native, target).also { outcome ->
                    if (outcome is SettingEditOutcome.Verified)
                        withContext(Dispatchers.IO + NonCancellable) { memory.keep(profileId, target.window) }
                }
            },
            status = { if (it.previous != null) "rTorrent restarted and forgot the daily limits you set."
                else if (it.native.window == null) "No daily limits set by Chunks." else "Daily limits confirmed by this client." },
            values = { review, current ->
                review.previous?.let { Text(rTorrentDailyLimitsLines(it).joinToString("\n")) }
                review.native.window?.let {
                    CopyableClientSettingValues(editor, rTorrentDailyLimitsLines(it), "Copy daily limits", current = current)
                }
                Text("rTorrent changes its limits itself at these times, on its own device's clock, even when Chunks is closed. It forgets " +
                    "them when it restarts. Schedules in its configuration file are separate and Chunks cannot see them.",
                    style = MaterialTheme.typography.bodySmall)
            },
            actions = { review, edit -> RTorrentDailyLimitsActions(review.native.window != null, review.previous != null, edit) },
            // The edited field is whether a window is being set (true) or removed (false).
            editor = { limits, set, cancel, apply ->
                if (set) RTorrentDailyLimitsEdit(label, limits.native.window ?: limits.previous, cancel) { apply(RTorrentDailyLimitsTarget(it)) }
                else RTorrentDailyLimitsReview("Remove the daily limits from $label? The limits in use now stay until you change them.",
                    cancel) { apply(RTorrentDailyLimitsTarget(null)) }
            })
    }
    ReviewedClientSection(editor, setting, ownerCurrent)
}

@Composable
private fun RTorrentDailyLimitsActions(set: Boolean, lost: Boolean, edit: (Boolean) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    OutlinedButton(onClick = { edit(true) }, modifier = touch) { Text(if (set) "Change daily limits" else if (lost) "Set them again…" else "Set daily limits") }
    if (set) OutlinedButton(onClick = { edit(false) }, modifier = touch) { Text("Remove daily limits") }
}

@Composable
private fun RTorrentDailyLimitsReview(text: String, cancel: () -> Unit, apply: () -> Unit) {
    Text(text)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = apply, modifier = touch) { Text("Apply daily limits change") }
        OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
    }
}

@Composable
private fun RTorrentDailyLimitsEdit(label: String, existing: Window?, cancel: () -> Unit, apply: (Window) -> Unit) {
    fun shown(kib: Long?) = kib?.takeIf { it > 0 }?.toString().orEmpty()
    var from by remember { mutableStateOf(existing?.let { ClockMinute.format(it.from) }.orEmpty()) }
    var to by remember { mutableStateOf(existing?.let { ClockMinute.format(it.to) }.orEmpty()) }
    var duringDown by remember { mutableStateOf(shown(existing?.during?.downKiB)) }
    var duringUp by remember { mutableStateOf(shown(existing?.during?.upKiB)) }
    var afterDown by remember { mutableStateOf(shown(existing?.after?.downKiB)) }
    var afterUp by remember { mutableStateOf(shown(existing?.after?.upKiB)) }
    var reviewing by remember { mutableStateOf<Window?>(null) }
    val review = reviewing
    if (review != null) {
        RTorrentDailyLimitsReview("Have $label change its limits every day?\n" + rTorrentDailyLimitsLines(review).joinToString("\n") +
            "\nThis replaces the limits above at each time, starting with the next one. After a clock change for daylight saving, " +
            "apply it again to keep the times exact.", { reviewing = null }) { apply(review) }
        return
    }
    fun rates(down: String, up: String): Rates? {
        fun kib(text: String) = if (text.isEmpty()) 0L else text.toLongOrNull()?.takeIf { it > 0 }
        return Rates(kib(down) ?: return null, kib(up) ?: return null)
    }
    val next = ClockMinute.parse(from.trim(), allowShortHour = true)?.let { start -> ClockMinute.parse(to.trim(), allowShortHour = true)?.let { end ->
        rates(duringDown, duringUp)?.let { during -> rates(afterDown, afterUp)?.let { Window(start, end, during, it) } } } }?.takeIf { it.valid }
    DailyField("First time (HH:MM, client time)", from, false) { from = it }
    DailyField("Download limit from then (KiB/s)", duringDown, true) { duringDown = it }
    DailyField("Upload limit from then (KiB/s)", duringUp, true) { duringUp = it }
    DailyField("Second time (HH:MM, client time)", to, false) { to = it }
    DailyField("Download limit after that (KiB/s)", afterDown, true) { afterDown = it }
    DailyField("Upload limit after that (KiB/s)", afterUp, true) { afterUp = it }
    Text("Leave a limit empty for unlimited. The two times must have different limits.", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { reviewing = next }, enabled = next != null, modifier = touch) { Text("Review daily limits") }
        OutlinedButton(onClick = cancel, modifier = touch) { Text("Cancel") }
    }
}

@Composable
private fun DailyField(label: String, value: String, digits: Boolean, change: (String) -> Unit) = OutlinedTextField(value,
    { text -> change(if (digits) text.filter { it in '0'..'9' }.take(7) else text.take(5)) }, label = { Text(label) }, singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = if (digits) KeyboardType.Number else KeyboardType.Text), modifier = Modifier.fillMaxWidth())
