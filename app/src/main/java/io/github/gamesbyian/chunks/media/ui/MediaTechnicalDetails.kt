package io.github.gamesbyian.chunks.media.ui

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.DetailCopyOwner
import io.github.gamesbyian.chunks.LocalCompletedMediaFiles
import io.github.gamesbyian.chunks.SelectableDetailText
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import io.github.gamesbyian.chunks.media.inspection.FactSource
import io.github.gamesbyian.chunks.media.inspection.AvcConfigurationFacts
import io.github.gamesbyian.chunks.media.inspection.HevcConfigurationFacts
import io.github.gamesbyian.chunks.media.inspection.withReadFence
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.media.inspection.MediaChapter
import io.github.gamesbyian.chunks.media.inspection.MediaTechnicalInfo
import io.github.gamesbyian.chunks.media.inspection.MediaTrack
import io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector
import io.github.gamesbyian.chunks.media.inspection.TrackKind
import io.github.gamesbyian.chunks.media.inspection.VideoColourFacts
import io.github.gamesbyian.chunks.media.MediaFileHint
import io.github.gamesbyian.chunks.model.MediaNameInterpreter
import io.github.gamesbyian.chunks.model.MediaNameSpanKind
import java.io.IOException
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Result of one deliberate inspection; null info means "Technical details unavailable". */
data class MediaInspectionState(val running: Boolean = false, val info: MediaTechnicalInfo? = null, val attempted: Boolean = false)

private fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun formatChapterTime(ms: Long): String =
    formatDuration(ms) + if (ms % 1000 == 0L) "" else ".%03d".format(java.util.Locale.ROOT, ms % 1000)

private fun colourLine(colour: VideoColourFacts): String = listOfNotNull(
    colour.transfer?.let {
        when (it) {
            1 -> "BT.709 transfer"
            16 -> tr("ui.media_technical_details.pq_transfer_smpte_st_2084", "PQ transfer (SMPTE ST 2084)")
            18 -> tr("ui.media_technical_details.hlg_transfer_arib_std_b67", "HLG transfer (ARIB STD-B67)")
            else -> tr("ui.media_technical_details.transfer_code", "Transfer code {value}", it)
        }
    },
    colour.primaries?.let {
        when (it) {
            1 -> "BT.709 primaries"
            9 -> "BT.2020 primaries"
            else -> tr("ui.media_technical_details.primaries_code", "Primaries code {value}", it)
        }
    },
    colour.matrix?.let {
        when (it) {
            0 -> tr("ui.media_technical_details.rgb_identity_matrix", "RGB identity matrix")
            1 -> "BT.709 matrix"
            9 -> tr("ui.media_technical_details.bt_2020_non_constant_matrix", "BT.2020 non-constant matrix")
            10 -> tr("ui.media_technical_details.bt_2020_constant_matrix", "BT.2020 constant matrix")
            else -> tr("ui.media_technical_details.matrix_code", "Matrix code {value}", it)
        }
    },
    colour.range?.let { when (it) { 1 -> tr("ui.media_technical_details.limited_range", "Limited range"); 2 -> tr("ui.media_technical_details.full_range", "Full range"); else -> tr("ui.media_technical_details.matrix_defined_range",
        "Matrix-defined range") } },
    colour.bitsPerChannel?.let { tr("ui.media_technical_details.bits_per_channel", "{value} bits per channel", it) }
).joinToString(" · ")

