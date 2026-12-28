package io.github.gamesbyian.chunks.media.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.media.ChunksMedia
import io.github.gamesbyian.chunks.media.LocalTransferMediaController
import io.github.gamesbyian.chunks.media.MediaFileHint
import io.github.gamesbyian.chunks.media.MediaPrivacySettings
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.artwork.ArtworkBytesPolicy
import io.github.gamesbyian.chunks.media.providers.TmdbProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Identification modal of one transfer. Hosts pass only identity and the original torrent name. */
@Composable
internal fun TransferIdentificationDialog(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                                          onDismiss: () -> Unit) {
    io.github.gamesbyian.chunks.ChunksModal("Identification", onDismiss, footer = {
        io.github.gamesbyian.chunks.Button(onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(io.github.gamesbyian.chunks.ChunksSemantics.MODAL_APPLY)) { Text("Done") }
    }) { place ->
        TransferMediaIdentifyRoute(key, originalName, files, place.verticalScroll(rememberScrollState()).padding(14.dp))
    }
}

/** Identification content wired to [ChunksMedia]; all state lives there. */
@Composable
fun TransferMediaIdentifyRoute(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                               modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val media = remember(context) { ChunksMedia.get(context) }
    val controller = LocalTransferMediaController.current ?: media.controller
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    var settings by remember { mutableStateOf(MediaPrivacySettings()) }
    val scope = rememberCoroutineScope()
    var ruleVersion by remember { mutableStateOf(0) }
    LaunchedEffect(media) { settings = withContext(Dispatchers.IO) { media.loadSettings() } }
    val shown = remember(key) { java.util.concurrent.atomic.AtomicBoolean(true) }
    androidx.compose.runtime.DisposableEffect(key) { shown.set(true); onDispose { shown.set(false) } }

    var refreshing by remember(key, state.match?.ref) { mutableStateOf(false) }
    var refreshMessage by remember(key, state.match?.ref) { mutableStateOf<String?>(null) }
    var refreshAnswered by remember(key, state.match?.ref) { mutableStateOf(false) }
    val canRefresh = remember(state.assignment, settings) { controller.canRefreshDetails(key) }
    // What was reviewed stays valid only while the same transfers may be shown. Applying also needs this visit.
    val visible = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision
    val foreground = io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision
    val policy = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    fun currentReview() = shown.get() && visible == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision &&
        foreground == io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision &&
        policy == io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision
    val chosen = state.assignment
    val related = remember(key, chosen, visible, foreground, policy) { controller.relatedForChoice(key) }
    val assignmentRevision by controller.assignmentRevision.collectAsState()
    val groups = remember(key, chosen, visible, foreground, policy, assignmentRevision) { controller.imageGroups(key) }
    var savedGroups by remember(key) { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(groups, assignmentRevision) {
        if (groups.isNotEmpty()) savedGroups = withContext(Dispatchers.IO) { controller.groupImages().map { it.group.ref.id }.toSet() }
    }
    MediaIdentifyPanel(state, settings,
        onEnableLookup = {
            scope.launch {
                settings = withContext(Dispatchers.IO) {
                    media.loadSettings().copy(onlineLookupConsent = true).also { media.updateSettings(it) }
                }
            }
        },
        onLookup = { controller.lookup(key) },
        onSearch = { kind, text, year -> controller.search(key, kind, text, year) },
        onChoose = { controller.choose(key, it) },
        onReset = { controller.reset(key) },
        modifier = modifier,
        thumbnail = { controller.candidateThumbnail(key, it) },
        related = related,
        groupImages = groups.map { it to controller.groupPreview(key, it) },
        savedGroups = savedGroups,
        onApplyGroupImage = { group, reviewed, targets ->
            controller.applyImageToGroup(key, group, targets, reviewed, chosen, ::currentReview)
        },
        onSaveGroupImage = { group -> controller.saveGroupImage(key, group) },
        relatedKept = remember(key, chosen, visible, foreground, policy) { controller.relatedKeptCount(key) },
        onApplyToRelated = { targets, withPoster ->
            controller.applyChoiceTo(key, targets, withPoster, related, chosen, ::currentReview)
        },
        onSaveRule = { seasonOnly -> controller.saveRuleFrom(key, seasonOnly); ruleVersion++ },
        ruleSummary = remember(state.assignment, ruleVersion) { controller.ruleFor(key)?.let { r ->
            (r.season?.let { "Future season $it transfers" } ?: "Future transfers with this name") + " use “${r.candidate.title}”" +
                (ruleImageNames(r)?.let { " with your chosen $it." } ?: ".") } },
        onRemoveRule = { controller.ruleFor(key)?.let { controller.removeRule(it.id) }; ruleVersion++ },
        onRefreshDetails = if (canRefresh && !refreshAnswered) ({
            refreshing = true
            scope.launch {
                val outcome = controller.refreshDetails(key)
                refreshAnswered = outcome != null
                refreshMessage = when (outcome) {
                    true -> "Details updated."
                    false -> "No newer details were found."
                    null -> "Could not reach ${state.match?.attribution?.providerName ?: "the provider"} right now. Try again later."
                }
                refreshing = false
            }
        }) else null,
        refreshingDetails = refreshing, refreshDetailsMessage = refreshMessage,
        onDetailFocus = controller::setDetailFocus,
        onSquareCrop = { controller.setSquareCrop(key, it) },
        appliedUndoCount = remember(key, assignmentRevision, state.assignment, visible, foreground, policy) { controller.appliedUndoCount(key) },
        onUndoApplied = { controller.undoApplied(key, ::currentReview) },
        onUndo = if (remember(state.assignment) { controller.canUndo(key) }) ({ controller.undo(key) }) else null)
}

/**
 * The Artwork modal of one transfer. The controller owns the open picker, so its results, the selection and an
 * image being added stay while another app is in front. Leaving it for good ends its reads and changes nothing.
 */
@Composable
internal fun TransferArtworkDialog(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                                   /** Reads a completed *local* file from this transfer (bounded); null when unavailable (e.g. remote). */
                                   readLocalFile: ((MediaFileHint) -> ByteArray?)? = null,
                                   /** Opens a completed *local* file for bounded random-access reads; null when unavailable. */
                                   openLocalFile: ((MediaFileHint) -> io.github.gamesbyian.chunks.media.inspection.MediaByteSource?)? = null,
                                   onDismiss: () -> Unit) {
    val context = LocalContext.current
    val controller = LocalTransferMediaController.current ?: remember(context) { ChunksMedia.get(context).controller }
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    LaunchedEffect(key, files, openLocalFile != null) { if (openLocalFile != null) controller.inspectLocalAudio(key, files, openLocalFile) }
    // Asked for after this screen may show the transfer, so the picker's first read is already authorized.
    var picker by remember(controller, key) { mutableStateOf<io.github.gamesbyian.chunks.media.ArtworkPicker?>(null) }
    androidx.compose.runtime.DisposableEffect(controller, key) {
        picker = controller.openArtworkPicker(key)
        onDispose { if (context.activity()?.isChangingConfigurations != true) picker?.let(controller::closeArtworkPicker) }
    }
    val open = picker ?: return
    val shown by open.state.collectAsState()
    val scope = rememberCoroutineScope()
    // The read belongs to the picker, not to this screen: it goes on while the photo picker is in front.
    val devicePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) controller.addImageToPicker(open, "Your image") {
            withContext(Dispatchers.IO) { readBounded(context, uri, ArtworkBytesPolicy.MAX_BYTES + 1) }
        }
    }
    val cover = remember(files) { io.github.gamesbyian.chunks.media.LocalCoverFinder.pick(files) }
    val video = remember(files) { files.filter { it.path.substringAfterLast('.').lowercase() in VIDEO_FRAME_EXTENSIONS }
        .maxByOrNull { it.sizeBytes ?: 0L } }
    val own = buildList {
        add(OwnImageSource("From device") { devicePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
        state.embeddedTags?.picture?.let { bytes -> add(OwnImageSource("Cover in the files") {
            controller.addImageToPicker(open, "This transfer's files") { bytes } }) }
        if (cover != null && readLocalFile != null) add(OwnImageSource(cover.path.substringAfterLast('/').take(24)) {
            controller.addImageToPicker(open, "This transfer's files") { withContext(Dispatchers.IO) { readLocalFile(cover) } } })
        if (video != null && openLocalFile != null) add(OwnImageSource("Video frame") {
            controller.addImageToPicker(open, "Video frame") { withContext(Dispatchers.IO) { videoFrameImage(video, openLocalFile) { !open.closed } } } })
    }
    ArtworkPickerDialog(shown, state.assignment, open::choose, own, onImageLink = { controller.addLinkToPicker(open, it) },
        onDismiss = onDismiss, onApply = { scope.launch { if (controller.applyPicker(open)) onDismiss() } })
}

private tailrec fun Context.activity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.activity()
    else -> null
}

