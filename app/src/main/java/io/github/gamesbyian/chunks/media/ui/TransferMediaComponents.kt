package io.github.gamesbyian.chunks.media.ui

import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import io.github.gamesbyian.chunks.SecurePasswordInput
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import io.github.gamesbyian.chunks.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import io.github.gamesbyian.chunks.ChunksSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.media.TileFocus
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.media.MediaAssignmentState
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaPrivacySettings
import io.github.gamesbyian.chunks.media.MediaProviderInfo
import io.github.gamesbyian.chunks.media.ProviderAttempt
import io.github.gamesbyian.chunks.media.TransferMediaUiState
import io.github.gamesbyian.chunks.media.preferredArtworkRole
import io.github.gamesbyian.chunks.media.artworkBounds
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.providerOn

/**
 * Aspect-preserving transfer artwork: real art only for a confident automatic match or a user choice,
 * otherwise bundled category art. Callers reserve the tile bounds before image loading. Decorative by
 * default (the transfer name is the label); pass [description] to expose it to TalkBack.
 */
@Composable
fun TransferMediaArtwork(state: TransferMediaUiState, size: Dp, modifier: Modifier = Modifier,
                         showArtwork: Boolean = true, description: String? = null,
                         width: Dp = size, height: Dp = size) {
    val shape = RoundedCornerShape(8.dp)
    val bitmap = state.artwork?.takeIf { showArtwork && state.mayShowRealArt }
    val crop = state.assignment?.squareCrop
    val semantics = if (description != null) Modifier.semantics { contentDescription = description } else Modifier.clearAndSetSemantics {}
    Box(modifier.size(width, height).then(semantics), contentAlignment = Alignment.Center) {
        if (bitmap != null && crop != null) {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            val side = minOf(width, height)
            val bias = TileFocus.percent(crop) / 50f - 1f
            Image(image, contentDescription = null, contentScale = ContentScale.Crop,
                alignment = if (bitmap.width > bitmap.height) BiasAbsoluteAlignment(bias, 0f) else BiasAbsoluteAlignment(0f, bias),
                modifier = Modifier.size(side).clip(shape).border(1.dp, ChunksColors.Outline.copy(alpha = 0.6f), shape))
        } else if (bitmap != null) {
            val image = remember(bitmap) { bitmap.asImageBitmap() }
            val fitted = artworkBounds(bitmap.width, bitmap.height, width.value, height.value)
            Image(image, contentDescription = null, contentScale = ContentScale.Fit,
                modifier = Modifier.size(fitted.first.dp, fitted.second.dp).clip(shape).border(1.dp, ChunksColors.Outline.copy(alpha = 0.6f), shape))
        } else {
            MediaCategoryTile(state.displayKind, size, width = width, height = height)
        }
    }
}

/** Honest provenance label for the current assignment. */
@Composable
fun MediaStateChip(state: MediaAssignmentState, modifier: Modifier = Modifier) {
    val color = when (state) {
        MediaAssignmentState.CHOSEN_BY_USER, MediaAssignmentState.CATEGORY_ART_BY_USER -> ChunksColors.Green
        MediaAssignmentState.AUTOMATIC -> ChunksColors.Cyan
        MediaAssignmentState.SUGGESTED -> ChunksColors.Yellow
        MediaAssignmentState.COULDNT_IDENTIFY, MediaAssignmentState.NOT_LOOKED_UP -> ChunksColors.Outline
    }
    Text(state.label, modifier.border(1.dp, color, RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
        color = ChunksColors.Text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
}

/** Facts read from the transfer name itself (edition, episode range), labelled as such. */
internal fun recognizedFacts(state: TransferMediaUiState): String? {
    val r = state.recognition
    val parts = buildList {
        addAll(r.editions)
        if (r.season != null && r.episode != null && r.lastEpisode != null) add("S%02dE%02d–E%02d".format(r.season, r.episode, r.lastEpisode))
        if (r.kind == MediaKind.TV_SEASON && r.season != null && r.episode == null)
            add(r.lastSeason?.let { "Seasons ${r.season}–$it pack" } ?: "Season ${r.season} pack")
        if (r.kind == MediaKind.TV_EPISODE && r.season == null) r.absoluteEpisode?.let { add("Episode $it") }
        r.yearRange?.let { add("${it.first}–${it.last} collection") }
        if ("multi-work-pack" in r.ambiguities) add("Several works")
        r.volume?.let { add("Volume $it") }
        r.issue?.let { add("Issue #$it") }
        r.issueDate?.let { add("Issue of $it") }
    }
    return if (parts.isEmpty()) null else "From name: " + parts.joinToString(" · ")
}

internal fun candidateSubtitle(c: MediaCandidate): String = listOfNotNull(
    c.kind.label,
    c.year?.toString(),
    if (c.season != null && c.episode != null) "S%02dE%02d".format(c.season, c.episode) else c.season?.let { "Season $it" },
    c.episodeTitle?.let { "“$it”" },
    c.creators.take(2).joinToString(", ").ifEmpty { null }
).joinToString(" · ")

/**
 * Detail header block: larger art, identified title, provenance chip, attribution and one obvious
 * "Change" action. The raw transfer name is shown by the host separately and is never replaced.
 */
@Composable
fun MediaMetadataSummary(state: TransferMediaUiState, onChange: () -> Unit, modifier: Modifier = Modifier,
                         showArtwork: Boolean = true, onRequestPoster: (() -> Unit)? = null,
                         showChangeAction: Boolean = true, onRequestBanner: (() -> Unit)? = null) {
    val match = state.match
    // A verified work can gain a same-identity poster later (e.g. another provider
    // recovered after a cooldown). Key the effect by the eligible poster sources
    // as well as identity, or already-open Details never requests that new image.
    val posterUrls = match?.artwork
        ?.filter { it.role == io.github.gamesbyian.chunks.media.ArtworkRole.POSTER &&
            (it.season == null || it.season == match?.season) }
        ?.map { it.url } ?: emptyList()
    if (onRequestPoster != null) androidx.compose.runtime.LaunchedEffect(
            match?.ref, posterUrls, state.userArtwork, state.poster == null, showArtwork) {
        if (showArtwork && state.mayShowRealArt && posterUrls.isNotEmpty() &&
            state.userArtwork == null && state.poster == null &&
            (state.displayKind.preferredArtworkRole == io.github.gamesbyian.chunks.media.ArtworkRole.POSTER ||
                state.assignment?.userPosterUrl != null)) onRequestPoster()
    }
    val bannerUrl = state.assignment?.userBannerUrl
    if (onRequestBanner != null) androidx.compose.runtime.LaunchedEffect(match?.ref, bannerUrl, state.banner == null, showArtwork) {
        if (showArtwork && state.mayShowRealArt && bannerUrl != null && state.banner == null) onRequestBanner()
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    // The entire chosen banner is visible unless this transfer has a saved focus.
    state.banner?.takeIf { showArtwork && state.mayShowRealArt && bannerUrl != null }?.let { MediaDetailBanner(it, state.assignment?.bannerFocus) }
    // Narrow screen with large text: art above the words, so the title is not squeezed beside it.
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    val stacked = maxWidth < 360.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
    val content: @Composable () -> Unit = {
        val usePoster = state.assignment?.userPosterUrl != null ||
            state.displayKind.preferredArtworkRole == io.github.gamesbyian.chunks.media.ArtworkRole.POSTER
        val artwork = (state.userArtwork?.let { state.artwork } ?: state.poster?.takeIf { usePoster } ?: state.artwork)
            ?.takeIf { showArtwork && state.mayShowRealArt }
        if (artwork != null) {
            val image = remember(artwork) { artwork.asImageBitmap() }
            val focus = state.assignment?.posterFocus?.takeIf { state.userArtwork == null &&
                state.poster === artwork && state.loadedPosterUrl != null && state.loadedPosterUrl == state.assignment?.userPosterUrl }
            val bounds = if (focus == null) artworkBounds(artwork.width, artwork.height, 96f, 144f) else 96f to 144f
            Image(image, contentDescription = null, contentScale = if (focus == null) ContentScale.Fit else ContentScale.Crop,
                alignment = detailAlignment(artwork, 2f / 3f, focus),
                modifier = Modifier.size(bounds.first.dp, bounds.second.dp).clearAndSetSemantics {})
        } else TransferMediaArtwork(state, 96.dp, showArtwork = showArtwork)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (match != null) {
                // C1: the identified title and facts can be selected and copied (e.g. to search elsewhere).
                val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(match, sensitive = true) { true }
                io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(match.title, style = MaterialTheme.typography.titleMedium, color = ChunksColors.Text, fontWeight = FontWeight.Bold,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(candidateSubtitle(match), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                    }
                }
            } else {
                val r = state.recognition
                Text(r.title?.let { "Looks like: $it" } ?: "Not identified", style = MaterialTheme.typography.titleSmall,
                    color = ChunksColors.Text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                // "Transfer" (unknown kind) says nothing; show only facts that were recognized.
                listOfNotNull(state.displayKind.takeIf { it != MediaKind.UNKNOWN }?.label, r.year?.toString(),
                    if (r.season != null && r.episode != null) "S%02dE%02d".format(r.season, r.episode) else null)
                    .joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                    }
            }
            if (match == null && state.recognition.title != null &&
                state.state == MediaAssignmentState.NOT_LOOKED_UP) {
                // Filename parsing is useful offline, but is never a verified provider identity.
                Text("Recognized from filename · unverified",
                    style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
            } else MediaStateChip(state.state)
            state.automaticMessage?.let { reason ->
                Text(reason, style = MaterialTheme.typography.bodySmall,
                    color = ChunksColors.TextSecondary)
            }
            recognizedFacts(state)?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
            }
            match?.let {
                val art = state.artworkSource?.provider?.takeIf { p -> p != it.ref.provider }
                Text("Source: ${it.attribution.providerName}" + (art?.let { " · art: $it" } ?: "") +
                    (state.artworkSource?.credit?.let { c -> " · image: $c" } ?: ""),
                    style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
                MatchLinks(it)
            }
            if (showChangeAction) TextButton(onClick = onChange, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Edit identification")
            }
        }
    }
    if (stacked) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) { content() }
    }
    match?.let { MediaMatchFacts(it) }
    }
}