private fun trackLine(t: MediaTrack): String {
    val lang = when (t.languageSource) {
        FactSource.DETECTED -> t.language
        FactSource.CONTAINER_DEFAULT -> tr("ui.media_technical_details.eng_container_default_not_verified",
            "eng (container default, not verified)")
        FactSource.MISSING -> tr("ui.media_technical_details.language_unknown", "language unknown")
    }
    val channels = when (t.channels) { null -> null; 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> tr("ui.media_technical_details.channels",
        "{channels} channels",
        t.channels) }
    val timing = t.defaultFrameDurationNs?.let { duration ->
        val rate = BigDecimal.valueOf(1_000_000_000).divide(BigDecimal.valueOf(duration),
            MathContext(5, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString()
        tr("ui.media_technical_details.fps_nominal_ns_per_frame_from_header",
            "{rate} fps nominal ({duration} ns per frame from header)",
            rate, duration)
    }
    return listOfNotNull(t.codec ?: tr("ui.media_technical_details.unknown_codec", "unknown codec"), if (t.width != null && t.height != null) "${t.width}×${t.height}" else null, channels,
        t.sampleTableBytes?.let { tr("ui.media_technical_details.bytes_in_sample_table", "{value} bytes in sample table", it) },
        t.declaredAverageBps?.let { tr("ui.media_technical_details.bit_s_declared_average", "{value} bit/s declared average", it) },
        t.audioBitDepth?.let { "$it-bit" },
        t.sampleRate?.let { "${it / 1000.0} kHz".replace(".0 ", " ") }, timing,
        t.avcConfiguration?.let(::avcLine), t.hevcConfiguration?.let(::hevcLine),
        lang, t.name?.let { "“$it”" },
        "default".takeIf { t.isDefault == true },
        tr("ui.media_technical_details.forced_subtitle_flag", "forced subtitle flag").takeIf { t.forcedSubtitle == true },
        tr("ui.media_technical_details.hearing_impaired_subtitle_flag", "hearing-impaired subtitle flag").takeIf { t.hearingImpairedSubtitle == true })
        .joinToString(" · ")
}

private fun avcLine(facts: AvcConfigurationFacts): String {
    val profile = when (facts.profileIdc) {
        66 -> "Baseline"
        77 -> "Main"
        88 -> "Extended"
        100 -> tr("common.high", "High")
        110 -> "High 10"
        122 -> "High 4:2:2"
        244 -> "High 4:4:4 Predictive"
        else -> null
    }
    val namedProfile = profile?.let { " ($it)" }.orEmpty()
    val compatibility = "0x%02X".format(java.util.Locale.ROOT, facts.profileCompatibility)
    return tr("ui.media_technical_details.avc_profile_indication_compatibility_level_indication",
        "AVC profile indication {profileIdc}{namedProfile} · Compatibility {compatibility} · Level indication {levelIdc}",
        facts.profileIdc, namedProfile, compatibility, facts.levelIdc)
}

private fun hevcLine(facts: HevcConfigurationFacts): String {
    val profile = if (facts.profileSpace == 0) when (facts.profileIdc) {
        1 -> "Main"
        2 -> "Main 10"
        3 -> tr("ui.media_technical_details.main_still_picture", "Main Still Picture")
        else -> null
    } else null
    val namedProfile = profile?.let { " ($it)" }.orEmpty()
    val compatibility = "0x%08X".format(java.util.Locale.ROOT, facts.profileCompatibility)
    val tier = if (facts.highTier) tr("ui.media_technical_details.high_tier", "High tier") else tr("ui.media_technical_details.main_tier", "Main tier")
    return tr("ui.media_technical_details.hevc_profile_indication_profile_space_compatibility_leve",
        "HEVC profile indication {profileIdc}{namedProfile} · Profile space {profileSpace} · {tier} · Compatibility {compatibility} · " +
        "Level indication {levelIdc}",
        facts.profileIdc, namedProfile, facts.profileSpace, tier, compatibility, facts.levelIdc)
}

/** Choose one exact completed file before any header is read. */
@Composable
internal fun LocalMediaInspectionPicker(
    source: LocalCompletedMediaFiles, copyOwner: DetailCopyOwner? = null,
    readAllowed: () -> Boolean
) {
    val options = source.inspectableFiles
    if (options.isEmpty()) return
    val currentReadAllowed by rememberUpdatedState(readAllowed)
    var choosing by remember(source) { mutableStateOf(false) }
    var comparing by remember(source) { mutableStateOf(false) }
    var selected by remember(source) { mutableStateOf(options.singleOrNull()) }
    var page by remember(source) { mutableStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (options.size > 1) {
            OutlinedButton(onClick = {
                choosing = false
                comparing = !comparing
            }, enabled = currentReadAllowed(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (comparing) tr("ui.media_technical_details.done_comparing_media_files", "Done comparing media files") else tr("ui.media_technical_details.compare_two_media_files",
                    "Compare two media files"))
            }
            if (comparing) {
                if (currentReadAllowed()) key(source, copyOwner?.generation) {
                    LocalMediaComparison(source, options, copyOwner, currentReadAllowed)
                }
                return@Column
            }
            OutlinedButton(onClick = { choosing = !choosing }, enabled = currentReadAllowed(),
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (choosing) tr("ui.media_technical_details.hide_media_files", "Hide media files") else tr("ui.media_technical_details.choose_file_for_media_details",
                    "Choose file for media details"))
            }
            if (choosing) {
                MediaFileChoices(options, page, onPage = { page = it }, canChoose = { currentReadAllowed() }) { hint ->
                    if (currentReadAllowed()) {
                        selected = hint
                        choosing = false
                    }
                }
            }
        }
        val exact = selected
        if (exact != null && currentReadAllowed()) key(source, exact, copyOwner?.generation) {
            if (options.size > 1) SelectableDetailText(copyOwner, exact) {
                Text(exact.path, style = MaterialTheme.typography.bodyMedium)
            }
            MediaTechnicalDetails(exact.path.substringAfterLast('/'),
                open = { source.open(exact) }, copyOwner = copyOwner, readAllowed = currentReadAllowed,
                relativePathForNaming = exact.path)
        }
    }
}

@Composable
internal fun MediaFileChoices(
    options: List<MediaFileHint>, page: Int, onPage: (Int) -> Unit, labelFor: (MediaFileHint) -> String = { it.path },
    canChoose: (MediaFileHint) -> Boolean, onChoose: (MediaFileHint) -> Unit
) {
    val pageCount = (options.size + MEDIA_PICKER_PAGE_SIZE - 1) / MEDIA_PICKER_PAGE_SIZE
    Text(tr("ui.media_technical_details.media_files_of", "Media files {page} of {pageCount}", page + 1, pageCount))
    options.drop(page * MEDIA_PICKER_PAGE_SIZE).take(MEDIA_PICKER_PAGE_SIZE).forEach { hint ->
        OutlinedButton(onClick = { onChoose(hint) }, enabled = canChoose(hint),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(labelFor(hint))
        }
    }
    if (pageCount > 1) ResponsiveActionGroup(maxColumns = 2) { place ->
        TextButton(onClick = { onPage(page - 1) }, enabled = page > 0, modifier = place) {
            Text(tr("ui.media_technical_details.previous_media_files", "Previous media files"))
        }
        TextButton(onClick = { onPage(page + 1) }, enabled = page + 1 < pageCount,
            modifier = place) { Text(tr("ui.media_technical_details.next_media_files", "Next media files")) }
    }
}

internal suspend fun inspectReviewedMedia(readAllowed: () -> Boolean, open: () -> MediaByteSource?): MediaTechnicalInfo? =
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        fun allowed() = job?.isActive != false && readAllowed()
        if (!allowed()) return@withContext null
        val reviewed = try { open() }
        catch (_: IOException) { null }
        catch (_: SecurityException) { null }
        if (reviewed == null) return@withContext null
        MediaTrackInspector.inspect(reviewed.withReadFence {
            job?.ensureActive()
            check(readAllowed()) { tr("common.media_review_expired", "Media review expired") }
        }).takeIf { allowed() }
    }