private val VIDEO_FRAME_EXTENSIONS = setOf("mkv", "mp4", "m4v", "webm", "mov")

/** One informative frame of [file] as JPEG bytes for a user image, read through the bounded local source; null on failure. */
private suspend fun videoFrameImage(file: MediaFileHint,
                                    open: (MediaFileHint) -> io.github.gamesbyian.chunks.media.inspection.MediaByteSource?,
                                    stillShown: () -> Boolean): ByteArray? {
    val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
    val allowed = { job?.isActive != false && stillShown() }
    if (!allowed()) return null
    val duration = try { open(file)?.let { io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector.inspect(it)?.durationMs } }
        catch (_: java.io.IOException) { null } catch (_: SecurityException) { null }
    val source = try { open(file) } catch (_: java.io.IOException) { null } catch (_: SecurityException) { null } ?: return null
    val preview = io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.generate(source, duration, allowed) ?: return null
    return java.io.ByteArrayOutputStream().use { out ->
        if (preview.frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)) out.toByteArray() else null
    }
}

/** Detail header block wired to [ChunksMedia]; loads the wide image on demand. */
@Composable
fun TransferMediaSummaryRoute(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                              modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val controller = LocalTransferMediaController.current ?: remember(context) { ChunksMedia.get(context).controller }
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    MediaMetadataSummary(state, modifier, onRequestBanner = { controller.requestBanner(key) })
}

