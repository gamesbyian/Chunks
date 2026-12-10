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
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import kotlinx.coroutines.CancellationException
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
    val settings by controller.presentation.collectAsState()
    val assignmentRevision by controller.assignmentRevision.collectAsState()
    val relatedAvailability by controller.relatedAvailability.collectAsState()
    val privacyRevision = TransferPrivacyPolicyStore.revision
    val lifecycleRevision = TransferPrivacyRuntime.lifecycleRevision
    var relatedFeedback by remember(key, state.match?.ref, privacyRevision, lifecycleRevision) { mutableStateOf<String?>(null) }
    var applyingRelated by remember(key, state.match?.ref) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var ruleVersion by remember { mutableStateOf(0) }
    val localCover = remember(files) { io.github.gamesbyian.chunks.media.LocalCoverFinder.pick(files) }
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
    MediaIdentifyPanel(state, settings, artworkOnly = artworkOnly,
        onEnableLookup = {
            scope.launch(Dispatchers.IO) {
                media.updateSettings(media.loadSettings().copy(onlineLookupConsent = true))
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
        related = remember(state.assignment, assignmentRevision, relatedAvailability, privacyRevision, lifecycleRevision) {
            controller.relatedForChoice(key)
        },
        relatedFeedback = relatedFeedback,
        relatedApplying = applyingRelated,
        onUseEmbeddedArt = state.embeddedTags?.picture?.let { pic -> { controller.importUserImage(key, pic) } },
        onApplyToRelated = { targets ->
            if (!applyingRelated) {
                applyingRelated = true
                val reviewed = state.assignment
                scope.launch {
                    try {
                        val count = controller.applyChoiceTo(key, reviewed, targets)
                        if (TransferPrivacyPolicyStore.revision == privacyRevision && TransferPrivacyRuntime.lifecycleRevision == lifecycleRevision) {
                            relatedFeedback = if (count == 0) "No transfers changed. Review the current matches."
                            else "Updated the display for $count related ${if (count == 1) "transfer" else "transfers"}."
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        relatedFeedback = "The related artwork change could not be confirmed."
                    } finally { applyingRelated = false }
                }
            }
        },
        onSaveRule = { controller.saveRuleFrom(key); ruleVersion++ },
        ruleSummary = remember(state.assignment, ruleVersion) { controller.ruleFor(key)?.let { "Future transfers with this name use “${it.candidate.title}”." } },
        onRemoveRule = { controller.ruleFor(key)?.let { controller.removeRule(it.id) }; ruleVersion++ },
        onLoadAlternatives = {
            alternativesLoading = true
            scope.launch { alternatives = controller.alternatives(key); alternativesLoading = false }
        },
        alternatives = alternatives, alternativesLoading = alternativesLoading,
        onChooseAlternative = { controller.chooseAlternative(key, it) },
        onLoadPosters = {
            postersLoading = true
            scope.launch { posters = controller.posterAlternatives(key); postersLoading = false }
        },
        posters = posters, postersLoading = postersLoading,
        onChoosePoster = { controller.choosePoster(key, it) },
        onLoadBanners = {
            bannersLoading = true
            scope.launch {
                banners = controller.bannerAlternatives(key)
                bannersLoading = false
            }
        },
        banners = banners, bannersLoading = bannersLoading,
        onChooseBanner = { controller.chooseBanner(key, it) },
        onUseLocalCover = localCover?.takeIf { readLocalFile != null }?.let { cover -> {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { runCatching { readLocalFile!!(cover) }.getOrNull() }
                if (bytes != null) controller.importUserImage(key, bytes)
            }
        } })

}

/** Detail header block wired to [ChunksMedia]; loads the poster role for the header on demand. */
@Composable
fun TransferMediaSummaryRoute(key: MediaTransferKey, originalName: String, files: List<MediaFileHint> = emptyList(),
                              onChange: () -> Unit, modifier: Modifier = Modifier, showChangeAction: Boolean = true) {
    val context = LocalContext.current
    val controller = LocalTransferMediaController.current ?: remember(context) { ChunksMedia.get(context).controller }
    val state by io.github.gamesbyian.chunks.media.rememberTransferMedia(key, originalName, files, controller)
    MediaMetadataSummary(state, onChange, modifier, showChangeAction = showChangeAction,
        onRequestPoster = { controller.requestPoster(key) }, onRequestBanner = { controller.requestBanner(key) })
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