private const val MEDIA_PICKER_PAGE_SIZE = 12
internal const val MAX_REPORT_TRACKS = 24

private fun displayedTrack(index: Int, track: MediaTrack): String {
    val kind = when (track.kind) {
        TrackKind.VIDEO -> tr("common.video", "Video")
        TrackKind.AUDIO -> tr("common.audio", "Audio")
        TrackKind.SUBTITLE -> tr("ui.media_technical_details.subtitles", "Subtitles")
        TrackKind.OTHER -> tr("common.other", "Other")
    }
    val colour = track.colour?.let(::colourLine)?.takeIf(String::isNotEmpty)
    return "${index + 1}. $kind — ${trackLine(track)}" + (colour?.let { "\n$it" } ?: "")
}

private fun displayedChapter(chapter: MediaChapter): String {
    val timing = formatChapterTime(chapter.startMs) + (chapter.endMs?.let { " – " + formatChapterTime(it) } ?: "")
    return timing + (chapter.title?.let { " · $it" } ?: "")
}

/**
 * On-demand "Media details" for one completed *local* file (MEDIA-INSPECTION): nothing is read until
 * the user taps Inspect; reading is bounded and header-only; closing the screen cancels it.
 */
@Composable
internal fun MediaTechnicalDetails(
    fileName: String, open: () -> MediaByteSource?, modifier: Modifier = Modifier,
    copyOwner: DetailCopyOwner? = null, readAllowed: () -> Boolean = { true }, relativePathForNaming: String? = null,
    allowFramePreview: Boolean = true,
    previewGrabber: io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.FrameGrabber? = null
) {
    var state by remember(fileName) { mutableStateOf(MediaInspectionState()) }
    var expanded by rememberSaveable(fileName) { mutableStateOf(false) }
    var chaptersExpanded by rememberSaveable(fileName) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val currentReadAllowed by rememberUpdatedState(readAllowed)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.media_details", "Media details"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        val info = state.info
        when {
            state.running -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = tr("ui.media_technical_details.inspecting",
                    "Inspecting") }, strokeWidth = 2.dp)
                Text(tr("ui.media_technical_details.reading_file_headers", "Reading file headers…"), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
            info != null -> {
                val container = listOfNotNull(info.container, info.durationMs?.let(::formatDuration)).joinToString(" · ")
                val summary = container + "\n" + MediaTrackInspector.summary(info)
                val partial = tr("ui.media_technical_details.partial_only_the_readable_headers_were_inspected",
                    "Partial: only the readable headers were inspected.")
                val provenance = tr("ui.media_technical_details.how_determined_headers_parser_v_detected_facts",
                    "How determined: {container} headers, parser v{parserVersion}. Detected facts only; no frames decoded.",
                    info.container, info.parserVersion)
                SelectableDetailText(copyOwner, fileName to info) {
                    Text(summary, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
                }
                if (info.partial) Text(partial, style = MaterialTheme.typography.bodySmall,
                    color = ChunksColors.TextSecondary)
                if (copyOwner != null) {
                    val tracksShown = expanded
                    val chaptersShown = chaptersExpanded
                    val limited = info.tracks.size > MAX_REPORT_TRACKS
                    val report = remember(info, tracksShown, chaptersShown) {
                        val tracks = info.tracks.take(MAX_REPORT_TRACKS)
                        buildList {
                            if (limited) add(tr("ui.media_technical_details.first_of_media_tracks",
                                "First {maxREPORTTRACKS} of {tracksCount} media tracks",
                                MAX_REPORT_TRACKS, info.tracks.size))
                            add(if (limited) container + "\n" + MediaTrackInspector.summary(info.copy(tracks = tracks)) else summary)
                            if (info.partial) add(partial)
                            if (tracksShown) {
                                addAll(tracks.mapIndexed(::displayedTrack))
                                add(provenance)
                            }
                            if (chaptersShown) addAll(info.chapters.map(::displayedChapter))
                        }.joinToString("\n")
                    }
                    val clipboard = rememberInformationClipboard(report, sensitive = true) {
                        copyOwner.current() && currentReadAllowed() && state.info === info &&
                            expanded == tracksShown && chaptersExpanded == chaptersShown
                    }
                    OutlinedButton(onClick = { clipboard.copy(report) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (limited) tr("ui.media_technical_details.copy_media_details_for_the_first_tracks",
                            "Copy media details for the first {maxREPORTTRACKS} tracks",
                            MAX_REPORT_TRACKS)
                            else tr("ui.media_technical_details.copy_displayed_media_details", "Copy displayed media details"))
                    }
                }
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (expanded) tr("ui.media_technical_details.hide_tracks", "Hide tracks") else tr("ui.media_technical_details.show_tracks",
                        "Show {tracksCount} tracks",
                        info.tracks.size))
                }
                if (expanded) Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    info.tracks.forEachIndexed { i, t ->
                        SelectableDetailText(copyOwner, i to t) {
                            Text(displayedTrack(i, t), style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text)
                        }
                    }
                    Text(provenance,
                        style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
                }
                if (info.chapters.isNotEmpty()) {
                    TextButton(onClick = { chaptersExpanded = !chaptersExpanded },
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        val count = info.chapters.size
                        Text(if (chaptersExpanded) tr("ui.media_technical_details.hide_chapters", "Hide chapters") else tr("ui.media_technical_details.show_chapter",
                            "Show {count}{count, plural, one { chapter} other { chapters}}",
                            count))
                    }
                    if (chaptersExpanded) info.chapters.forEachIndexed { index, chapter ->
                        SelectableDetailText(copyOwner, Triple(fileName, info, index)) {
                            Text(displayedChapter(chapter),
                                style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text)
                        }
                    }
                }
                if (allowFramePreview && info.video.isNotEmpty()) key(fileName, info) {
                    VideoPreviewSection(fileName, info.durationMs, open, currentReadAllowed, previewGrabber)
                }
                if (copyOwner != null && relativePathForNaming != null && info.video.isNotEmpty()) {
                    MediaFilenameReview(relativePathForNaming, info, copyOwner) {
                        currentReadAllowed() && state.info === info
                    }
                }
            }
            state.attempted -> Text(tr("ui.media_technical_details.technical_details_unavailable_for_this_file",
                "Technical details unavailable for this file."), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            else -> Text(tr("ui.media_technical_details.reads_only_this_files_container_headers_on",
                "Reads only this file's container headers, on this device."), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        }
        if (!state.running && state.info == null) OutlinedButton(onClick = {
            if (!currentReadAllowed()) return@OutlinedButton
            state = MediaInspectionState(running = true)
            scope.launch {
                val result = inspectReviewedMedia(currentReadAllowed, open)
                state = MediaInspectionState(info = result.takeIf { currentReadAllowed() }, attempted = true)
            }
        }, enabled = currentReadAllowed(), modifier = Modifier.heightIn(min = 48.dp)) { Text(if (state.attempted) tr("common.try_again",
            "Try again") else tr("ui.media_technical_details.inspect_media",
            "Inspect media")) }
    }
}