@Composable
internal fun TransferMediaDetailsRoute(key: MediaTransferKey, originalName: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val controller = LocalTransferMediaController.current ?: remember(context) { ChunksMedia.get(context).controller }
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, controller = controller)
    MediaDetailsDisclosure(state, modifier)
}

/** Options → Media artwork & info, wired to [ChunksMedia]. */
@Composable
fun MediaSettingsRoute(modifier: Modifier = Modifier, showHeading: Boolean = true) {
    val context = LocalContext.current
    val media = remember(context) { ChunksMedia.get(context) }
    var loaded by remember { mutableStateOf<MediaPrivacySettings?>(null) }
    var summary by remember { mutableStateOf("") }
    var keySet by remember { mutableStateOf(false) }
    var generation by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(media, generation) {
        withContext(Dispatchers.IO) {
            loaded = media.loadSettings()
            summary = media.cacheSummary()
            keySet = media.settingsStore.tmdbCredential()?.let { TmdbProvider.isPlausibleCredential(it) } == true
        }
    }
    // Render nothing editable until stored preferences are loaded, so no default can overwrite them.
    val settings = loaded ?: return
    MediaPrivacySettingsPanel(settings, media.providers.map { it.info },
        configured = { id -> id == TmdbProvider.ID && keySet },
        onChange = { next ->
            loaded = next
            scope.launch(Dispatchers.IO) { media.updateSettings(next) }
        },
        onSetProviderKey = { id, value -> scope.launch(Dispatchers.IO) { media.setProviderKey(id, value); generation++ } },
        cacheSummary = summary,
        onClearData = { scope.launch { media.clearAllMediaData().join(); generation++ } },
        modifier = modifier, showHeading = showHeading)
    var rules by remember { mutableStateOf<List<io.github.gamesbyian.chunks.media.MediaAssignmentRule>?>(null) }
    var groupRules by remember { mutableStateOf<List<io.github.gamesbyian.chunks.media.MediaGroupImageRule>>(emptyList()) }
    var rulesRevision by remember { mutableStateOf(0) }
    LaunchedEffect(media, generation, rulesRevision) {
        withContext(Dispatchers.IO) { rules = media.controller.rules(); groupRules = media.controller.groupImages() }
    }
    SavedMediaRulesList(rules, modifier) { rule ->
        scope.launch { withContext(Dispatchers.IO) { media.controller.removeRuleNow(rule.id) }; rulesRevision++ }
    }
    if (groupRules.isNotEmpty()) SavedGroupImagesList(groupRules, modifier) { rule ->
        scope.launch { withContext(Dispatchers.IO) { media.controller.removeGroupImageNow(rule.group.ref.id) }; rulesRevision++ }
    }
}

/** Reads at most [limit] bytes; an over-limit image is passed on and rejected by the size policy. */
private fun readBounded(context: Context, uri: Uri, limit: Int): ByteArray? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (out.size() < limit) {
            val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
}.getOrNull()
