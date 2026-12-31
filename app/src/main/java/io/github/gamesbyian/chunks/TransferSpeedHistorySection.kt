package io.github.gamesbyian.chunks

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.model.SpeedSample
import io.github.gamesbyian.chunks.model.SpeedSummary
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.TransferSpeedHistories
import io.github.gamesbyian.chunks.model.TransferSpeedHistory
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.Units
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private fun rate(value: Long?) = value?.let { Units.bytes(it) + "/s" } ?: tr("common.not_reported", "not reported")

private fun duration(millis: Long): String {
    val seconds = millis / 1_000
    return when {
        seconds < 60 -> "${seconds}s"
        seconds < 3_600 -> "${seconds / 60} min" + if (seconds % 60 != 0L) " ${seconds % 60}s" else ""
        else -> "${seconds / 3_600} h ${seconds % 3_600 / 60} min"
    }
}

/** Plain-language lines; the same text is the chart's accessible description. */
internal fun speedHistoryLines(summary: SpeedSummary): List<String> {
    if (summary.samples < 2) return listOf(tr("transfer_speed_history_section.collecting_samples_so_far",
        "Collecting samples: {samples} so far.",
        summary.samples))
    val timing = summary.typicalIntervalMillis?.let { tr("transfer_speed_history_section.about_every",
        ", about every {value}.",
        duration(it)) }
        ?: tr("transfer_speed_history_section.usual_sampling_interval_unavailable", ". Usual sampling interval unavailable.")
    val lines = mutableListOf(
        tr("transfer_speed_history_section.samples_over",
            "{samples} samples over {spanMillis}{timing}",
            summary.samples, duration(summary.spanMillis), timing),
        tr("transfer_speed_history_section.download_average_peak",
            "Download: average {downloadAverage}, peak {downloadPeak}.",
            rate(summary.downloadAverage), rate(summary.downloadPeak)),
        tr("transfer_speed_history_section.upload_average_peak",
            "Upload: average {uploadAverage}, peak {uploadPeak}.",
            rate(summary.uploadAverage), rate(summary.uploadPeak)))
    if (summary.gaps > 0) lines += tr("transfer_speed_history_section.without_a_current_read_nothing_is_drawn",
        "{detail} without a current read. Nothing is drawn there, and it is not counted as zero.",
        (if (summary.gaps == 1) tr("transfer_speed_history_section.1_gap", "1 gap") else tr("transfer_speed_history_section.gaps",
        "{gaps} gaps",
        summary.gaps)))
    val unreported = maxOf(summary.unreportedDownload, summary.unreportedUpload)
    if (unreported > 0) lines += tr("transfer_speed_history_section.samples_had_a_rate_the_client_did",
        "{unreported} samples had a rate the client did not report; they are left out.",
        unreported)
    return lines
}