/**
 * Explicit "Generate preview": one decoded frame of this local video, held only on this screen. Not cached,
 * copied or shared; a preview is not proof of the file's integrity.
 */
@Composable
private fun VideoPreviewSection(fileName: String, durationMs: Long?, open: () -> MediaByteSource?, readAllowed: () -> Boolean,
                                grabber: io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.FrameGrabber?) {
    var preview by remember { mutableStateOf<io.github.gamesbyian.chunks.media.inspection.VideoPreview?>(null) }
    var running by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var progress by remember { mutableStateOf<Float?>(null) }
    val length = durationMs?.takeIf { it in 1..(Long.MAX_VALUE / 1000) }
    val requested = length?.let { ms -> progress?.let { (it.toDouble() * (ms - 1)).toLong().coerceIn(0, ms - 1) } }
    val shown = preview
    if (shown != null && readAllowed()) {
        val image = remember(shown) { shown.frame.asImageBitmap() }
        val at = formatChapterTime(shown.atMs)
        androidx.compose.foundation.Image(image, contentDescription = tr("ui.media_technical_details.preview_frame_from_near",
            "Preview frame from {fileName} near {at}",
            fileName, at),
            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp).clip(RoundedCornerShape(8.dp)))
        Text(tr("ui.media_technical_details.frame_at_the_nearest_available_keyframe_to",
            "Frame at the nearest available keyframe to {at}, decoded on this device from {formatPreviewBytes} of the file. A preview " +
            "only; it does not prove the file is complete or intact.",
            at, formatPreviewBytes(shown.bytesRead)),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (length == null) return
    }
    if (length != null) {
        val position = requested?.let { formatChapterTime(it) } ?: tr("common.automatic", "Automatic")
        Text(tr("ui.media_technical_details.preview_time",
            "Preview time · {position} / {formatChapterTime}",
            position, formatChapterTime(length)))
        io.github.gamesbyian.chunks.ChunksSlider(identity = "preview-time", value = progress ?: 0.1f, onValueChange = { progress = it },
            enabled = !running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                contentDescription = tr("ui.media_technical_details.choose_preview_time", "Choose preview time")
                stateDescription = position
            })
        if (progress != null) OutlinedButton(onClick = { progress = null }, enabled = !running,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.media_technical_details.use_automatic_preview_time",
                "Use automatic preview time")) }
    }
    if (running) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = tr("ui.media_technical_details.decoding_preview",
            "Decoding preview") }, strokeWidth = 2.dp)
        Text(tr("ui.media_technical_details.decoding_one_frame", "Decoding one frame…"), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    } else {
        Text(if (failed) tr("ui.media_technical_details.a_preview_frame_could_not_be_decoded",
            "A preview frame could not be decoded from this file.")
            else tr("ui.media_technical_details.decodes_one_frame_on_this_device_reading",
                "Decodes one frame on this device, reading up to {formatPreviewBytes} of this file.",
                formatPreviewBytes(io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.MAX_READ_BYTES)),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        OutlinedButton(onClick = {
            if (!readAllowed()) return@OutlinedButton
            running = true
            preview = null
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()[Job]
                    val allowed = { job?.isActive != false && readAllowed() }
                    val source = try { open() } catch (_: IOException) { null } catch (_: SecurityException) { null }
                    source?.let { io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.generate(it, durationMs, allowed, grabber, requested) }
                }
                preview = result?.takeIf { readAllowed() }
                failed = result == null
                running = false
            }
        }, enabled = readAllowed(), modifier = Modifier.heightIn(min = 48.dp)) { Text(if (requested != null) tr("ui.media_technical_details.preview_near",
            "Preview near {formatChapterTime}",
            formatChapterTime(requested)) else if (failed) tr("ui.media_technical_details.try_preview_again",
            "Try preview again") else tr("ui.media_technical_details.generate_preview",
            "Generate preview")) }
    }
}