/** Spoken image facts the provider states: ", 1000×1500, English" (size, language), or nothing. */
internal fun imageFacts(c: io.github.gamesbyian.chunks.media.ArtworkCandidate): String = listOfNotNull(
    if (c.width != null && c.height != null) "${c.width}×${c.height}" else null,
    c.language?.takeIf { it.matches(Regex("[a-z]{2}")) }?.let { java.util.Locale(it).getDisplayLanguage(java.util.Locale.ENGLISH).takeIf { n -> n.isNotBlank() && n != it } }
).joinToString("") { ", $it" }

private val PROVIDER_PAGE_HOSTS = setOf("www.tvmaze.com", "www.themoviedb.org", "musicbrainz.org", "openlibrary.org",
    "www.wikidata.org", "anilist.co")

/**
 * Pages about this identity the user can open in their browser: the provider's own page (its link-back)
 * and the IMDb title the provider states. Exact HTTPS hosts only; never for adult content.
 */
internal fun matchLinks(m: MediaCandidate): List<Pair<String, String>> {
    if (m.kind == MediaKind.ADULT) return emptyList()
    val page = m.attribution.pageUrl?.takeIf { u ->
        runCatching { java.net.URI(u) }.getOrNull()?.let { it.scheme == "https" && it.host in PROVIDER_PAGE_HOSTS && it.userInfo == null && it.port == -1 } == true
    }?.let { "Open on ${m.attribution.providerName}" to it }
    val imdb = m.crossReferences.firstOrNull { it.provider == "imdb" && it.entityType == "title" && it.externalId.matches(Regex("tt\\d{5,10}")) }
        ?.let { "Open on IMDb" to "https://www.imdb.com/title/${it.externalId}/" }
    return listOfNotNull(page, imdb)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MatchLinks(m: MediaCandidate) {
    val links = remember(m) { matchLinks(m) }
    if (links.isEmpty()) return
    val context = androidx.compose.ui.platform.LocalContext.current
    var unavailable by rememberSaveable(m.ref) { mutableStateOf(false) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        links.forEach { (label, url) ->
            TextButton(onClick = {
                unavailable = try {
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                        .addCategory(android.content.Intent.CATEGORY_BROWSABLE))
                    false
                } catch (_: android.content.ActivityNotFoundException) { true } catch (_: SecurityException) { true }
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
        }
    }
    if (unavailable) Text("No browser is available to open this page.", style = MaterialTheme.typography.bodySmall,
        color = ChunksColors.TextSecondary)
}

/** What the user chose for this transfer's look, in words ("detail poster, banner and tile crop"); null when nothing. */
internal fun chosenImageNames(a: io.github.gamesbyian.chunks.media.TransferMediaAssignment?): String? {
    val parts = listOfNotNull(a?.userPosterUrl?.let { if (a.posterFocus != null) "cropped detail poster" else "detail poster" },
        a?.userBannerUrl?.let { if (a.bannerFocus != null) "cropped banner" else "banner" },
        "tile crop".takeIf { a?.squareCrop != null })
    return when (parts.size) { 0 -> null; 1 -> parts[0]; else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last() }
}

/** The look choices a future-arrival rule carries, in words; null when none. */
internal fun ruleImageNames(r: io.github.gamesbyian.chunks.media.MediaAssignmentRule): String? = chosenImageNames(
    io.github.gamesbyian.chunks.media.TransferMediaAssignment(io.github.gamesbyian.chunks.media.MediaTransferKey("rule|" + r.id),
        io.github.gamesbyian.chunks.media.MediaAssignmentState.CHOSEN_BY_USER,
        userPosterUrl = r.posterUrl, userBannerUrl = r.bannerUrl, squareCrop = r.squareCrop,
        posterFocus = r.posterFocus, bannerFocus = r.bannerFocus))

/** Provider-stated facts about a confirmed match, as short labelled lines (no inference from names). */
internal fun matchFactLines(m: MediaCandidate): List<String> = buildList {
    m.franchise?.let { add("Part of: ${it.name}") }
    fun names(vararg prefixes: String) = m.creatorRefs.filter { r -> prefixes.any { r.id.startsWith(it) } }
        .map { it.name }.distinct()
    // TMDB/TVmaze writing credits on an episode belong to that episode; AniList/Wikidata ones to the whole work.
    val episodeOnly = m.kind == MediaKind.TV_EPISODE
    names("tmdb:writer:", "tvmaze:person:").takeIf { it.isNotEmpty() && episodeOnly }
        ?.let { add("Episode written by: " + it.take(3).joinToString(", ")) }
    (if (episodeOnly) names("wikidata:writer:", "anilist:writer:") else names("tmdb:writer:", "tvmaze:person:", "wikidata:writer:", "anilist:writer:"))
        .takeIf { it.isNotEmpty() }?.let { add("Written by: " + it.take(3).joinToString(", ")) }
    names("openlibrary:author:").takeIf { it.isNotEmpty() }?.let { add("By: " + it.take(3).joinToString(", ")) }
    names("wikidata:about-artist:").takeIf { it.isNotEmpty() }?.let { add("About: " + it.joinToString(", ")) }
    (names("wikidata:topic:") - names("wikidata:about-artist:").toSet()).takeIf { it.isNotEmpty() }
        ?.let { add("Subjects: " + it.joinToString(", ")) }
    names("wikidata:universe:").takeIf { it.isNotEmpty() }?.let { add("Set in: " + it.joinToString(", ")) }
    names("wikidata:character:").takeIf { it.isNotEmpty() }?.let { add("Characters: " + it.joinToString(", ")) }
    names("tmdb:director:", "tvmaze:director:", "wikidata:director:").takeIf { it.isNotEmpty() }?.let {
        add((if (episodeOnly) "Episode directed by " else "Directed by ") + it.take(3).joinToString(", "))
    }
    names("tmdb:composer:").takeIf { it.isNotEmpty() }?.let {
        add((if (episodeOnly) "Episode score by " else "Original score by ") + it.take(3).joinToString(", "))
    }
    names("wikidata:score-credit:", "wikidata:composer:", "wikidata:tmdb-composer:").takeIf { it.isNotEmpty() }?.let { add("Composed by " + it.take(3).joinToString(", ")) }
    names("wikidata:performance-credit:", "wikidata:performer:").takeIf { it.isNotEmpty() }?.let { add("Performed by: " + it.take(4).joinToString(", ")) }
    names("tmdb:cast:", "tvmaze:cast:", "wikidata:cast:").takeIf { it.isNotEmpty() }?.let { add("Starring: " + it.take(4).joinToString(", ")) }
    m.genres.takeIf { it.isNotEmpty() }?.let { add("Genres: " + it.take(4).joinToString(", ")) }
}

@Composable
private fun MediaMatchFacts(m: MediaCandidate) {
    val lines = remember(m) { matchFactLines(m) }
    val overview = m.overview?.trim()?.takeIf { it.isNotEmpty() }
    if (lines.isEmpty() && overview == null) return
    val identity = m.ref
    var expanded by rememberSaveable(identity.provider, identity.entityType, identity.externalId) { mutableStateOf(false) }
    val long = (overview?.length ?: 0) > 240
    val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(m, sensitive = true) { true }
    Column(Modifier.fillMaxWidth().testTag("media-match-facts")) {
        // C1: media descriptions support native selection; the expand control stays outside it.
        io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (line in lines) Text(line, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                if (overview != null) Text(overview, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text,
                    maxLines = if (expanded || !long) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
            }
        }
        if (long) TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (expanded) "Show less" else "Show full summary")
        }
    }
}