/** Current reported rates, with separately authorized device-local retention. */
@Composable
internal fun TransferSpeedHistorySection(
    detail: UnifiedTransferDetail,
    ownerScope: String? = null,
    owner: DetailCopyOwner? = null
) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TransferSpeedHistoryStore(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val generation = owner?.generation
    val currentOwner by rememberUpdatedState(owner)
    val reviewedScope = detail.key to ownerScope
    val currentScope by rememberUpdatedState(reviewedScope)
    var interval by remember(detail.key, ownerScope, generation) { mutableStateOf(UUID.randomUUID()) }
    var active by remember(lifecycle) { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED) }
    var revision by remember(detail.key, ownerScope) { mutableIntStateOf(0) }
    var durable by remember(detail.key, ownerScope, generation) { mutableStateOf<TransferSpeedHistoryStore.History?>(null) }
    var loaded by remember(detail.key, ownerScope, generation) { mutableStateOf(false) }
    var writing by remember(detail.key, ownerScope, generation) { mutableStateOf(false) }
    var review by remember(detail.key, ownerScope, generation) {
        mutableStateOf<Pair<TransferSpeedHistoryStore.Edit, UUID>?>(null)
    }
    var notice by remember(detail.key, ownerScope, generation) { mutableStateOf<String?>(null) }
    fun authorized(): Boolean = lifecycle.currentState == Lifecycle.State.RESUMED &&
        generation != null && currentScope == reviewedScope &&
        currentOwner?.generation == generation && currentOwner?.current?.invoke() == true

    DisposableEffect(lifecycle, detail.key, ownerScope, generation) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                interval = UUID.randomUUID()
                active = true
            } else if (event == Lifecycle.Event.ON_PAUSE) {
                active = false
                loaded = false
                durable = null
                review = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(detail.key, ownerScope, generation, detail.observedAtEpochMillis, detail.readState, active, writing) {
        if (TransferSpeedHistories.record(detail, ownerScope)) revision++
        if (ownerScope == null || writing || !active || !authorized()) return@LaunchedEffect
        val observation = detail.observation
        val time = detail.observedAtEpochMillis
        val sample = if (detail.readState == TransferDetailReadState.CURRENT && observation != null && time != null) {
            SpeedSample(time, observation.downloadBytesPerSecond, observation.uploadBytesPerSecond)
        } else null
        val currentInterval = interval
        try {
            val observed = withContext(Dispatchers.IO) {
                val task = currentCoroutineContext()
                store.observe(ownerScope, detail.key.storedIdentity(), sample, currentInterval) { task.isActive && authorized() }
            }
            if (authorized()) {
                durable = observed
                loaded = true
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            durable = null
            loaded = false
            notice = tr("transfer_speed_history_section.saved_speed_samples_could_not_be_read", "Saved speed samples could not be read.")
        }
    }

    fun edit(action: TransferSpeedHistoryStore.Edit, expected: UUID?) {
        val exact = ownerScope ?: return
        if (writing || !loaded || !authorized()) return
        review = null
        writing = true
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    val task = currentCoroutineContext()
                    store.edit(exact, detail.key.storedIdentity(), expected, action) { task.isActive && authorized() }
                }
                if (authorized()) {
                    durable = updated
                    notice = when (action) {
                        TransferSpeedHistoryStore.Edit.ENABLE -> tr("transfer_speed_history_section.future_speed_samples_will_be_saved_on",
                            "Future speed samples will be saved on this device.")
                        TransferSpeedHistoryStore.Edit.CLEAR -> tr("transfer_speed_history_section.saved_speed_samples_cleared",
                            "Saved speed samples cleared.")
                        TransferSpeedHistoryStore.Edit.DISABLE -> tr("transfer_speed_history_section.saving_stopped_and_saved_speed_samples_cleared",
                            "Saving stopped and saved speed samples cleared.")
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = tr("transfer_speed_history_section.the_saved_speed_history_change_could_not",
                    "The saved speed history change could not be confirmed.")
            } finally {
                writing = false
            }
        }
    }

    val saved = durable.takeIf { active && authorized() }
    val samples = saved?.samples ?: remember(detail.key, ownerScope, revision) {
        TransferSpeedHistories.of(detail.key, ownerScope).snapshot()
    }
    val presentation = remember(samples) { TransferSpeedHistory.project(samples) }
    val summary = presentation.summary
    val lines = remember(summary) { speedHistoryLines(summary) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("transfer_speed_history_section.speed_history", "Speed history"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
            Text(tr("transfer_speed_history_section.rates_reported_by_the_client_sampled_from",
                "Rates reported by the client, sampled from current reads while Chunks is open. Not a full history."),
                style = MaterialTheme.typography.bodySmall)
            if (detail.readState != TransferDetailReadState.CURRENT)
                Text(tr("transfer_speed_history_section.no_sample_now", "No sample now: {explanation}", detail.readState.explanation), style = MaterialTheme.typography.bodySmall)
            if (summary.samples >= 2) {
                val down = ColourRole.RATE_DOWN.or(ChunksColors.PurpleLight)
                val up = ColourRole.RATE_UP.or(ChunksColors.Green)
                val gap = MaterialTheme.colorScheme.surfaceVariant
                val dashed = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) }
                val peak = maxOf(summary.downloadPeak ?: 0, summary.uploadPeak ?: 0, 1)
                Canvas(Modifier.fillMaxWidth().height(96.dp).testTag("transfer-speed-history-chart")
                    .semantics { contentDescription = tr("transfer_speed_history_section.speed_history_chart",
                        "Speed history chart. {lines}",
                        lines.joinToString(" ")) }) {
                    drawSpeedHistory(samples, presentation.gapStarts, peak, down, up, gap, dashed)
                }
                Text(tr("transfer_speed_history_section.solid_line_download_dashed_line_upload_shaded",
                    "Solid line: download. Dashed line: upload. Shaded: gap."), style = MaterialTheme.typography.bodySmall)
            }
            Column(Modifier.exactValues {
                rate(tr("transfer_speed_history_section.download_average", "Download average"), summary.downloadAverage)
                rate(tr("transfer_speed_history_section.download_peak", "Download peak"), summary.downloadPeak)
                rate(tr("transfer_speed_history_section.upload_average", "Upload average"), summary.uploadAverage)
                rate(tr("transfer_speed_history_section.upload_peak", "Upload peak"), summary.uploadPeak)
            }, verticalArrangement = Arrangement.spacedBy(6.dp)) { lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) } }
            if (active && !writing && authorized() && detail.readState == TransferDetailReadState.CURRENT &&
                samples.isNotEmpty()) {
                key(detail.key, generation, interval, saved?.generation) {
                    ReviewedSpeedSamples(samples, ::authorized)
                }
            }
            if (loaded && active && authorized()) {
                val touchTarget = Modifier.heightIn(min = 48.dp)
                if (saved == null) {
                    OutlinedButton(onClick = { edit(TransferSpeedHistoryStore.Edit.ENABLE, null) },
                        enabled = !writing, modifier = touchTarget) { Text(tr("transfer_speed_history_section.save_future_speed_samples",
                            "Save future speed samples")) }
                } else {
                    Text(tr("transfer_speed_history_section.keeps_up_to_120_speed_samples_for",
                        "Keeps up to 120 speed samples for 24 hours. Saves at most one every 15 seconds from current reads in " +
                        "Details."),
                        style = MaterialTheme.typography.bodySmall)
                    if (saved.samples.isNotEmpty())
                        OutlinedButton(onClick = { review = TransferSpeedHistoryStore.Edit.CLEAR to saved.generation },
                            enabled = !writing, modifier = touchTarget) { Text(tr("transfer_speed_history_section.clear_saved_speed_samples",
                                "Clear saved speed samples…")) }
                    OutlinedButton(onClick = { review = TransferSpeedHistoryStore.Edit.DISABLE to saved.generation },
                        enabled = !writing, modifier = touchTarget) { Text(tr("transfer_speed_history_section.stop_saving_speed_samples",
                            "Stop saving speed samples…")) }
                    review?.let { (action, expected) ->
                        val stopping = action == TransferSpeedHistoryStore.Edit.DISABLE
                        Text(if (stopping) tr("transfer_speed_history_section.stop_saving_and_clear_this_transfers_saved",
                            "Stop saving and clear this transfer's saved speed samples?")
                            else tr("transfer_speed_history_section.clear_this_transfers_saved_speed_samples_and",
                                "Clear this transfer's saved speed samples and continue saving future samples?"))
                        LocalTransferConfirmationActions(
                            confirmLabel = if (stopping) tr("transfer_speed_history_section.stop_and_clear_speed_samples",
                                "Stop and clear speed samples") else tr("transfer_speed_history_section.clear_saved_speed_samples_2",
                                "Clear saved speed samples"),
                            cancelLabel = tr("common.cancel", "Cancel"), enabled = !writing,
                            onConfirm = { edit(action, expected) }, onCancel = { review = null }
                        )
                    }
                }
            }
            notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}