private fun formatPreviewBytes(bytes: Long): String =
    if (bytes >= 1L shl 20) tr("ui.media_technical_details.mib", "{bytes} MiB", (bytes + (1L shl 19)) shr 20) else tr("ui.media_technical_details.kib",
        "{bytes} KiB",
        (bytes + 512) shr 10)

@Composable
private fun MediaFilenameReview(path: String, info: MediaTechnicalInfo, owner: DetailCopyOwner, authorized: () -> Boolean) {
    val current by rememberUpdatedState(authorized)
    val scope = rememberCoroutineScope()
    var report by remember(path, info, owner.generation) { mutableStateOf<String?>(null) }
    var checking by remember(path, info, owner.generation) { mutableStateOf(false) }
    val snapshot = report
    if (snapshot != null && owner.current() && current()) {
        val clipboard = rememberInformationClipboard(owner.generation to snapshot, sensitive = true) {
            report === snapshot && owner.current() && current()
        }
        SelectableInformation(clipboard) { Text(snapshot) }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = { clipboard.copy(snapshot) }, modifier = place) {
                Text(tr("ui.media_technical_details.copy_media_filename_review", "Copy media filename review"))
            }
            OutlinedButton(onClick = { report = null }, modifier = place) {
                Text(tr("ui.media_technical_details.close_filename_review", "Close filename review"))
            }
        }
    } else {
        OutlinedButton(onClick = {
            if (checking || !owner.current() || !current()) return@OutlinedButton
            checking = true
            scope.launch {
                try {
                    val observed = withContext(Dispatchers.Default) { mediaFilenameReviewText(path, info) }
                    if (owner.current() && current()) report = observed
                } finally {
                    checking = false
                }
            }
        }, enabled = !checking && path.length <= 4096 && owner.current() && current(),
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (checking) tr("ui.media_technical_details.reviewing_file_name", "Reviewing file name…") else tr("ui.media_technical_details.review_this_file_name_for_plex",
                "Review this file name for Plex"))
        }
    }
}