@Composable
private fun MediaDetailBanner(banner: android.graphics.Bitmap, focus: Int?) {
    val image = remember(banner) { banner.asImageBitmap() }
    Image(image, contentDescription = null, contentScale = if (focus == null) ContentScale.Fit else ContentScale.Crop,
        alignment = detailAlignment(banner, 3f, focus),
        modifier = Modifier.widthIn(max = if (focus != null) 540.dp else androidx.compose.ui.unit.Dp.Infinity)
            .fillMaxWidth().heightIn(max = 180.dp)
            .aspectRatio(if (focus != null) 3f else banner.width.toFloat() / banner.height, matchHeightConstraintsFirst = false)
            .clip(RoundedCornerShape(12.dp)).testTag("media-detail-banner").clearAndSetSemantics {})
}

/** Explicit, isolated identification/correction surface. Every action is local presentation only. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MediaIdentifyPanel(
    state: TransferMediaUiState,
    settings: MediaPrivacySettings,
    onEnableLookup: () -> Unit,
    onLookup: () -> Unit,
    onSearch: (kind: MediaKind, text: String, year: Int?) -> Unit,
    onChoose: (MediaCandidate) -> Unit,
    onUseCategoryArt: (MediaKind) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    artworkOnly: Boolean = false,
    /** Opens the system Photo Picker; null hides the option. Works with online lookup off. */
    onPickImage: (() -> Unit)? = null,
    onRemoveImage: (() -> Unit)? = null,
    /** Explicit image-link import; null hides the field. */
    onImageUrl: ((String) -> Unit)? = null,
    /** Name of a cover file found in this transfer's own completed files; null hides the option. */
    localCoverName: String? = null,
    onUseLocalCover: (() -> Unit)? = null,
    /** Decodes one frame of this transfer's main local video and uses it as the transfer's image; null when unavailable. */
    onUseVideoFrame: (() -> Unit)? = null,
    videoFrameBusy: Boolean = false,
    videoFrameMessage: String? = null,
    /** Shown when [TransferMediaUiState.embeddedTags] carries a picture. */
    onUseEmbeddedArt: (() -> Unit)? = null,
    /** Preview of other transfers that could share this choice; empty hides the section. */
    related: List<io.github.gamesbyian.chunks.media.TransferMediaController.RelatedCandidate> = emptyList(),
    /** Artists, authors or film series that can share this transfer's own image, each with its preview. */
    groupImages: List<Pair<io.github.gamesbyian.chunks.media.MediaImageGroup, io.github.gamesbyian.chunks.media.TransferMediaController.GroupPreview>> = emptyList(),
    savedGroups: Set<String> = emptySet(),
    onApplyGroupImage: ((io.github.gamesbyian.chunks.media.MediaImageGroup,
        io.github.gamesbyian.chunks.media.TransferMediaController.GroupPreview, List<MediaTransferKey>) -> Unit)? = null,
    onSaveGroupImage: ((io.github.gamesbyian.chunks.media.MediaImageGroup) -> Unit)? = null,
    /** Same-named transfers the user already set themselves, which Apply to related leaves alone. */
    relatedKept: Int = 0,
    onApplyToRelated: ((List<MediaTransferKey>, Boolean) -> Unit)? = null,
    /** "Also use this for future transfers named …" (saves a removable rule). */
    /** Argument: true limits the rule to this TV season. */
    onSaveRule: ((Boolean) -> Unit)? = null,
    /** A saved rule that matches this transfer, with its removal action. */
    ruleSummary: String? = null,
    onRemoveRule: (() -> Unit)? = null,
    /** Refreshes the match's provider details on request; null hides the action. */
    onRefreshDetails: (() -> Unit)? = null,
    refreshingDetails: Boolean = false,
    refreshDetailsMessage: String? = null,
    /** Asks the match's provider for more images on request; null hides the action. */
    onFindMoreImages: (() -> Unit)? = null,
    findingMoreImages: Boolean = false,
    /** Outcome of the last "Find more images" request, if any. */
    moreImagesMessage: String? = null,
    /** Loads the current match's other images on request; null hides the gallery. */
    onLoadAlternatives: (() -> Unit)? = null,
    /** Null until requested; empty when none could be shown. */
    alternatives: List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>? = null,
    alternativesLoading: Boolean = false,
    onChooseAlternative: ((io.github.gamesbyian.chunks.media.ArtworkCandidate) -> Unit)? = null,
    /** Loads the match's poster/cover images for the detail header on request; null hides that gallery. */
    onLoadPosters: (() -> Unit)? = null,
    posters: List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>? = null,
    postersLoading: Boolean = false,
    onChoosePoster: ((io.github.gamesbyian.chunks.media.ArtworkCandidate) -> Unit)? = null,
    /** Loads the match's wide banner images on request; null hides that gallery. */
    onLoadBanners: (() -> Unit)? = null,
    banners: List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>? = null,
    bannersLoading: Boolean = false,
    onChooseBanner: ((io.github.gamesbyian.chunks.media.ArtworkCandidate) -> Unit)? = null,
    onRemoveBanner: (() -> Unit)? = null,
    /** Reverts the last explicit change on this transfer; null when nothing can be undone. */
    onUndo: (() -> Unit)? = null,
    /** List tile fit (null) or square fill at a TileFocus position; null hides the choice. */
    onSquareCrop: ((Int?) -> Unit)? = null,
    onDetailFocus: ((io.github.gamesbyian.chunks.media.TransferMediaAssignment, io.github.gamesbyian.chunks.media.ArtworkRole, Int?) -> Unit)? = null,
    /** Transfers the latest Apply to related can still restore, and the action; 0 hides it. */
    appliedUndoCount: Int = 0,
    onUndoApplied: (() -> Unit)? = null
) {
    var showWhy by rememberSaveable { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (artworkOnly) "Choose artwork" else "Identify this transfer", style = MaterialTheme.typography.titleMedium, color = ChunksColors.Text,
            modifier = Modifier.semantics { heading() })
        Text("Changes only how Chunks shows this transfer. Files, torrent data and names are never changed.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        MediaMetadataSummaryCompact(state)

        if (!artworkOnly) {
        if (!settings.onlineLookupConsent) {
            ConsentCard(onEnableLookup)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onLookup, enabled = !state.busy && state.recognition.kind != MediaKind.ADULT,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(if (state.assignment == null) "Look up online" else "Look up again") }
                if (state.busy) CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Looking up" }, strokeWidth = 2.dp)
            }
        }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text,
            modifier = Modifier.semantics { stateDescription = it }) }

        val suggestions = state.searchResults ?: state.assignment?.suggestions?.takeIf { state.state == MediaAssignmentState.SUGGESTED || it.isNotEmpty() }
        if (!suggestions.isNullOrEmpty()) {
            Text(if (state.searchResults != null) "Search results" else "Possible matches", style = MaterialTheme.typography.titleSmall,
                color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
            CandidateList(suggestions, selected = state.assignment?.displayMatch, onChoose = onChoose)
        }

        if (state.state == MediaAssignmentState.CHOSEN_BY_USER && state.assignment?.stateBeforeImage != MediaAssignmentState.AUTOMATIC &&
            state.match != null && related.isNotEmpty() && onApplyToRelated != null)
            ApplyToRelated(related, state.recognition.season.takeIf { state.match?.kind?.isTv == true },
                chosenImages = chosenImageNames(state.assignment), kept = relatedKept, onApply = onApplyToRelated)

        if (appliedUndoCount > 0 && onUndoApplied != null)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Applied to $appliedUndoCount related transfer" + (if (appliedUndoCount == 1) "." else "s."),
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, modifier = Modifier.weight(1f))
                TextButton(onClick = onUndoApplied, modifier = Modifier.heightIn(min = 48.dp)) { Text("Undo apply") }
            }

        if (state.state == MediaAssignmentState.CHOSEN_BY_USER && state.assignment?.stateBeforeImage != MediaAssignmentState.AUTOMATIC &&
            state.match != null && onSaveRule != null && ruleSummary == null)
            FutureRuleOffer(state.recognition.season.takeIf { state.match?.kind?.isTv == true }, onSaveRule)
        if (ruleSummary != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ruleSummary, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, modifier = Modifier.weight(1f))
            if (onRemoveRule != null) TextButton(onClick = onRemoveRule, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove rule") }
        }

        } // Identification controls remain independent of the artwork chooser.
        val match = state.match
        if (match != null && state.displayKind != MediaKind.ADULT && (onRefreshDetails != null || refreshDetailsMessage != null)) {
            if (onRefreshDetails != null) OutlinedButton(onClick = onRefreshDetails, enabled = !refreshingDetails, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (refreshingDetails) "Refreshing details…" else "Refresh details from ${match.attribution.providerName}")
            }
            if (refreshDetailsMessage != null) Text(refreshDetailsMessage, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        }
        if (match != null && state.displayKind != MediaKind.ADULT && (onFindMoreImages != null || moreImagesMessage != null))
            MoreImagesAction(match.attribution.providerName, onFindMoreImages, findingMoreImages, moreImagesMessage)
        if (match != null && onLoadAlternatives != null && onChooseAlternative != null &&
            state.displayKind != MediaKind.ADULT && match.artwork.distinctBy { it.url }.size > 1) {
            Text("Other images for this match", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text,
                modifier = Modifier.semantics { heading() })
            when {
                alternatives == null -> OutlinedButton(onClick = onLoadAlternatives, enabled = !alternativesLoading,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (alternativesLoading) "Loading images…" else "Show other images")
                }
                alternatives.isEmpty() -> Text("No other images can be shown right now (offline, downloads off or none cached).",
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    alternatives.forEachIndexed { i, alt ->
                        val selected = state.userArtwork == alt.candidate
                        val image = remember(alt.bitmap) { alt.bitmap.asImageBitmap() }
                        Image(image, contentDescription = null, contentScale = ContentScale.Fit,
                            modifier = Modifier.size(72.dp).clip(RoundedCornerShape(12.dp))
                                .border(if (selected) 3.dp else 1.dp, if (selected) ChunksColors.Green else ChunksColors.Outline, RoundedCornerShape(12.dp))
                                .selectable(selected, role = Role.RadioButton) { onChooseAlternative(alt.candidate) }
                                .semantics { contentDescription = "Image ${i + 1} of ${alternatives.size} from ${match.attribution.providerName}${imageFacts(alt.candidate)}" })
                    }
                }
            }
        }

        val posterMatch = state.assignment?.displayMatch
        if (posterMatch != null && onLoadPosters != null && onChoosePoster != null && state.userArtwork == null &&
            state.displayKind != MediaKind.ADULT &&
            posterMatch.artwork.filter { it.role == io.github.gamesbyian.chunks.media.ArtworkRole.POSTER &&
                (it.season == null || it.season == posterMatch.season) }.distinctBy { it.url }.size > 1) {
            Text("Detail poster", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text,
                modifier = Modifier.semantics { heading() })
            Text("Shown at the top of details. List tiles keep their own image.",
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            when {
                posters == null -> OutlinedButton(onClick = onLoadPosters, enabled = !postersLoading,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (postersLoading) "Loading posters…" else "Show posters")
                }
                posters.isEmpty() -> Text("No posters can be shown right now (offline, downloads off or none cached).",
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    posters.forEachIndexed { i, alt ->
                        val selected = state.assignment?.userPosterUrl == alt.candidate.url
                        val image = remember(alt.bitmap) { alt.bitmap.asImageBitmap() }
                        Image(image, contentDescription = null, contentScale = ContentScale.Fit,
                            modifier = Modifier.size(width = 72.dp, height = 108.dp).clip(RoundedCornerShape(8.dp))
                                .border(if (selected) 3.dp else 1.dp, if (selected) ChunksColors.Green else ChunksColors.Outline, RoundedCornerShape(8.dp))
                                .selectable(selected, role = Role.RadioButton) { onChoosePoster(alt.candidate) }
                                .semantics { contentDescription = "Poster ${i + 1} of ${posters.size} from ${posterMatch.attribution.providerName}${imageFacts(alt.candidate)}" })
                    }
                }
            }
        }

        BannerChooser(state, onLoadBanners, banners, bannersLoading, onChooseBanner, onRemoveBanner)

        if (onDetailFocus != null && settings.showArtwork && state.mayShowRealArt && state.displayKind != MediaKind.ADULT) {
            state.assignment?.let { a ->
                if (a.userBannerUrl != null) state.banner?.let { bitmap ->
                    DetailFocusChooser("banner", bitmap, 3f, a.bannerFocus) {
                        onDetailFocus(a, io.github.gamesbyian.chunks.media.ArtworkRole.BANNER, it)
                    }
                }
                if (a.userPosterUrl != null && state.loadedPosterUrl == a.userPosterUrl && state.userArtwork == null) state.poster?.let { bitmap ->
                    DetailFocusChooser("poster", bitmap, 2f / 3f, a.posterFocus) {
                        onDetailFocus(a, io.github.gamesbyian.chunks.media.ArtworkRole.POSTER, it)
                    }
                }
            }
        }
        val tileArt = state.artwork
        if (onSquareCrop != null && tileArt != null && state.mayShowRealArt && state.assignment != null &&
            state.displayKind != MediaKind.ADULT) SquareCropChooser(state, tileArt.width > tileArt.height, onSquareCrop)

        if (!artworkOnly && settings.onlineLookupConsent) ManualSearch(state, onSearch)

        if (onPickImage != null) {
            Text("Your own image", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
            // Wraps, so both actions stay whole at 320dp and 200% text.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = onPickImage, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Choose image from device…") }
                if (state.userArtwork != null && onRemoveImage != null)
                    TextButton(onClick = onRemoveImage, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove my image") }
            }
            if (state.userArtwork != null && onApplyGroupImage != null && onSaveGroupImage != null) groupImages.forEach { (group, preview) ->
                GroupImageOffer(group, preview, group.ref.id in savedGroups, { onApplyGroupImage(group, preview, it) }) { onSaveGroupImage(group) }
            }
            if (state.embeddedTags?.picture != null && onUseEmbeddedArt != null)
                OutlinedButton(onClick = onUseEmbeddedArt, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (state.embeddedTags?.video == true) "Use the video's attached cover" else when (state.embeddedTags?.format) {
                        io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.COMIC_INFO -> "Use the comic's cover page"
                        io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.EPUB -> "Use the book's cover"
                        io.github.gamesbyian.chunks.media.inspection.EmbeddedTagFormat.MATROSKA -> "Use the video's attached cover"
                        else -> "Use album art from the files"
                    })
                }
            if (localCoverName != null && onUseLocalCover != null)
                OutlinedButton(onClick = onUseLocalCover, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Use $localCoverName from this transfer", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            if (onUseVideoFrame != null) {
                OutlinedButton(onClick = onUseVideoFrame, enabled = !state.busy && !videoFrameBusy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (videoFrameBusy) "Decoding a frame…" else "Use a frame from the video")
                }
                Text(videoFrameMessage ?: "Decodes one frame of the main video on this device; you can undo it.",
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            }
            if (onImageUrl != null) ImageUrlField(state.busy, onImageUrl)
        }

        Text("Or use built-in art", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        // Choices widen with the text size and labels may wrap, so "Movie" or "TV series" stays readable at 200%.
        val choiceWidth = (72f * androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceIn(1f, 1.85f)).dp
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            categoryChoices.forEach { kind ->
                val selected = state.assignment?.categoryOverride == kind && state.state == MediaAssignmentState.CATEGORY_ART_BY_USER
                Column(Modifier.width(choiceWidth).clip(RoundedCornerShape(12.dp))
                    .selectable(selected, role = Role.RadioButton) { onUseCategoryArt(kind) }
                    .border(if (selected) 2.dp else 0.dp, if (selected) ChunksColors.Green else ChunksColors.Background, RoundedCornerShape(12.dp))
                    .padding(4.dp).semantics { contentDescription = "Use ${kind.label} art" },
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    MediaCategoryTile(kind, 56.dp, showLabel = false)
                    Text(kind.label, style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (onUndo != null) TextButton(onClick = onUndo, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Undo last change") }
            OutlinedButton(onClick = onReset, enabled = state.assignment != null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Reset to automatic") }
            if (state.assignment?.attempts?.isNotEmpty() == true) TextButton(onClick = { showWhy = !showWhy }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (showWhy) "Hide details" else "Why this result?")
            }
        }
        if (showWhy) AttemptList(state.assignment?.attempts ?: emptyList(), state.recognition.evidence)
    }
}

/** Independent wide banner role for the detail header: chosen explicitly, removable on its own. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BannerChooser(
    state: TransferMediaUiState,
    onLoad: (() -> Unit)?,
    banners: List<io.github.gamesbyian.chunks.media.TransferMediaController.ArtworkAlternative>?,
    loading: Boolean,
    onChoose: ((io.github.gamesbyian.chunks.media.ArtworkCandidate) -> Unit)?,
    onRemove: (() -> Unit)?
) {
    val match = state.assignment?.displayMatch ?: return
    if (onLoad == null || onChoose == null || state.displayKind == MediaKind.ADULT) return
    val chosenUrl = state.assignment.userBannerUrl
    val available = match.artwork.any { it.role == io.github.gamesbyian.chunks.media.ArtworkRole.BANNER &&
        (it.season == null || it.season == match.season) }
    if (!available && chosenUrl == null) return
    Text("Detail banner", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text,
        modifier = Modifier.semantics { heading() })
    Text(if (chosenUrl != null) "A wide image you chose is shown at the top of details."
        else "Optional wide image for the top of details. List tiles and the poster keep their own images.",
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    when {
        banners == null -> OutlinedButton(onClick = onLoad, enabled = !loading, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (loading) "Loading banners…" else "Show banners")
        }
        banners.isEmpty() -> Text("No banners can be shown right now (offline, downloads off or none cached).",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        else -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            banners.forEachIndexed { i, alt ->
                val selected = chosenUrl == alt.candidate.url
                val image = remember(alt.bitmap) { alt.bitmap.asImageBitmap() }
                Image(image, contentDescription = null, contentScale = ContentScale.Fit,
                    modifier = Modifier.size(width = 144.dp, height = 81.dp).clip(RoundedCornerShape(8.dp))
                        .border(if (selected) 3.dp else 1.dp, if (selected) ChunksColors.Green else ChunksColors.Outline, RoundedCornerShape(8.dp))
                        .selectable(selected, role = Role.RadioButton) { onChoose(alt.candidate) }
                        .semantics { contentDescription = "Banner ${i + 1} of ${banners.size} from ${match.attribution.providerName}${imageFacts(alt.candidate)}" })
            }
        }
    }
    if (chosenUrl != null && onRemove != null)
        TextButton(onClick = onRemove, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove banner") }
}

@Composable
private fun MoreImagesAction(provider: String, onFind: (() -> Unit)?, busy: Boolean, message: String?) {
    if (onFind != null) OutlinedButton(onClick = onFind, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (busy) "Finding images…" else "Find more images from $provider")
    }
    if (message != null) Text(message, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    else if (onFind != null) Text("Asks $provider once for this match's other posters and wide images. Nothing changes until you pick one.",
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SquareCropChooser(state: TransferMediaUiState, wide: Boolean, onChoose: (Int?) -> Unit) {
    val current = state.assignment?.squareCrop
    Text("List tile", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
    Text("Show the whole image, or fill a square tile and choose which part stays in view.",
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    val options = listOf(null to "Whole image", -1 to (if (wide) "Fill, left" else "Fill, top"), 0 to "Fill, centre",
        1 to (if (wide) "Fill, right" else "Fill, bottom"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, label) ->
            androidx.compose.material3.FilterChip(selected = current == value, onClick = { if (current != value) onChoose(value) }, label = { Text(label) },
                modifier = Modifier.heightIn(min = 48.dp))
        }
    }
    val art = state.artwork ?: return
    if (art.width != art.height) CustomTileFocus(state, wide, onChoose)
}

@Composable
private fun CustomTileFocus(state: TransferMediaUiState, wide: Boolean, onChoose: (Int?) -> Unit) {
    val assignment = state.assignment ?: return
    val current = assignment.squareCrop
    var position by remember(state.key, state.artwork, current) { mutableStateOf(current?.let(TileFocus::percent) ?: 50) }
    val choice = TileFocus.encode(position)
    val axis = if (wide) "Left to right" else "Top to bottom"
    TransferMediaArtwork(state.copy(assignment = assignment.copy(squareCrop = choice)), 112.dp,
        description = "Square tile preview")
    Text("$axis · $position%", color = ChunksColors.Text)
    io.github.gamesbyian.chunks.ChunksSlider(identity = "tile-focus", value = position.toFloat(), onValueChange = { position = it.roundToInt() },
        valueRange = 0f..100f, steps = 99, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            contentDescription = "Tile position, $axis"
        })
    OutlinedButton(onClick = { onChoose(choice) }, enabled = current != choice, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Use preview position")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutomaticFamilyChips(settings: MediaPrivacySettings, onChange: (MediaPrivacySettings) -> Unit) {
    Text("Identify automatically for", style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
    Text("Turned-off categories can still be looked up from a transfer's details.",
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MediaPrivacySettings.AUTOMATIC_FAMILIES.forEach { (family, label) ->
            val on = family !in settings.automaticOffFamilies
            androidx.compose.material3.FilterChip(selected = on, label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp),
                onClick = { onChange(settings.copy(automaticOffFamilies =
                    if (on) settings.automaticOffFamilies + family else settings.automaticOffFamilies - family)) })
        }
    }
}

/** Options list of saved "use for future ones" rules; removing one keeps choices already made. */
@Composable
fun SavedMediaRulesList(rules: List<io.github.gamesbyian.chunks.media.MediaAssignmentRule>?, modifier: Modifier = Modifier,
                        onRemove: (io.github.gamesbyian.chunks.media.MediaAssignmentRule) -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Saved identification rules", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text,
            modifier = Modifier.semantics { heading() })
        when {
            rules == null -> Text("Reading rules…", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            rules.isEmpty() -> Text("No rules yet. Choose an identity for a transfer, then use it for future ones.",
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            else -> {
                Text("New transfers matching a rule use its identity. Removing a rule keeps choices already made.",
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                rules.asReversed().forEach { rule ->
                    val scope = listOfNotNull(rule.season?.let { "season $it only" }, rule.year?.toString(),
                        ruleImageNames(rule)?.let { "with your $it" }).joinToString(" · ")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(rule.candidate.title, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
                            Text(rule.candidate.kind.label + (if (scope.isEmpty()) "" else " · $scope") +
                                " · " + rule.candidate.attribution.providerName,
                                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                        }
                        TextButton(onClick = { onRemove(rule) }, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = "Remove rule for ${rule.candidate.title}" + (rule.season?.let { " season $it" } ?: "") }) {
                            Text("Remove") }
                    }
                }
            }
        }
    }
}

@Composable
private fun FutureRuleOffer(season: Int?, onSave: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Chosen poster and banner crops follow only the same eligible image.", style = MaterialTheme.typography.bodySmall)
        Text(if (season == null) "New transfers with this name can use your choice too."
            else "New transfers of this show can use your choice too, for this season or the whole show.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (season != null) TextButton(onClick = { onSave(true) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Use for future season $season") }
            TextButton(onClick = { onSave(false) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (season == null) "Use for future ones" else "Use for the whole show") }
        }
    }
}

