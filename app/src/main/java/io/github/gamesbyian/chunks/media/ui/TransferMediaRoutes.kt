package io.github.gamesbyian.chunks.media.ui

import io.github.gamesbyian.chunks.media.inspection.withReadFence
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import io.github.gamesbyian.chunks.ProviderDocumentRead
import io.github.gamesbyian.chunks.rpc.readAtMost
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
import io.github.gamesbyian.chunks.l10n.tr

/** The Identification modal of one transfer. Hosts pass only identity and the original torrent name. */
@Composable
internal fun TransferIdentificationDialog(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                                          onDismiss: () -> Unit) {
    io.github.gamesbyian.chunks.ChunksModal(tr("common.identification", "Identification"), onDismiss, footer = {
        io.github.gamesbyian.chunks.Button(onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(io.github.gamesbyian.chunks.ChunksSemantics.MODAL_APPLY)) { Text(tr("common.done",
                "Done")) }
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
    val loadedSettings by media.observedSettings.collectAsState()
    val settings = loadedSettings ?: MediaPrivacySettings()
    val scope = rememberCoroutineScope()
    var ruleVersion by remember { mutableStateOf(0) }
    LaunchedEffect(media) { withContext(Dispatchers.IO) { media.loadSettings() } }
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
    Column(modifier) {
        UnsavedMediaSettingsNotice(media)
        MediaIdentifyPanel(state, settings,
            onEnableLookup = {
                scope.launch { media.enableOnlineLookup() }
            },
            onLookup = { controller.lookup(key) },
            onSearch = { kind, text, year -> controller.search(key, kind, text, year) },
            onChoose = { controller.choose(key, it) },
            onReset = { controller.reset(key) },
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
                (r.season?.let { tr("ui.transfer_media_routes.future_season_transfers", "Future season {value} transfers", it) } ?: tr("ui.transfer_media_routes.future_transfers_with_this_name",
                    "Future transfers with this name")) + " use “${r.candidate.title}”" +
                    (ruleImageNames(r)?.let { tr("ui.transfer_media_routes.with_your_chosen", " with your chosen {value}.", it) } ?: ".") } },
            onRemoveRule = { controller.ruleFor(key)?.let { controller.removeRule(it.id) }; ruleVersion++ },
            onRefreshDetails = if (canRefresh && !refreshAnswered) ({
                refreshing = true
                scope.launch {
                    val outcome = controller.refreshDetails(key)
                    refreshAnswered = outcome != null
                    refreshMessage = when (outcome) {
                        true -> tr("ui.transfer_media_routes.details_updated", "Details updated.")
                        false -> tr("ui.transfer_media_routes.no_newer_details_were_found", "No newer details were found.")
                        null -> tr("ui.transfer_media_routes.could_not_reach_right_now_try_again",
                            "Could not reach {providerName} right now. Try again later.",
                            state.match?.attribution?.providerName ?: tr("ui.transfer_media_routes.the_provider",
                            "the provider"))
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
    LaunchedEffect(key, files, openLocalFile != null) { if (openLocalFile != null) controller.inspectLocalEmbeddedMedia(key, files, openLocalFile) }
    // Asked for after this screen may show the transfer, so the picker's first read is already authorized.
    val activity = LocalActivity.current
    var picker by remember(controller, key) { mutableStateOf<io.github.gamesbyian.chunks.media.ArtworkPicker?>(null) }
    androidx.compose.runtime.DisposableEffect(controller, key) {
        picker = controller.openArtworkPicker(key)
        onDispose { if (activity?.isChangingConfigurations != true) picker?.let(controller::closeArtworkPicker) }
    }
    val open = picker ?: return
    val shown by open.state.collectAsState()
    val scope = rememberCoroutineScope()
    // The read belongs to the picker, not to this screen: it goes on while the photo picker is in front.
    val devicePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) controller.addImageToPicker(open, tr("common.your_image", "Your image")) {
            ProviderDocumentRead.read<ByteArray?>(context.contentResolver, uri, { null }, { null }) { input, read ->
                input.readAtMost(ArtworkBytesPolicy.MAX_BYTES + 1, read.checkActive)
            }
        }
    }
    val cover = remember(files) { io.github.gamesbyian.chunks.media.LocalCoverFinder.pick(files) }
    val video = remember(files) { files.filter { it.path.substringAfterLast('.').lowercase() in VIDEO_FRAME_EXTENSIONS }
        .maxByOrNull { it.sizeBytes ?: 0L } }
    val own = buildList {
        add(OwnImageSource(tr("ui.transfer_media_routes.from_device", "From device")) { devicePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
        state.embeddedTags?.picture?.let { bytes -> add(OwnImageSource(tr("ui.transfer_media_routes.cover_in_the_files",
            "Cover in the files")) {
            controller.addImageToPicker(open, tr("ui.transfer_media_routes.this_transfers_files", "This transfer's files")) { bytes } }) }
        if (cover != null && readLocalFile != null) add(OwnImageSource(cover.path.substringAfterLast('/').take(24)) {
            controller.addImageToPicker(open, tr("ui.transfer_media_routes.this_transfers_files", "This transfer's files")) { withContext(Dispatchers.IO) { readLocalFile(cover) } } })
        if (video != null && openLocalFile != null) add(OwnImageSource(tr("ui.transfer_media_routes.video_frame", "Video frame")) {
            controller.addImageToPicker(open, tr("ui.transfer_media_routes.video_frame", "Video frame")) { withContext(Dispatchers.IO) { videoFrameImage(video, openLocalFile) { !open.closed } } } })
        if (activity != null) add(OwnImageSource(tr("agent.artwork", "Ask Your Agent for a cover")) {
            io.github.gamesbyian.chunks.AgentHelp.problem(io.github.gamesbyian.chunks.AgentHelp.artwork(activity))?.let(open::say) })
    }
    ArtworkPickerDialog(shown, state.assignment, open::choose, own, onImageLink = { controller.addLinkToPicker(open, it) },
        onDismiss = onDismiss, onApply = { scope.launch { if (controller.applyPicker(open)) onDismiss() } })
}

private val VIDEO_FRAME_EXTENSIONS = setOf("mkv", "mp4", "m4v", "webm", "mov")

/** One informative frame of [file] as JPEG bytes for a user image, read through the bounded local source; null on failure. */
private suspend fun videoFrameImage(file: MediaFileHint,
                                    open: (MediaFileHint) -> io.github.gamesbyian.chunks.media.inspection.MediaByteSource?,
                                    stillShown: () -> Boolean): ByteArray? {
    val job = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
    val allowed = { job?.isActive != false && stillShown() }
    if (!allowed()) return null
    val source = try { open(file) } catch (_: java.io.IOException) { null } catch (_: SecurityException) { null } ?: return null
    val duration = try {
        io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector.inspect(source.withReadFence {
            if (!allowed()) throw java.io.IOException(tr("ui.transfer_media_routes.artwork_review_expired", "Artwork review expired"))
        })?.durationMs
    } catch (_: java.io.IOException) { null } catch (_: SecurityException) { null }
    val preview = io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame.generate(source, duration, allowed) ?: return null
    return try {
        java.io.ByteArrayOutputStream().use { out ->
            if (preview.frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)) out.toByteArray() else null
        }
    } finally {
        preview.frame.recycle()
    }
}

/** Detail header block wired to [ChunksMedia]; loads the wide image on demand. */
@Composable
fun TransferMediaSummaryRoute(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                              modifier: Modifier = Modifier, summary: (@Composable (media: @Composable () -> Unit) -> Unit)? = null,
                              artwork: (@Composable () -> Unit)? = null,
                              onEditArtwork: (() -> Unit)? = null, visibleName: String? = null) {
    val context = LocalContext.current
    val controller = LocalTransferMediaController.current ?: remember(context) { ChunksMedia.get(context).controller }
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    MediaMetadataSummary(state, modifier, onRequestBanner = { controller.requestBanner(key) }, summary = summary, artwork = artwork,
        onEditArtwork = onEditArtwork, visibleName = visibleName)
}

/** Storage did not confirm the last change. Anything it turned off stays off now, but a restart would bring it back. */
@Composable
internal fun UnsavedMediaSettingsNotice(media: ChunksMedia, onSaved: () -> Unit = {}) {
    val unsaved by media.settingsUnsaved.collectAsState()
    if (!unsaved) return
    val scope = rememberCoroutineScope()
    var trying by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("ui.transfer_media_routes.the_last_lookup_or_artwork_change_could",
            "The last lookup or artwork change could not be saved. Anything it turned on is still off. Anything it turned off or " +
            "removed stays that way until Chunks closes, and would then come back."),
            color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton({
            trying = true
            scope.launch { try { if (media.retryUnsavedSettings()) onSaved() } finally { trying = false } }
        }, Modifier.heightIn(min = 48.dp), enabled = !trying) {
            Text(tr("ui.transfer_media_routes.save_this_change_again", "Save this change again"))
        }
    }
}

/** Options → Media artwork & info, wired to [ChunksMedia]. */
@Composable
fun MediaSettingsRoute(modifier: Modifier = Modifier, showHeading: Boolean = true) {
    val context = LocalContext.current
    val media = remember(context) { ChunksMedia.get(context) }
    val loaded by media.observedSettings.collectAsState()
    var summary by remember { mutableStateOf("") }
    val storageMessage by media.controller.assignmentStorageMessage.collectAsState()
    var keySet by remember { mutableStateOf(false) }
    var keyForThisRunOnly by remember { mutableStateOf(false) }
    var generation by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(media, generation) {
        withContext(Dispatchers.IO) {
            media.loadSettings()
            summary = media.cacheSummary()
            keySet = media.settingsStore.tmdbCredential()?.let { TmdbProvider.isPlausibleCredential(it) } == true
        }
    }
    // Render nothing editable until stored preferences are loaded, so no default can overwrite them.
    val settings = loaded ?: return
    UnsavedMediaSettingsNotice(media) { generation++ }
    if (keyForThisRunOnly) Text(tr("ui.transfer_media_routes.this_device_could_not_store_the_key",
        "This device could not store the key securely, so it works only until Chunks closes."),
        modifier.semantics { liveRegion = LiveRegionMode.Polite })
    MediaPrivacySettingsPanel(settings, media.providers.map { it.info },
        configured = { id -> id == TmdbProvider.ID && keySet },
        onChange = { media.submitOptionsSettings(it) },
        onSetProviderKey = { id, value -> scope.launch(Dispatchers.IO) {
            val saved = media.setProviderKey(id, value)
            keyForThisRunOnly = value != null && !saved && !media.settingsUnsaved.value
            generation++
        } },
        cacheSummary = storageMessage ?: summary,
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