internal fun exactSpeedSampleText(samples: List<SpeedSample>): String = samples.joinToString("\n") { sample ->
    fun rate(value: Long?) = value?.takeIf { it >= 0 }?.let { "$it B/s" } ?: tr("transfer_speed_history_section.unreported", "Unreported")
    listOfNotNull(Instant.ofEpochMilli(sample.atEpochMillis).toString(),
        tr("transfer_speed_history_section.download", "Download: {downloadBytesPerSecond}", rate(sample.downloadBytesPerSecond)), tr("transfer_speed_history_section.upload",
            "Upload: {uploadBytesPerSecond}",
            rate(sample.uploadBytesPerSecond)),
        tr("transfer_speed_history_section.gap_before_this_sample", "Gap before this sample").takeIf { sample.startsAfterGap }).joinToString(" · ")
}

@Composable
private fun ReviewedSpeedSamples(samples: List<SpeedSample>, authorized: () -> Boolean) {
    val available by rememberUpdatedState(samples)
    val permitted by rememberUpdatedState(authorized)
    var selected by remember { mutableStateOf<List<SpeedSample>?>(null) }
    var page by remember { mutableIntStateOf(0) }
    val current = selected?.takeIf { permitted() && available.containsAll(it) }
    val target = Modifier.heightIn(min = 48.dp)

    OutlinedButton(onClick = {
        if (!permitted()) return@OutlinedButton
        selected = if (current == null) available.toList() else null
        page = 0
    }, modifier = target) {
        Text(if (current == null) tr("transfer_speed_history_section.review_exact_speed_samples", "Review exact speed samples") else tr("transfer_speed_history_section.hide_exact_speed_samples",
            "Hide exact speed samples"))
    }
    if (current == null) return
    val pageSize = 8
    val first = page * pageSize
    val shown = current.drop(first).take(pageSize)
    val report = exactSpeedSampleText(shown)
    val owner = DetailCopyOwner(current to page) {
        permitted() && selected === current && page * pageSize == first && available.containsAll(current)
    }
    Text(tr("transfer_speed_history_section.samples_of",
        "Samples {first}–{first2} of {currentCount}",
        first + 1, first + shown.size, current.size), style = MaterialTheme.typography.bodySmall)
    SelectableDetailText(owner, report) { Text(report, style = MaterialTheme.typography.bodySmall) }
    CopyDetailValue(owner, tr("transfer_speed_history_section.copy_displayed_speed_samples", "Copy displayed speed samples"), report)
    if (current.size > pageSize) {
        ResponsiveActionGroup(maxColumns = 2) { modifier ->
            OutlinedButton(onClick = { page-- }, enabled = page > 0, modifier = modifier) { Text(tr("transfer_speed_history_section.previous_samples",
                "Previous samples")) }
            OutlinedButton(onClick = { page++ }, enabled = first + pageSize < current.size,
                modifier = modifier) { Text(tr("transfer_speed_history_section.next_samples", "Next samples")) }
        }
    }
}

