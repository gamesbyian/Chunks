package io.github.gamesbyian.chunks.media.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

/**
 * Complete identification surface for one transfer, ready for a details screen, sheet or route.
 * Hosts pass only identity and the original torrent name; all state lives in [ChunksMedia].
 */
@Composable
fun TransferMediaIdentifyRoute(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                               modifier: Modifier = Modifier,
                               artworkOnly: Boolean = false,
                               /** Reads a completed *local* file from this transfer (bounded); null when unavailable (e.g. remote). */
                               readLocalFile: ((MediaFileHint) -> ByteArray?)? = null,
                               /** Opens a completed *local* file for bounded random-access tag reads; null when unavailable. */
                               openLocalFile: ((MediaFileHint) -> io.github.gamesbyian.chunks.media.inspection.MediaByteSource?)? = null) {
    val context = LocalContext.current
    val media = remember(context) { ChunksMedia.get(context) }
    val controller = LocalTransferMediaController.current ?: media.controller
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    var settings by remember { mutableStateOf(MediaPrivacySettings()) }
    val scope = rememberCoroutineScope()
    var ruleVersion by remember { mutableStateOf(0) }
    val localCover = remember(files) { io.github.gamesbyian.chunks.media.LocalCoverFinder.pick(files) }
    // The main feature: the largest video file of the transfer.
    val mainVideo = remember(files) { files.filter { it.path.substringAfterLast('.').lowercase() in VIDEO_FRAME_EXTENSIONS }
        .maxByOrNull { it.sizeBytes ?: 0L } }
    var framing by remember(key) { mutableStateOf(false) }
    // A decode outlives nothing: leaving this transfer's chooser ends reading and drops the frame.
    val shown = remember(key) { java.util.concurrent.atomic.AtomicBoolean(true) }
    androidx.compose.runtime.DisposableEffect(key) { shown.set(true); onDispose { shown.set(false) } }
    var frameMessage by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(media) { settings = withContext(Dispatchers.IO) { media.loadSettings() } }
    LaunchedEffect(key, files, openLocalFile != null) { if (openLocalFile != null) controller.inspectLocalAudio(key, files, openLocalFile) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val bytes = withContext(Dispatchers.IO) { readBounded(context, uri, ArtworkBytesPolicy.MAX_BYTES + 1) }
            if (bytes != null) controller.importUserImage(key, bytes)
        }
    }

    // Gallery state belongs to the match on screen; a different match starts closed.
    var alternatives by remember(key, state.match?.ref) { mutableStateOf<List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>?>(null) }
    var alternativesLoading by remember(key, state.match?.ref) { mutableStateOf(false) }
    var posters by remember(key, state.match?.ref) { mutableStateOf<List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>?>(null) }
    var postersLoading by remember(key, state.match?.ref) { mutableStateOf(false) }
    var banners by remember(key, state.match?.ref) { mutableStateOf<List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>?>(null) }
    var bannersLoading by remember(key, state.match?.ref) { mutableStateOf(false) }
    var findingMore by remember(key, state.match?.ref) { mutableStateOf(false) }
    var moreMessage by remember(key, state.match?.ref) { mutableStateOf<String?>(null) }
    val canFindMore = remember(state.assignment, settings) { controller.canFindMoreImages(key) }
    var refreshing by remember(key, state.match?.ref) { mutableStateOf(false) }
    var refreshMessage by remember(key, state.match?.ref) { mutableStateOf<String?>(null) }
    var refreshAnswered by remember(key, state.match?.ref) { mutableStateOf(false) }
    var moreAnswered by remember(key, state.match?.ref) { mutableStateOf(false) }
    val canRefresh = remember(state.assignment, settings) { controller.canRefreshDetails(key) }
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
    MediaIdentifyPanel(state, settings, artworkOnly = artworkOnly,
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
        onUseCategoryArt = { controller.useCategoryArt(key, it) },
        onReset = { controller.reset(key) },
        modifier = modifier,
        onPickImage = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onRemoveImage = { controller.removeUserImage(key) },
        onImageUrl = { controller.importImageUrl(key, it) },
        localCoverName = localCover?.path?.substringAfterLast('/')?.takeIf { readLocalFile != null },
        related = related,
        groupImages = groups.map { it to controller.groupPreview(key, it) },
        savedGroups = savedGroups,
        onApplyGroupImage = { group, reviewed, targets ->
            controller.applyImageToGroup(key, group, targets, reviewed, chosen, ::currentReview)
        },
        onSaveGroupImage = { group -> controller.saveGroupImage(key, group) },
        relatedKept = remember(key, chosen, visible, foreground, policy) { controller.relatedKeptCount(key) },
        onUseEmbeddedArt = state.embeddedTags?.picture?.let { pic -> { controller.importUserImage(key, pic) } },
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
        onFindMoreImages = if (canFindMore && !moreAnswered) ({
            findingMore = true
            scope.launch {
                val added = controller.findMoreImages(key)
                moreAnswered = added != null
                moreMessage = when {
                    added == null -> "Could not reach ${state.match?.attribution?.providerName ?: "the provider"} right now. Try again later."
                    added > 0 -> "Found $added more image" + (if (added == 1) "" else "s") + ". Choose from the galleries below."
                    else -> "No more images were found."
                }
                // Galleries already open show the new images straight away.
                if (added != null && added > 0) {
                    if (alternatives != null) alternatives = controller.alternatives(key, 16)
                    if (posters != null) posters = controller.posterAlternatives(key, 16)
                    if (banners != null) banners = controller.bannerAlternatives(key, 16)
                }
                findingMore = false
            }
        }) else null,
        findingMoreImages = findingMore, moreImagesMessage = moreMessage,
        onLoadAlternatives = {
            alternativesLoading = true
            scope.launch { alternatives = controller.alternatives(key, 16); alternativesLoading = false }
        },
        alternatives = alternatives, alternativesLoading = alternativesLoading,
        onChooseAlternative = { controller.chooseAlternative(key, it) },
        onLoadPosters = {
            postersLoading = true
            scope.launch { posters = controller.posterAlternatives(key, 16); postersLoading = false }
        },
        posters = posters, postersLoading = postersLoading,
        onChoosePoster = { controller.choosePoster(key, it) },
        onLoadBanners = {
            bannersLoading = true
            scope.launch { banners = controller.bannerAlternatives(key, 16); bannersLoading = false }
        },
        banners = banners, bannersLoading = bannersLoading,
        onChooseBanner = { controller.chooseBanner(key, it) },
        onRemoveBanner = { controller.removeBanner(key) },
        onDetailFocus = controller::setDetailFocus,
        onSquareCrop = { controller.setSquareCrop(key, it) },
        appliedUndoCount = controller.assignmentRevision.collectAsState().value.let { rev -> remember(key, rev, state.assignment, visible, foreground, policy) { controller.appliedUndoCount(key) } },
        onUndoApplied = { controller.undoApplied(key, ::currentReview) },
        onUndo = if (remember(state.assignment) { controller.canUndo(key) }) ({ controller.undo(key) }) else null,
        onUseVideoFrame = if (mainVideo != null && openLocalFile != null) ({
            framing = true
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { videoFrameImage(mainVideo, openLocalFile) { shown.get() } }
                if (bytes != null && shown.get()) controller.importUserImage(key, bytes)
                frameMessage = if (bytes != null) null else "A frame could not be decoded from ${mainVideo.path.substringAfterLast('/')}."
                framing = false
            }
        }) else null,
        videoFrameBusy = framing, videoFrameMessage = frameMessage,
        onUseLocalCover = localCover?.takeIf { readLocalFile != null }?.let { cover -> {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { runCatching { readLocalFile!!(cover) }.getOrNull() }
                if (bytes != null) controller.importUserImage(key, bytes)
            }
        } })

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

/** Detail header block wired to [ChunksMedia]; loads the poster role for the header on demand. */
@Composable
fun TransferMediaSummaryRoute(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                              onChange: () -> Unit, modifier: Modifier = Modifier, showChangeAction: Boolean = true) {
    val context = LocalContext.current
    val controller = LocalTransferMediaController.current ?: remember(context) { ChunksMedia.get(context).controller }
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    MediaMetadataSummary(state, onChange, modifier, showChangeAction = showChangeAction, onRequestPoster = { controller.requestPoster(key) },
        onRequestBanner = { controller.requestBanner(key) })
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