@Composable
private fun ApplyToRelated(related: List<io.github.gamesbyian.chunks.media.TransferMediaController.RelatedCandidate>,
                           season: Int?,
                           chosenImages: String? = null,
                           kept: Int = 0,
                           onApply: (List<MediaTransferKey>, Boolean) -> Unit) {
    // TV: offer "this season" (the narrower default) separately from the whole show when both differ.
    val sameSeason = remember(related, season) { season?.let { s -> related.filter { it.season == s } } }
    val offerScope = sameSeason != null && sameSeason.isNotEmpty() && sameSeason.size < related.size
    var wholeShow by rememberSaveable(related.size, season) { mutableStateOf(false) }
    val scoped = if (offerScope && !wholeShow) sameSeason!! else related
    // Default: every listed transfer selected; each can be excluded before applying.
    var excluded by remember(related) { mutableStateOf(emptySet<MediaTransferKey>()) }
    var done by remember(related) { mutableStateOf(false) }
    var withPoster by rememberSaveable(related.size) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (offerScope) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(false to "Season $season (${sameSeason!!.size})", true to "Whole show (${related.size})").forEach { (whole, label) ->
                androidx.compose.material3.FilterChip(selected = wholeShow == whole, onClick = { wholeShow = whole; done = false },
                    label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        // Only transfers actually shown here can be applied: nothing unseen is ever changed.
        val shown = scoped.take(MAX_RELATED_SHOWN)
        Text("Also use this for ${shown.size} similar transfer" + (if (shown.size == 1) "" else "s") + "?",
            style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        Text("Matched by the same recognized name. Check each one; only how Chunks shows them changes.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        shown.forEach { r ->
            val on = r.key !in excluded
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) {
                excluded = if (it) excluded - r.key else excluded + r.key },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.Checkbox(checked = on, onCheckedChange = null)
                Text(r.originalName, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        if (kept > 0) Text("$kept more you already set yourself " + (if (kept == 1) "stays" else "stay") + " as " +
            (if (kept == 1) "it is." else "they are."), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (scoped.size > shown.size) Text("${scoped.size - shown.size} more are not included; apply again after these to review them.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        val chosen = shown.map { it.key }.filter { it !in excluded }
        if (chosenImages != null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(withPoster, role = Role.Checkbox) {
            withPoster = it; done = false }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.Checkbox(checked = withPoster, onCheckedChange = null)
            Text("Also use my chosen $chosenImages where " + (if (" and " in chosenImages) "they fit" else "it fits"), style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.Text, modifier = Modifier.weight(1f))
        }
        Button(onClick = { onApply(chosen, withPoster); done = true }, enabled = chosen.isNotEmpty() && !done,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(if (done) "Requested" else "Apply to ${chosen.size}") }
    }
}

/** Shares this transfer's own image with one artist, author or film series: transfers shown now, and ones identified later. */
@Composable
private fun GroupImageOffer(group: io.github.gamesbyian.chunks.media.MediaImageGroup,
                            preview: io.github.gamesbyian.chunks.media.TransferMediaController.GroupPreview,
                            saved: Boolean, onApply: (List<MediaTransferKey>) -> Unit, onSave: () -> Unit) {
    var open by rememberSaveable(group.ref.id) { mutableStateOf(false) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Use this image for other ${group.label}…") }
        return
    }
    val shown = preview.open.take(MAX_RELATED_SHOWN)
    var excluded by remember(preview) { mutableStateOf(emptySet<MediaTransferKey>()) }
    Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Other ${group.label}", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        Text("Matched by the ${group.noun}'s own ID in each transfer's identification. Only the image changes; each keeps its own title and details.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (shown.isEmpty()) Text("No other transfer here is identified with this ${group.noun} and without an image you chose.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text)
        shown.forEach { r ->
            val on = r.key !in excluded
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) {
                excluded = if (it) excluded - r.key else excluded + r.key },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.Checkbox(checked = on, onCheckedChange = null)
                Text(r.originalName, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        if (preview.kept > 0) Text("${preview.kept} more with an image or crop you chose " + (if (preview.kept == 1) "stays as it is." else "stay as they are."),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (preview.open.size > shown.size) Text("${preview.open.size - shown.size} more are not included; apply again after these to review them.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        val chosen = shown.map { it.key }.filter { it !in excluded }
        if (shown.isNotEmpty()) Button(onClick = { onApply(chosen) }, enabled = chosen.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Use this image for ${chosen.size}") }
        if (saved) Text("${group.label.replaceFirstChar(Char::uppercase)} identified later use your saved image. Remove it in Options, under artwork.",
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        TextButton(onClick = onSave, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (saved) "Replace the saved image with this one" else "Also use it for ones identified later") }
        TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
    }
}

/** Options list of images saved for an artist, author or film series. */
@Composable
fun SavedGroupImagesList(rules: List<io.github.gamesbyian.chunks.media.MediaGroupImageRule>, modifier: Modifier = Modifier,
                         onRemove: (io.github.gamesbyian.chunks.media.MediaGroupImageRule) -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Saved group images", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        Text("Transfers identified later use these. A rule for one title, and any image you choose yourself, comes first. " +
            "Removing one keeps images already shown.", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        rules.asReversed().forEach { rule ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Your image for ${rule.group.label}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
                TextButton(onClick = { onRemove(rule) }, modifier = Modifier.heightIn(min = 48.dp)
                    .semantics { contentDescription = "Remove your image for ${rule.group.label}" }) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun ImageUrlField(busy: Boolean, onSubmit: (String) -> Unit) {
    var url by rememberSaveable { mutableStateOf("") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(url, { url = it.take(2_000) }, label = { Text("Image link (https://)") }, singleLine = true,
            modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (url.isNotBlank()) onSubmit(url) }))
        Button(onClick = { onSubmit(url) }, enabled = url.isNotBlank() && !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Use") }
    }
    Text("Downloads only this image, only when you tap Use. Make sure you may use it.", style = MaterialTheme.typography.bodySmall,
        color = ChunksColors.TextSecondary)
}

private const val MAX_RELATED_SHOWN = 60

private val categoryChoices = listOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.MUSIC_ALBUM, MediaKind.BOOK, MediaKind.AUDIOBOOK,
    MediaKind.COMIC, MediaKind.GAME, MediaKind.SOFTWARE, MediaKind.DOCUMENT, MediaKind.ARCHIVE, MediaKind.IMAGE, MediaKind.UNKNOWN)

@Composable
private fun MediaMetadataSummaryCompact(state: TransferMediaUiState) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        TransferMediaArtwork(state, 64.dp)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(state.match?.title ?: state.recognition.title ?: "Unknown", style = MaterialTheme.typography.bodyLarge,
                color = ChunksColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            MediaStateChip(state.state)
        }
    }
}

@Composable
private fun ConsentCard(onEnable: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Online lookup is off", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, fontWeight = FontWeight.Bold)
        Text("If you turn it on, Chunks sends only a cleaned-up title (plus year, season or episode) to the named media " +
            "databases. Torrent names, links, trackers, file paths and connection details are never sent. Providers can see " +
            "your network address.", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        Button(onClick = onEnable, modifier = Modifier.heightIn(min = 48.dp)) { Text("Turn on online lookup…") }
    }
}

@Composable
private fun CandidateList(items: List<MediaCandidate>, selected: MediaCandidate?, onChoose: (MediaCandidate) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.take(12).forEach { c ->
            val isSelected = selected?.ref == c.ref
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(12.dp))
                .background(if (isSelected) ChunksColors.Muted else ChunksColors.Surface)
                .selectable(isSelected, role = Role.RadioButton) { onChoose(c) }
                .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RadioButton(selected = isSelected, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(c.title, style = MaterialTheme.typography.bodyLarge, color = ChunksColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(candidateSubtitle(c), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(c.attribution.providerName, style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ManualSearch(state: TransferMediaUiState, onSearch: (MediaKind, String, Int?) -> Unit) {
    var text by rememberSaveable(state.key.value) { mutableStateOf(state.recognition.title ?: "") }
    var year by rememberSaveable(state.key.value) { mutableStateOf(state.recognition.year?.toString() ?: "") }
    var kind by rememberSaveable(state.key.value) { mutableStateOf(searchKindFor(state.recognition.kind)) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Search by title", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        // Wraps so every kind stays reachable at 320dp/200%; 48dp targets.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.MUSIC_ALBUM, MediaKind.BOOK, MediaKind.COMIC, MediaKind.MAGAZINE,
                MediaKind.GAME, MediaKind.SOFTWARE).forEach { k ->
                val sel = kind == k
                Text(k.label, Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                    .border(BorderStroke(1.dp, if (sel) ChunksColors.Cyan else ChunksColors.Outline), RoundedCornerShape(10.dp))
                    .background(if (sel) ChunksColors.Muted else ChunksColors.Background)
                    .selectable(sel, role = Role.RadioButton) { kind = k }.padding(horizontal = 10.dp, vertical = 10.dp),
                    color = ChunksColors.Text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
        OutlinedTextField(text, { text = it.take(100) }, label = { Text("Title") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch(kind, text, year.toIntOrNull()) }))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(year, { v -> year = v.filter { it.isDigit() }.take(4) }, label = { Text("Year (optional)") }, singleLine = true,
                modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Button(onClick = { onSearch(kind, text, year.toIntOrNull()) }, enabled = text.isNotBlank() && !state.busy,
                modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_search, "Search") }
        }
    }
}

private fun searchKindFor(k: MediaKind) = when {
    k.isTv -> MediaKind.TV_SERIES
    k == MediaKind.MUSIC_ALBUM || k == MediaKind.AUDIO -> MediaKind.MUSIC_ALBUM
    k == MediaKind.BOOK || k == MediaKind.AUDIOBOOK -> MediaKind.BOOK
    k == MediaKind.COMIC || k == MediaKind.GAME || k == MediaKind.MAGAZINE || k == MediaKind.SOFTWARE -> k
    else -> MediaKind.MOVIE
}

@Composable
private fun AttemptList(attempts: List<ProviderAttempt>, evidence: List<String>) {
    Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        evidence.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary) }
        attempts.forEach { a -> Text("${a.provider}: ${a.outcome}", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary) }
    }
}

/** Media privacy and provider preferences. Each provider shows its licence/attribution. */
@Composable
fun MediaPrivacySettingsPanel(
    settings: MediaPrivacySettings,
    providers: List<MediaProviderInfo>,
    configured: (String) -> Boolean,
    onChange: (MediaPrivacySettings) -> Unit,
    onSetProviderKey: ((String, String?) -> Unit)?,
    cacheSummary: String,
    onClearData: () -> Unit,
    modifier: Modifier = Modifier,
    /** False when the host screen already shows its own title. */
    showHeading: Boolean = true
) {
    var keyEditor by remember { mutableStateOf<String?>(null) }
    var keyText by remember { mutableStateOf("") }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (showHeading) Text("Media artwork & info", style = MaterialTheme.typography.titleMedium, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        SettingSwitch("Online lookup", "Send cleaned-up media titles to enabled providers. On by default; turn off anytime.", settings.onlineLookupConsent) {
            onChange(settings.copy(onlineLookupConsent = it))
        }
        // Identification and online lookup are independently reversible preferences.
        SettingSwitch("Identify automatically", "Identify eligible transfers automatically while online lookup is enabled.",
            settings.automaticLookup) { onChange(settings.copy(automaticLookup = it)) }
        if (settings.automaticLookup) AutomaticFamilyChips(settings, onChange)
        SettingSwitch("Show artwork", "Off shows built-in category art everywhere.", settings.showArtwork) { onChange(settings.copy(showArtwork = it)) }
        SettingSwitch("Download artwork", "Metadata can be used without downloading images.", settings.downloadArtwork) { onChange(settings.copy(downloadArtwork = it)) }
        SettingSwitch("Artwork on mobile data", "Download images on metered networks.", settings.artworkOnMeteredNetwork,
            enabled = settings.downloadArtwork) { onChange(settings.copy(artworkOnMeteredNetwork = it)) }
        SettingSwitch("Larger artwork in lists", "Increase cover height where space allows. Narrow cards still protect room for text.",
            settings.largeListArtwork) { onChange(settings.copy(largeListArtwork = it)) }
        SettingSwitch("Similar transfers in details", "Related transfers by confirmed identity; never from names alone.",
            settings.showSimilarTransfers) { onChange(settings.copy(showSimilarTransfers = it)) }
        SettingSwitch("Similar transfers: this client only", "Off searches every client you have set up.",
            settings.similarSameEnvironmentOnly, enabled = settings.showSimilarTransfers) {
            onChange(settings.copy(similarSameEnvironmentOnly = it)) }
        if (settings.showSimilarTransfers) {
            Text("Similar transfers shown before expanding", style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                io.github.gamesbyian.chunks.media.MediaSettingsStore.SIMILAR_COUNTS.forEach { count ->
                    androidx.compose.material3.FilterChip(
                        selected = count == settings.similarPreviewCount,
                        onClick = { onChange(settings.copy(similarPreviewCount = count)) },
                        label = { Text(count.toString()) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
        }
        Text("Adult content is never looked up and always uses neutral art.", style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)

        val confirmSensitive = rememberSensitiveActionGate()
        Text("Providers", style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        providers.forEach { p ->
            val on = settings.providerOn(p)
            Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingSwitch(p.displayName, p.kinds.map { it.label }.distinct().joinToString(", ") +
                    (if (p.requiresUserKey) (if (configured(p.id)) " · your key is set" else " · needs your own key") else "") +
                    (if (!p.enabledByDefault) " · off unless you turn it on" else ""), on) {
                    onChange(if (p.enabledByDefault) settings.copy(disabledProviders = if (it) settings.disabledProviders - p.id else settings.disabledProviders + p.id)
                        else settings.copy(enabledProviders = if (it) settings.enabledProviders + p.id else settings.enabledProviders - p.id))
                }
                Text(p.attribution, style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
                if (p.requiresUserKey && onSetProviderKey != null) {
                    if (keyEditor == p.id) {
                        SecurePasswordInput(keyText, { keyText = it.trim().take(400) }, label = "${p.displayName} API key or token")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onSetProviderKey(p.id, keyText); keyEditor = null; keyText = "" }, enabled = keyText.isNotBlank(),
                                modifier = Modifier.heightIn(min = 48.dp)) { Text("Save key") }
                            TextButton(onClick = { keyEditor = null; keyText = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
                        }
                    } else Row {
                        TextButton(onClick = {
                            val edit = { keyEditor = p.id }
                            if (configured(p.id)) confirmSensitive("Change a saved key", edit) else edit()
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (configured(p.id)) "Replace key…" else "Add your key…") }
                        if (configured(p.id)) TextButton(onClick = { confirmSensitive("Remove a saved key") { onSetProviderKey(p.id, null) } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove key") }
                    }
                }
            }
        }
        Text(cacheSummary, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        OutlinedButton(onClick = onClearData, modifier = Modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = ChunksColors.Text)) { Text("Clear artwork, matches & lookup history") }
        Spacer(Modifier.size(4.dp))
    }
}

@Composable
private fun SettingSwitch(title: String, detail: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) ChunksColors.Text else ChunksColors.TextSecondary)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        }
        ChunksSwitch(identity = title, checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

private fun detailAlignment(bitmap: android.graphics.Bitmap, ratio: Float, focus: Int?): Alignment {
    val bias = (focus?.let(TileFocus::percent) ?: 50) / 50f - 1f
    return if (bitmap.width > bitmap.height * ratio) BiasAbsoluteAlignment(bias, 0f) else BiasAbsoluteAlignment(0f, bias)
}

@Composable
private fun DetailFocusChooser(label: String, bitmap: android.graphics.Bitmap, ratio: Float, current: Int?,
                               choose: (Int?) -> Unit) {
    val wide = bitmap.width > bitmap.height * ratio
    var percent by remember(bitmap, current) { mutableStateOf(current?.let(TileFocus::percent) ?: 50) }
    val focus = TileFocus.encode(percent)
    val axis = if (wide) "Left to right" else "Top to bottom"
    Text("Detail $label preview · $axis · $percent%", color = ChunksColors.Text)
    if (ratio == 3f) MediaDetailBanner(bitmap, focus)
    else Image(remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null,
        contentScale = ContentScale.Crop, alignment = detailAlignment(bitmap, ratio, focus),
        modifier = Modifier.size(96.dp, 144.dp))
    io.github.gamesbyian.chunks.ChunksSlider(identity = "detail-focus-$label", value = percent.toFloat(), onValueChange = { percent = it.roundToInt() },
        valueRange = 0f..100f, steps = 99, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            contentDescription = "Detail $label position, $axis"
        })
    OutlinedButton({ choose(focus) }, enabled = current != focus, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Use $label position for this transfer")
    }
    if (current != null) TextButton({ choose(null) }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Show whole $label")
    }
}