internal fun mediaFilenameReviewText(path: String, info: MediaTechnicalInfo): String {
    val finding = PlexNameAnalyzer.analyze(path)
    val tags = MediaNameInterpreter.interpret(path).spans.filter { it.kind == MediaNameSpanKind.RELEASE_TECHNICAL }
    return buildList {
        add(tr("ui.media_technical_details.file_name", "File name · {raw}", finding.raw))
        if (tags.isNotEmpty()) add(tr("ui.media_technical_details.filename_tags",
            "Filename tags · {tags}",
            tags.joinToString(", ") { it.literal }))
        info.video.take(4).forEachIndexed { index, track ->
            val dimensions = if (track.width != null && track.height != null) "${track.width}×${track.height}" else null
            val facts = listOfNotNull(track.codec, dimensions)
            if (facts.isNotEmpty()) add(tr("ui.media_technical_details.video_header",
                "Video {index} header · {facts}",
                index + 1, facts.joinToString(" · ")))
        }
        if (info.partial) add(tr("ui.media_technical_details.only_readable_headers_were_inspected", "Only readable headers were inspected."))
        add(finding.bucket.label)
        if (finding.changed) add(tr("ui.media_technical_details.suggested_file_name", "Suggested file name · {proposed}", finding.proposed))
        addAll(finding.reasons.map { it.message })
    }.joinToString("\n")
}
