package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSavingProblem
import io.github.gamesbyian.chunks.l10n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

internal const val LOCAL_SAVING_NOTICE_TAG = "chunks.local.saving-problem"

/** What is at risk while this device's transfer records are not being saved, since when, and what the person can do. */
internal fun localSavingText(problem: LocalSavingProblem, time: (Long) -> String): String = when {
    !problem.retrying && problem.canCheckLayout -> tr("local_saving_notice.check_saved_file_locations",
        "Chunks couldn’t confirm the saved file locations. Check them now. If Chunks still can’t confirm them, close and reopen the app.")
    !problem.retrying && problem.needRestart > 0 -> tr("local_saving_notice.transfers_not_saved_until_restart",
        "Progress is not being saved for transfers whose new file locations could not be confirmed: {count}. Downloaded files " +
        "are kept. Close Chunks completely and open it again to settle them; their latest progress may then need checking again.",
        problem.needRestart)
    !problem.retrying -> tr("local_saving_notice.saving_works_again_this_device_is_saving",
        "Saving works again. This device is now saving each transfer's current progress.")
    problem.lastConfirmedAt == null -> tr("local_saving_notice.this_device_is_not_saving_transfer_changes",
        "This device is not saving transfer changes. Running transfers continue and downloaded files are kept, but if the app " +
        "closes now, recent progress may need checking again. Chunks keeps trying. Free some storage if it is low.")
    else -> tr("local_saving_notice.this_device_last_saved_transfer_changes_at",
        "This device last saved transfer changes at {time}. Running transfers continue and downloaded files are kept, but if the " +
        "app closes now, progress since then may need checking again. Chunks keeps trying. Free some storage if it is low.",
        time(problem.lastConfirmedAt))
}

@Composable
internal fun LocalSavingNotice(problem: LocalSavingProblem?, recover: () -> Boolean = ::recoverLocalSaving) {
    if (problem == null) return
    val scope = rememberCoroutineScope()
    var trying by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag(LOCAL_SAVING_NOTICE_TAG), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(localSavingText(problem) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) },
            color = if (!problem.retrying && problem.needRestart == 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (problem.retrying || problem.canCheckLayout) OutlinedButton(onClick = {
            trying = true
            scope.launch {
                try { withContext(Dispatchers.IO) { recover() } }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* The next inventory read still shows the problem. */ }
                finally { trying = false }
            }
        }, enabled = !trying, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (trying) tr("local_saving_notice.trying", "Trying…")
                else if (problem.retrying) tr("local_saving_notice.try_saving_again", "Try saving again")
                else tr("local_saving_notice.check_saved_locations", "Check saved locations"))
        }
    }
}

/** Reads every saved record again. Never on the main thread. */
private fun recoverLocalSaving(): Boolean = LocalEngineHolder.current()?.recoverSaving() == true