private fun DrawScope.drawSpeedHistory(
    samples: List<SpeedSample>, gaps: Set<Int>, peak: Long, down: Color, up: Color, gapColor: Color,
    dashed: PathEffect
) {
    val start = samples.first().atEpochMillis
    val span = (samples.last().atEpochMillis - start).coerceAtLeast(1)
    fun x(sample: SpeedSample) = (sample.atEpochMillis - start).toFloat() / span * size.width
    fun y(value: Long) = size.height - value.toFloat() / peak * (size.height - 4f) - 2f
    gaps.forEach { i ->
        val left = x(samples[i - 1])
        drawRect(gapColor, Offset(left, 0f), Size(x(samples[i]) - left, size.height))
    }
    for (i in 1 until samples.size) {
        if (i in gaps) continue
        val a = samples[i - 1]
        val b = samples[i]
        val d0 = a.downloadBytesPerSecond
        val d1 = b.downloadBytesPerSecond
        if (d0 != null && d1 != null) drawLine(down, Offset(x(a), y(d0)), Offset(x(b), y(d1)), strokeWidth = 4f)
        val u0 = a.uploadBytesPerSecond
        val u1 = b.uploadBytesPerSecond
        if (u0 != null && u1 != null)
            drawLine(up, Offset(x(a), y(u0)), Offset(x(b), y(u1)), strokeWidth = 3f, pathEffect = dashed)
    }
}
