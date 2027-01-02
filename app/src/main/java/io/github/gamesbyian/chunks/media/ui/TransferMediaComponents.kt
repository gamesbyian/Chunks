package io.github.gamesbyian.chunks.media.ui

import io.github.gamesbyian.chunks.ResponsiveActionGroup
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import io.github.gamesbyian.chunks.OutlinedTextField
import io.github.gamesbyian.chunks.RadioButton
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
import androidx.compose.ui.layout.layout
import io.github.gamesbyian.chunks.flushAbove
import io.github.gamesbyian.chunks.joined
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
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
import io.github.gamesbyian.chunks.media.artworkBounds
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.media.providerOn
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Aspect-preserving transfer artwork: real art only for a confident automatic match or a user choice,
 * otherwise bundled category art. Callers reserve the tile bounds before image loading. Decorative by
 * default (the transfer name is the label); pass [description] to expose it to TalkBack.
 */
@Composable
fun TransferMediaArtwork(state: TransferMediaUiState, size: Dp, modifier: Modifier = Modifier,
                         showArtwork: Boolean = true, description: String? = null,
                         width: Dp = size, height: Dp = size) {
    // The transfer's own outline, whatever picture stands in it. Only the edge is cut; the picture keeps its proportions.
    val shape = remember(state.key) { io.github.gamesbyian.chunks.TransferShapes.artwork(state.key.value) }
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
            MediaCategoryTile(state.displayKind, size, width = width, height = height, shape = shape)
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
            add(r.lastSeason?.let { tr("ui.transfer_media_components.seasons_pack", "Seasons {season}–{value} pack", r.season, it) } ?: tr("ui.transfer_media_components.season_pack",
                "Season {season} pack",
                r.season))
        if (r.kind == MediaKind.TV_EPISODE && r.season == null) r.absoluteEpisode?.let { add(tr("ui.transfer_media_components.episode",
            "Episode {value}",
            it)) }
        r.yearRange?.let { add(tr("ui.transfer_media_components.collection", "{first}–{last} collection", it.first, it.last)) }
        if ("multi-work-pack" in r.ambiguities) add(tr("ui.transfer_media_components.several_works", "Several works"))
        r.volume?.let { add(tr("ui.transfer_media_components.volume", "Volume {value}", it)) }
        r.issue?.let { add("Issue #$it") }
        r.issueDate?.let { add(tr("ui.transfer_media_components.issue_of", "Issue of {value}", it)) }
    }
    return if (parts.isEmpty()) null else tr("ui.transfer_media_components.from_name", "From name: {parts}", parts.joinToString(" · "))
}

internal fun candidateSubtitle(c: MediaCandidate): String = listOfNotNull(
    c.kind.label,
    c.year?.toString(),
    if (c.season != null && c.episode != null) "S%02dE%02d".format(c.season, c.episode) else c.season?.let { tr("ui.transfer_media_components.season",
        "Season {value}",
        it) },
    c.episodeTitle?.let { "“$it”" },
    c.creators.take(2).joinToString(", ").ifEmpty { null }
).joinToString(" · ")

/** Wide images at the top of Details are cut to this shape around their focus, never stretched. */
internal const val DETAIL_BANNER_RATIO = 3.2f

/**
 * The media part of one transfer: a wide image when there is one, and one line with the recognized title, type and year.
 * Without a wide image a small cover stands beside that line instead; a poster is never stretched into the banner.
 * "Media details" stands to the right of the type and year, and unfolds everything else directly below them.
 *
 * In Details, [summary] is the transfer's own summary. It is given that line to place between its name and its bar.
 * [visibleName] is the name it shows, so the recognized title isn't said twice.
 */
@Composable
fun MediaMetadataSummary(state: TransferMediaUiState, modifier: Modifier = Modifier,
                         showArtwork: Boolean = true, onRequestBanner: (() -> Unit)? = null,
                         summary: (@Composable (media: @Composable () -> Unit) -> Unit)? = null, artwork: (@Composable () -> Unit)? = null,
                         onEditArtwork: (() -> Unit)? = null, visibleName: String? = null) {
    val match = state.artMatch
    val real = showArtwork && state.mayShowRealArt
    // A match can gain a wide image later, so the request follows the images as well as the identity.
    val wide = match?.artwork?.filter { it.role == io.github.gamesbyian.chunks.media.ArtworkRole.BANNER }?.map { it.url }.orEmpty()
    if (onRequestBanner != null) androidx.compose.runtime.LaunchedEffect(match?.ref, wide, state.assignment?.userBannerUrl, state.banner == null, real) {
        if (real && wide.isNotEmpty() && state.banner == null) onRequestBanner()
    }
    val banner = state.banner?.takeIf { real && match != null }
    val facts = recognizedFacts(state)
    val more = match != null || facts != null || state.recognition.title != null || state.automaticMessage != null || state.assignment != null
    var open by rememberSaveable(state.key.value) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // A tap on a real picture offers its editor. Category art stands for no choice, so it offers none.
        if (banner != null) {
            val picture: @Composable () -> Unit = { MediaDetailBanner(banner, state.assignment?.bannerFocus, state.key.value) }
            if (onEditArtwork == null) picture()
            else ArtworkEditReveal(state.key.value to banner, onEditArtwork, labelled = true, picture = picture)
        }
        // The title line and the panel under it are one column, so the disclosure meets its panel without a gap.
        val identity: @Composable (Modifier) -> Unit = { place ->
            MediaDisclosure(state, match, facts, open && more, place, if (more) ({ open = !open }) else null, visibleName)
        }
        if (summary != null) {
            val words: @Composable () -> Unit = { summary { identity(Modifier.fillMaxWidth()) } }
            if (banner == null && artwork != null) io.github.gamesbyian.chunks.ArtworkBesideSummary(
                io.github.gamesbyian.chunks.model.TransferRowDensity.STANDARD, {
                    val bitmap = state.artwork?.takeIf { real }
                    if (onEditArtwork == null || bitmap == null) artwork()
                    else ArtworkEditReveal(state.key.value to bitmap, onEditArtwork, labelled = false, picture = artwork)
                }, words, steady = true)
            else words()
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (banner == null) TransferMediaArtwork(state, 56.dp, showArtwork = showArtwork)
            identity(Modifier.weight(1f))
        }
    }
}

/**
 * The title line with its Media details chunk. Open, the chunk is the tab of the panel below it: one filled object that
 * the same tab closes again.
 */
@Composable
private fun MediaDisclosure(state: TransferMediaUiState, match: MediaCandidate?, facts: String?, open: Boolean,
                            modifier: Modifier, toggle: (() -> Unit)?, visibleName: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val motion = io.github.gamesbyian.chunks.ReturnToTopPolicy.animationsEnabled(context)
    val panel = remember(state.key) { androidx.compose.animation.core.MutableTransitionState(open) }
    panel.targetState = open
    val joined = open || panel.currentState
    // Which of the panel's upper corners the tab stands on. Across a whole narrow line it is both.
    var tab by remember { mutableStateOf(false to true) }
    Column(modifier) {
        MediaTitleLine(state, Modifier.fillMaxWidth(), visibleName, { if (tab != it) tab = it },
            disclosure = if (toggle == null) null else ({ MediaDetailsToggle(open, joined, toggle) }))
        androidx.compose.animation.AnimatedVisibility(panel, Modifier.besidesIntrinsicHeight(),
            enter = if (motion) androidx.compose.animation.expandVertically() else androidx.compose.animation.EnterTransition.None,
            exit = if (motion) androidx.compose.animation.shrinkVertically() else androidx.compose.animation.ExitTransition.None) {
            Box(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised,
                remember(state.key, tab) { mediaDetailsMould(state).joined(topStart = tab.first, topEnd = tab.second) })
                .testTag("media-details-panel").padding(12.dp)) {
                MediaDetailsBody(state, match, facts)
            }
        }
    }
}

private fun mediaDetailsMould(state: TransferMediaUiState) =
    io.github.gamesbyian.chunks.MouldedShape("media-details\u0000" + state.key.value, io.github.gamesbyian.chunks.ChunksMoulds.Button)

@Composable
private fun MediaTitleLine(state: TransferMediaUiState, modifier: Modifier, visibleName: String?, onSide: (Pair<Boolean, Boolean>) -> Unit,
                           disclosure: (@Composable () -> Unit)?) {
    val match = state.artMatch
    val r = state.recognition
    // Unidentified, the only title is a guess from the transfer's own name.
    val title = remember(match, visibleName) { match?.title?.takeUnless { visibleName != null && repeatsTitle(visibleName, it, match.year) } }
    val facts = if (match != null) candidateFacts(match) else listOfNotNull(
        state.displayKind.takeIf { it != MediaKind.UNKNOWN }?.label, r.year?.toString(),
        if (r.season != null && r.episode != null) "S%02dE%02d".format(r.season, r.episode) else null).joinToString(" · ")
    // Said only when it isn't settled. A plain match needs no label here.
    val doubt = when {
        state.provisional != null -> tr("common.probable_match", "Probable match")
        match == null -> tr("common.not_identified", "Not identified")
        else -> null
    }
    val line = listOfNotNull(facts.ifEmpty { null }, doubt).joinToString(" · ")
    val words: @Composable () -> Unit = {
        Column {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            MediaFactsRow(disclosure, onSide) { if (line.isNotEmpty()) Text(line, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary) }
        }
    }
    Box(modifier.testTag("media-title-line")) {
        if (match != null) {
            // C1: the identified title and facts can be selected and copied (e.g. to search elsewhere).
            val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(match, sensitive = true) { true }
            io.github.gamesbyian.chunks.SelectableInformation(clipboard) { words() }
        } else words()
    }
}

private fun candidateFacts(c: MediaCandidate): String = listOfNotNull(c.kind.label, c.year?.toString(),
    if (c.season != null && c.episode != null) "S%02dE%02d".format(c.season, c.episode) else c.season?.let { tr("ui.transfer_media_components.season",
        "Season {value}",
        it) },
    c.episodeTitle?.let { "“$it”" }).joinToString(" · ")

/**
 * Whether a transfer named [visible] already says [title], the recognized one, so that showing it too adds nothing. Only
 * case, equivalent characters, spacing and punctuation may differ, and the name may end with the same release year. Any other
 * difference, such as another year, a number, an accent or an edition, keeps the title in sight.
 */
internal fun repeatsTitle(visible: String, title: String, year: Int?): Boolean {
    fun words(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT)
        .replace(Regex("['\u2019\u02BC]"), "").replace(Regex("[\\p{P}\\p{Z}\\s]+"), " ").trim()
    val name = words(visible)
    val known = words(title)
    return if (known.isEmpty()) visible.trim() == title.trim() else name == known || year != null && name == "$known $year"
}

/** Left out of the intrinsic height, so the picture beside a summary keeps its size while this part unfolds. */
private fun Modifier.besidesIntrinsicHeight(): Modifier = this then object : androidx.compose.ui.layout.LayoutModifier {
    override fun androidx.compose.ui.layout.MeasureScope.measure(measurable: androidx.compose.ui.layout.Measurable,
            constraints: androidx.compose.ui.unit.Constraints): androidx.compose.ui.layout.MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.minIntrinsicHeight(
        measurable: androidx.compose.ui.layout.IntrinsicMeasurable, width: Int) = 0
    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicHeight(
        measurable: androidx.compose.ui.layout.IntrinsicMeasurable, width: Int) = 0
}

/**
 * [facts] at the left and the disclosure at the right, or below them where one line has no room for both. [onSide] is told
 * whether the disclosure reaches the start and the end. A plain layout, because the summary around it asks for its height beforehand.
 */
@Composable
private fun MediaFactsRow(disclosure: (@Composable () -> Unit)?, onSide: (Pair<Boolean, Boolean>) -> Unit, facts: @Composable () -> Unit) {
    if (disclosure == null) return facts()
    androidx.compose.ui.layout.Layout({ Box { facts() }; Box { disclosure() } }, Modifier.fillMaxWidth(),
        remember(onSide) { FactsBesideDisclosure(onSide) })
}

private class FactsBesideDisclosure(private val onSide: (Pair<Boolean, Boolean>) -> Unit) : androidx.compose.ui.layout.MeasurePolicy {
    /** Beside each other while the facts keep room for their longest word, and most of a short line. */
    private fun beside(width: Int, facts: androidx.compose.ui.layout.IntrinsicMeasurable, tab: Int, gap: Int, line: Int): Boolean {
        val unbounded = androidx.compose.ui.unit.Constraints.Infinity
        return width - tab - gap >= maxOf(facts.minIntrinsicWidth(unbounded), minOf(facts.maxIntrinsicWidth(unbounded), line))
    }

    override fun androidx.compose.ui.layout.MeasureScope.measure(measurables: List<androidx.compose.ui.layout.Measurable>,
            constraints: androidx.compose.ui.unit.Constraints): androidx.compose.ui.layout.MeasureResult {
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val tab = measurables[1].measure(loose)
        val gap = GAP.roundToPx()
        val atEnd = beside(constraints.maxWidth, measurables[0], tab.width, gap, LINE.roundToPx())
        val words = measurables[0].measure(if (atEnd) loose.copy(maxWidth = constraints.maxWidth - tab.width - gap) else loose)
        val height = if (atEnd) maxOf(words.height, tab.height) else words.height + tab.height
        return layout(constraints.maxWidth, height) {
            onSide(!atEnd to (atEnd || tab.width >= constraints.maxWidth))
            words.placeRelative(0, if (atEnd) (height - words.height) / 2 else 0)
            tab.placeRelative(if (atEnd) constraints.maxWidth - tab.width else 0, height - tab.height)
        }
    }

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.minIntrinsicHeight(
            measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>, width: Int): Int {
        val (facts, disclosure) = measurables
        val tab = disclosure.maxIntrinsicWidth(androidx.compose.ui.unit.Constraints.Infinity).coerceAtMost(width)
        val gap = GAP.roundToPx()
        return if (beside(width, facts, tab, gap, LINE.roundToPx()))
            maxOf(facts.minIntrinsicHeight(width - tab - gap), disclosure.minIntrinsicHeight(tab))
        else facts.minIntrinsicHeight(width) + disclosure.minIntrinsicHeight(width)
    }

    override fun androidx.compose.ui.layout.IntrinsicMeasureScope.maxIntrinsicHeight(
        measurables: List<androidx.compose.ui.layout.IntrinsicMeasurable>, width: Int) = minIntrinsicHeight(measurables, width)

    private companion object {
        val GAP = 8.dp
        val LINE = 84.dp
    }
}

/** Synopsis, credits, genres, source and links of the match, collapsed until asked for. */
@Composable
private fun MediaDetailsToggle(open: Boolean, joined: Boolean, toggle: () -> Unit) =
    // Not part of the title and facts that can be selected and copied.
    androidx.compose.foundation.text.selection.DisableSelection {
        val key = io.github.gamesbyian.chunks.ChunksSemantics.DETAILS_MEDIA
        val shape = remember(joined) {
            val mould = io.github.gamesbyian.chunks.MouldedShape("media-details-tab", io.github.gamesbyian.chunks.ChunksMoulds.Button)
            if (joined) mould.joined(bottom = true) else mould
        }
        Row(Modifier.heightIn(min = 48.dp).clip(shape).background(ChunksColors.SurfaceRaised)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = toggle).testTag(key)
            .semantics(mergeDescendants = true) { stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }
            .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (open) "▾" else "▸", Modifier.clearAndSetSemantics {}, color = ChunksColors.Cyan, style = MaterialTheme.typography.titleMedium)
            Text(tr("common.media_details", "Media details"), color = ChunksColors.Text, style = MaterialTheme.typography.labelLarge)
        }
    }

@Composable
private fun MediaDetailsBody(state: TransferMediaUiState, match: MediaCandidate?, facts: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // How it was identified stands in Identification. Here only what isn't settled is said.
        if (match != null && state.state == MediaAssignmentState.SUGGESTED) MediaStateChip(state.state)
        state.automaticMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary) }
        val guess = state.recognition.title
        if (match == null && guess != null) Text(tr("ui.transfer_media_components.looks_like_from_the_name_unverified",
            "Looks like: {guess} (from the name, unverified)",
            guess), style = MaterialTheme.typography.bodySmall,
            color = ChunksColors.TextSecondary)
        facts?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary) }
        if (match != null) {
            if (match.creators.isNotEmpty()) Text((if (match.kind.isTv) tr("ui.transfer_media_components.network", "Network: ") else tr("ui.transfer_media_components.by", "By: ")) + match.creators.take(3).joinToString(", "),
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            MediaMatchFacts(match)
            val art = state.artworkSource?.provider?.takeIf { p -> p != match.ref.provider }
            Text(tr("ui.transfer_media_components.source",
                "Source: {providerName}{art}{credit}",
                match.attribution.providerName, (art?.let { " · art: $it" } ?: ""), (state.artworkSource?.credit?.let { c -> tr("ui.transfer_media_components.image", " · image: {c}", c) } ?: "")),
                style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
            MatchLinks(match)
        }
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
    }?.let { tr("ui.transfer_media_components.open_on", "Open on {providerName}", m.attribution.providerName) to it }
    val imdb = m.crossReferences.firstOrNull { it.provider == "imdb" && it.entityType == "title" && it.externalId.matches(Regex("tt\\d{5,10}")) }
        ?.let { tr("ui.transfer_media_components.open_on_imdb", "Open on IMDb") to "https://www.imdb.com/title/${it.externalId}/" }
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
    if (unavailable) Text(tr("ui.transfer_media_components.no_browser_is_available_to_open_this",
        "No browser is available to open this page."), style = MaterialTheme.typography.bodySmall,
        color = ChunksColors.TextSecondary)
}

/** What the user chose for this transfer's look, in words ("detail poster, banner and tile crop"); null when nothing. */
internal fun chosenImageNames(a: io.github.gamesbyian.chunks.media.TransferMediaAssignment?): String? {
    val parts = listOfNotNull(a?.userPosterUrl?.let { if (a.posterFocus != null) tr("ui.transfer_media_components.cropped_detail_poster",
        "cropped detail poster") else tr("ui.transfer_media_components.detail_poster",
        "detail poster") },
        a?.userBannerUrl?.let { if (a.bannerFocus != null) tr("ui.transfer_media_components.cropped_banner", "cropped banner") else "banner" },
        tr("ui.transfer_media_components.tile_crop", "tile crop").takeIf { a?.squareCrop != null })
    return when (parts.size) { 0 -> null; 1 -> parts[0]; else -> tr("ui.transfer_media_components.and",
        "{dropLast} and {partsLast}",
        parts.dropLast(1).joinToString(", "), parts.last()) }
}

/** The look choices a future-arrival rule carries, in words; null when none. */
internal fun ruleImageNames(r: io.github.gamesbyian.chunks.media.MediaAssignmentRule): String? = chosenImageNames(
    io.github.gamesbyian.chunks.media.TransferMediaAssignment(io.github.gamesbyian.chunks.media.MediaTransferKey("rule|" + r.id),
        io.github.gamesbyian.chunks.media.MediaAssignmentState.CHOSEN_BY_USER,
        userPosterUrl = r.posterUrl, userBannerUrl = r.bannerUrl, squareCrop = r.squareCrop,
        posterFocus = r.posterFocus, bannerFocus = r.bannerFocus))

/** Provider-stated facts about a confirmed match, as short labelled lines (no inference from names). */
internal fun matchFactLines(m: MediaCandidate): List<String> = buildList {
    m.franchise?.let { add(tr("ui.transfer_media_components.part_of", "Part of: {name}", it.name)) }
    fun names(vararg prefixes: String) = m.creatorRefs.filter { r -> prefixes.any { r.id.startsWith(it) } }
        .map { it.name }.distinct()
    // TMDB/TVmaze writing credits on an episode belong to that episode; AniList/Wikidata ones to the whole work.
    val episodeOnly = m.kind == MediaKind.TV_EPISODE
    names("tmdb:writer:", "tvmaze:person:").takeIf { it.isNotEmpty() && episodeOnly }
        ?.let { add(tr("ui.transfer_media_components.episode_written_by", "Episode written by: {value}", it.take(3).joinToString(", "))) }
    (if (episodeOnly) names("wikidata:writer:", "anilist:writer:") else names("tmdb:writer:", "tvmaze:person:", "wikidata:writer:", "anilist:writer:"))
        .takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.written_by",
            "Written by: {value}",
            it.take(3).joinToString(", "))) }
    names("openlibrary:author:").takeIf { it.isNotEmpty() }?.let { add("By: " + it.take(3).joinToString(", ")) }
    names("wikidata:about-artist:").takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.about",
        "About: {value}",
        it.joinToString(", "))) }
    (names("wikidata:topic:") - names("wikidata:about-artist:").toSet()).takeIf { it.isNotEmpty() }
        ?.let { add(tr("ui.transfer_media_components.subjects", "Subjects: {value}", it.joinToString(", "))) }
    names("wikidata:universe:").takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.set_in",
        "Set in: {value}",
        it.joinToString(", "))) }
    names("wikidata:character:").takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.characters",
        "Characters: {value}",
        it.joinToString(", "))) }
    names("tmdb:director:", "tvmaze:director:", "wikidata:director:").takeIf { it.isNotEmpty() }?.let {
        add((if (episodeOnly) tr("ui.transfer_media_components.episode_directed_by", "Episode directed by ") else tr("ui.transfer_media_components.directed_by", "Directed by ")) + it.take(3).joinToString(", "))
    }
    names("tmdb:composer:").takeIf { it.isNotEmpty() }?.let {
        add((if (episodeOnly) tr("ui.transfer_media_components.episode_score_by", "Episode score by ") else tr("ui.transfer_media_components.original_score_by", "Original score by ")) + it.take(3).joinToString(", "))
    }
    names("wikidata:score-credit:", "wikidata:composer:", "wikidata:tmdb-composer:").takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.composed_by",
        "Composed by {value}",
        it.take(3).joinToString(", "))) }
    names("wikidata:performance-credit:", "wikidata:performer:").takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.performed_by",
        "Performed by: {value}",
        it.take(4).joinToString(", "))) }
    names("tmdb:cast:", "tvmaze:cast:", "wikidata:cast:").takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.starring",
        "Starring: {value}",
        it.take(4).joinToString(", "))) }
    m.genres.takeIf { it.isNotEmpty() }?.let { add(tr("ui.transfer_media_components.genres",
        "Genres: {value}",
        it.take(4).joinToString(", "))) }
}

@Composable
private fun MediaMatchFacts(m: MediaCandidate) {
    val lines = remember(m) { matchFactLines(m) }
    val overview = m.overview?.trim()?.takeIf { it.isNotEmpty() }
    if (lines.isEmpty() && overview == null) return
    val clipboard = io.github.gamesbyian.chunks.rememberInformationClipboard(m, sensitive = true) { true }
    Column(Modifier.fillMaxWidth().testTag("media-match-facts")) {
        // C1: media descriptions support native selection. The whole synopsis shows, and the page scrolls.
        io.github.gamesbyian.chunks.SelectableInformation(clipboard) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (line in lines) Text(line, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                if (overview != null) Text(overview, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text)
            }
        }
    }
}

/** How far Details' content stands in from its panel, which a wide banner crosses to reach the top and sides. */
internal val LocalDetailsBannerBleed = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

/** Widens by [bleed] on each side and moves up by it. */
private fun Modifier.bleedToPanel(bleed: Dp): Modifier = if (bleed <= 0.dp) this else layout { measurable, constraints ->
    val out = bleed.roundToPx()
    val placeable = measurable.measure(if (!constraints.hasBoundedWidth) constraints else constraints.copy(
        minWidth = constraints.maxWidth + out * 2, maxWidth = constraints.maxWidth + out * 2))
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
    layout(width, (placeable.height - out).coerceAtLeast(0)) { placeable.place((width - placeable.width) / 2, -out) }
}

@Composable
private fun MediaDetailBanner(banner: android.graphics.Bitmap, focus: Int?, transfer: String?) {
    val bleed = LocalDetailsBannerBleed.current
    val shape: androidx.compose.ui.graphics.Shape = remember(transfer, bleed) {
        val own = io.github.gamesbyian.chunks.TransferShapes.banner(transfer)
        if (bleed > 0.dp) own.flushAbove() else own
    }
    val image = remember(banner) { banner.asImageBitmap() }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.bleedToPanel(bleed).fillMaxWidth()) {
        // Low on a phone, and capped so a wide window does not push the transfer's own name down.
        val height = minOf(maxWidth / DETAIL_BANNER_RATIO, 150.dp)
        Image(image, contentDescription = null, contentScale = ContentScale.Crop,
            alignment = detailAlignment(banner, maxWidth / height, focus ?: 0),
            modifier = Modifier.fillMaxWidth().height(height).clip(shape)
                .testTag("media-detail-banner").clearAndSetSemantics {})
    }
}

/**
 * Who this transfer is: suggestions with their own covers, a search by title and, behind one disclosure, the
 * less common options. Choosing applies at once and can be undone. Every action is local presentation only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MediaIdentifyPanel(
    state: TransferMediaUiState,
    settings: MediaPrivacySettings,
    onEnableLookup: () -> Unit,
    onLookup: () -> Unit,
    onSearch: (kind: MediaKind, text: String, year: Int?) -> Unit,
    onChoose: (MediaCandidate) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    /** A suggestion's own poster or cover; null when it has none or it can't be loaded. */
    thumbnail: suspend (MediaCandidate) -> android.graphics.Bitmap? = { null },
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
    /** "Also use this for future transfers named …" (saves a removable rule). Argument: true limits it to this TV season. */
    onSaveRule: ((Boolean) -> Unit)? = null,
    /** A saved rule that matches this transfer, with its removal action. */
    ruleSummary: String? = null,
    onRemoveRule: (() -> Unit)? = null,
    /** Refreshes the match's provider details on request; null hides the action. */
    onRefreshDetails: (() -> Unit)? = null,
    refreshingDetails: Boolean = false,
    refreshDetailsMessage: String? = null,
    /** Reverts the last explicit change on this transfer; null when nothing can be undone. */
    onUndo: (() -> Unit)? = null,
    /** List tile fit (null) or square fill at a TileFocus position; null hides the choice. */
    onSquareCrop: ((Int?) -> Unit)? = null,
    onDetailFocus: ((io.github.gamesbyian.chunks.media.TransferMediaAssignment, io.github.gamesbyian.chunks.media.ArtworkRole, Int?) -> Unit)? = null,
    /** Transfers the latest Apply to related can still restore, and the action; 0 hides it. */
    appliedUndoCount: Int = 0,
    onUndoApplied: (() -> Unit)? = null
) {
    var more by rememberSaveable(state.key.value) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MediaMetadataSummaryCompact(state)
        if (state.provisional != null) Text(tr("ui.transfer_media_components.several_works_fit_this_name_the_likeliest",
            "Several works fit this name. The likeliest one's artwork is shown until you choose."),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (!settings.onlineLookupConsent) ConsentCard(onEnableLookup)
        state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text,
            modifier = Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }) }
        if (state.busy) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(tr("ui.transfer_media_components.looking_up", "Looking up…"), style = MaterialTheme.typography.bodySmall)
        }

        val suggestions = state.searchResults ?: state.assignment?.suggestions
        if (!suggestions.isNullOrEmpty()) {
            Text(if (state.searchResults != null) tr("ui.transfer_media_components.search_results", "Search results") else tr("ui.transfer_media_components.possible_matches",
                "Possible matches"), style = MaterialTheme.typography.titleSmall,
                color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
            CandidateList(suggestions, state.assignment?.displayMatch, state.provisional.takeIf { state.searchResults == null }, thumbnail, onChoose)
        }
        if (settings.onlineLookupConsent) ManualSearch(state, onSearch)

        MediaIdentifyApplied(state, related, relatedKept, onApplyToRelated, appliedUndoCount, onUndoApplied, onSaveRule, ruleSummary, onRemoveRule)

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (onUndo != null) TextButton(onClick = onUndo, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.transfer_media_components.undo_last_change",
                "Undo last change")) }
            TextButton(onClick = { more = !more }, modifier = Modifier.heightIn(min = 48.dp)
                .semantics { stateDescription = if (more) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) { Text(if (more) tr("ui.transfer_media_components.fewer_options",
                    "Fewer options") else tr("ui.transfer_media_components.more_options",
                    "More options")) }
        }
        if (more) MediaIdentifyMore(state, settings, onLookup, onReset, groupImages, savedGroups, onApplyGroupImage, onSaveGroupImage,
            onRefreshDetails, refreshingDetails, refreshDetailsMessage, onSquareCrop, onDetailFocus)
    }
}

/** What a choice the person made can also be used for. */
@Composable
private fun MediaIdentifyApplied(
    state: TransferMediaUiState, related: List<io.github.gamesbyian.chunks.media.TransferMediaController.RelatedCandidate>, relatedKept: Int,
    onApplyToRelated: ((List<MediaTransferKey>, Boolean) -> Unit)?, appliedUndoCount: Int, onUndoApplied: (() -> Unit)?,
    onSaveRule: ((Boolean) -> Unit)?, ruleSummary: String?, onRemoveRule: (() -> Unit)?
) {
    val chosen = state.state == MediaAssignmentState.CHOSEN_BY_USER && state.assignment?.stateBeforeImage != MediaAssignmentState.AUTOMATIC &&
        state.match != null
    val season = state.recognition.season.takeIf { state.match?.kind?.isTv == true }
    if (chosen && related.isNotEmpty() && onApplyToRelated != null)
        ApplyToRelated(related, season, chosenImages = chosenImageNames(state.assignment), kept = relatedKept, onApply = onApplyToRelated)
    if (appliedUndoCount > 0 && onUndoApplied != null)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(tr("ui.transfer_media_components.applied_to_related_transfer",
                "Applied to {appliedUndoCount} related transfer{appliedUndoCount, plural, one {.} other {s.}}",
                appliedUndoCount),
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, modifier = Modifier.weight(1f))
            TextButton(onClick = onUndoApplied, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.transfer_media_components.undo_apply",
                "Undo apply")) }
        }
    if (chosen && onSaveRule != null && ruleSummary == null) FutureRuleOffer(season, onSaveRule)
    if (ruleSummary != null) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(ruleSummary, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary, modifier = Modifier.weight(1f))
        if (onRemoveRule != null) TextButton(onClick = onRemoveRule, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.transfer_media_components.remove_rule",
            "Remove rule")) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MediaIdentifyMore(
    state: TransferMediaUiState, settings: MediaPrivacySettings, onLookup: () -> Unit, onReset: () -> Unit,
    groupImages: List<Pair<io.github.gamesbyian.chunks.media.MediaImageGroup, io.github.gamesbyian.chunks.media.TransferMediaController.GroupPreview>>,
    savedGroups: Set<String>,
    onApplyGroupImage: ((io.github.gamesbyian.chunks.media.MediaImageGroup,
        io.github.gamesbyian.chunks.media.TransferMediaController.GroupPreview, List<MediaTransferKey>) -> Unit)?,
    onSaveGroupImage: ((io.github.gamesbyian.chunks.media.MediaImageGroup) -> Unit)?,
    onRefreshDetails: (() -> Unit)?, refreshingDetails: Boolean, refreshDetailsMessage: String?,
    onSquareCrop: ((Int?) -> Unit)?,
    onDetailFocus: ((io.github.gamesbyian.chunks.media.TransferMediaAssignment, io.github.gamesbyian.chunks.media.ArtworkRole, Int?) -> Unit)?
) {
    val match = state.match
    val real = state.displayKind != MediaKind.ADULT
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (settings.onlineLookupConsent) OutlinedButton(onClick = onLookup, enabled = !state.busy && state.recognition.kind != MediaKind.ADULT,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(if (state.assignment == null) tr("ui.transfer_media_components.look_up_online",
                "Look up online") else tr("ui.transfer_media_components.look_up_again",
                "Look up again")) }
        OutlinedButton(onClick = onReset, enabled = state.assignment != null, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.reset_to_automatic",
            "Reset to automatic")) }
        if (match != null && real && onRefreshDetails != null) OutlinedButton(onClick = onRefreshDetails, enabled = !refreshingDetails,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (refreshingDetails) tr("ui.transfer_media_components.refreshing_details", "Refreshing details…") else tr("ui.transfer_media_components.refresh_details_from",
                "Refresh details from {providerName}",
                match.attribution.providerName))
        }
    }
    if (refreshDetailsMessage != null) Text(refreshDetailsMessage, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    if (state.userArtwork != null && onApplyGroupImage != null && onSaveGroupImage != null) groupImages.forEach { (group, preview) ->
        GroupImageOffer(group, preview, group.ref.id in savedGroups, { onApplyGroupImage(group, preview, it) }) { onSaveGroupImage(group) }
    }
    val a = state.assignment
    if (onDetailFocus != null && settings.showArtwork && state.mayShowRealArt && real && a?.userBannerUrl != null) state.banner?.let { bitmap ->
        DetailFocusChooser("banner", bitmap, DETAIL_BANNER_RATIO, a.bannerFocus) {
            onDetailFocus(a, io.github.gamesbyian.chunks.media.ArtworkRole.BANNER, it)
        }
    }
    val tileArt = state.artwork
    if (onSquareCrop != null && tileArt != null && state.mayShowRealArt && a != null && real)
        SquareCropChooser(state, tileArt.width > tileArt.height, onSquareCrop)
    if (a?.attempts?.isNotEmpty() == true) {
        Text(tr("ui.transfer_media_components.why_this_result", "Why this result"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        AttemptList(a.attempts, state.recognition.evidence)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SquareCropChooser(state: TransferMediaUiState, wide: Boolean, onChoose: (Int?) -> Unit) {
    val current = state.assignment?.squareCrop
    Text(tr("ui.transfer_media_components.list_tile", "List tile"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
    Text(tr("ui.transfer_media_components.show_the_whole_image_or_fill_a",
        "Show the whole image, or fill a square tile and choose which part stays in view."),
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    val options = listOf(null to tr("ui.transfer_media_components.whole_image", "Whole image"), -1 to (if (wide) tr("ui.transfer_media_components.fill_left", "Fill, left") else tr("ui.transfer_media_components.fill_top", "Fill, top")), 0 to tr("ui.transfer_media_components.fill_centre",
        "Fill, centre"),
        1 to (if (wide) tr("ui.transfer_media_components.fill_right", "Fill, right") else tr("ui.transfer_media_components.fill_bottom", "Fill, bottom")))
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
    val axis = if (wide) tr("common.left_to_right", "Left to right") else tr("ui.transfer_media_components.top_to_bottom", "Top to bottom")
    TransferMediaArtwork(state.copy(assignment = assignment.copy(squareCrop = choice)), 112.dp,
        description = tr("ui.transfer_media_components.square_tile_preview", "Square tile preview"))
    Text("$axis · $position%", color = ChunksColors.Text)
    io.github.gamesbyian.chunks.ChunksSlider(identity = "tile-focus", value = position.toFloat(), onValueChange = { position = it.roundToInt() },
        valueRange = 0f..100f, steps = 99, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            contentDescription = tr("ui.transfer_media_components.tile_position", "Tile position, {axis}", axis)
        })
    OutlinedButton(onClick = { onChoose(choice) }, enabled = current != choice, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("ui.transfer_media_components.use_preview_position", "Use preview position"))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutomaticFamilyChips(settings: MediaPrivacySettings, onChange: ((MediaPrivacySettings) -> MediaPrivacySettings) -> Unit) {
    Text(tr("ui.transfer_media_components.identify_automatically_for", "Identify automatically for"), style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
    Text(tr("ui.transfer_media_components.turned_off_categories_can_still_be_looked",
        "Turned-off categories can still be looked up from a transfer's details."),
        style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        MediaPrivacySettings.AUTOMATIC_FAMILIES.forEach { (family, label) ->
            val on = family !in settings.automaticOffFamilies
            androidx.compose.material3.FilterChip(selected = on, label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    onChange { current ->
                        val off = current.automaticOffFamilies
                        current.copy(automaticOffFamilies = if (on) off + family else off - family)
                    }
                })
        }
    }
}

/** Options list of saved "use for future ones" rules; removing one keeps choices already made. */
@Composable
fun SavedMediaRulesList(rules: List<io.github.gamesbyian.chunks.media.MediaAssignmentRule>?, modifier: Modifier = Modifier,
                        onRemove: (io.github.gamesbyian.chunks.media.MediaAssignmentRule) -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("ui.transfer_media_components.saved_identification_rules", "Saved identification rules"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text,
            modifier = Modifier.semantics { heading() })
        when {
            rules == null -> Text(tr("common.reading_rules", "Reading rules…"), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            rules.isEmpty() -> Text(tr("ui.transfer_media_components.no_rules_yet_choose_an_identity_for",
                "No rules yet. Choose an identity for a transfer, then use it for future ones."),
                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
            else -> {
                Text(tr("ui.transfer_media_components.new_transfers_matching_a_rule_use_its",
                    "New transfers matching a rule use its identity. Removing a rule keeps choices already made."),
                    style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                rules.asReversed().forEach { rule ->
                    val scope = listOfNotNull(rule.season?.let { tr("ui.transfer_media_components.season_only", "season {value} only", it) }, rule.year?.toString(),
                        ruleImageNames(rule)?.let { tr("ui.transfer_media_components.with_your", "with your {value}", it) }).joinToString(" · ")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(rule.candidate.title, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
                            Text(rule.candidate.kind.label + (if (scope.isEmpty()) "" else " · $scope") +
                                " · " + rule.candidate.attribution.providerName,
                                style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
                        }
                        TextButton(onClick = { onRemove(rule) }, modifier = Modifier.heightIn(min = 48.dp)
                            .semantics { contentDescription = tr("ui.transfer_media_components.remove_rule_for",
                                "Remove rule for {candidateTitle}{season}",
                                rule.candidate.title, (rule.season?.let { tr("ui.transfer_media_components.season_2",
                                " season {value}",
                                it) } ?: "")) }) {
                            Text(tr("common.remove", "Remove")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FutureRuleOffer(season: Int?, onSave: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("ui.transfer_media_components.chosen_poster_and_banner_crops_follow_only",
            "Chosen poster and banner crops follow only the same eligible image."), style = MaterialTheme.typography.bodySmall)
        Text(if (season == null) tr("ui.transfer_media_components.new_transfers_with_this_name_can_use",
            "New transfers with this name can use your choice too.")
            else tr("ui.transfer_media_components.new_transfers_of_this_show_can_use",
                "New transfers of this show can use your choice too, for this season or the whole show."),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (season != null) TextButton(onClick = { onSave(true) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("ui.transfer_media_components.use_for_future_season", "Use for future season {season}", season)) }
            TextButton(onClick = { onSave(false) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (season == null) tr("ui.transfer_media_components.use_for_future_ones", "Use for future ones") else tr("ui.transfer_media_components.use_for_the_whole_show",
                    "Use for the whole show")) }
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
            listOf(false to tr("ui.transfer_media_components.season_3", "Season {season} ({sameSeasonCount})", season, sameSeason!!.size), true to tr("ui.transfer_media_components.whole_show",
                "Whole show ({relatedCount})",
                related.size)).forEach { (whole, label) ->
                androidx.compose.material3.FilterChip(selected = wholeShow == whole, onClick = { wholeShow = whole; done = false },
                    label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        // Only transfers actually shown here can be applied: nothing unseen is ever changed.
        val shown = scoped.take(MAX_RELATED_SHOWN)
        Text(tr("ui.transfer_media_components.also_use_this_for_similar_transfer",
            "Also use this for {shownCount} similar transfer{shownCount, plural, one {} other {s}}?",
            shown.size),
            style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        Text(tr("ui.transfer_media_components.matched_by_the_same_recognized_name_check",
            "Matched by the same recognized name. Check each one; only how Chunks shows them changes."),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        shown.forEach { r ->
            val on = r.key !in excluded
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) {
                excluded = if (it) excluded - r.key else excluded + r.key },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                io.github.gamesbyian.chunks.Checkbox("TransferMediaComponents.1", checked = on, onCheckedChange = null)
                Text(r.originalName, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        if (kept > 0) Text(tr("ui.transfer_media_components.more_you_already_set_yourself_stays_as",
            "{kept} more you already set yourself {kept, plural, one {stays} other {stay}} as {kept, plural, one {it is.} other {they " +
            "are.}}",
            kept), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (scoped.size > shown.size) Text(tr("ui.transfer_media_components.more_are_not_included_apply_again_after",
            "{scopedCount} more are not included; apply again after these to review them.",
            scoped.size - shown.size),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        val chosen = shown.map { it.key }.filter { it !in excluded }
        if (chosenImages != null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(withPoster, role = Role.Checkbox) {
            withPoster = it; done = false }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            io.github.gamesbyian.chunks.Checkbox("TransferMediaComponents.2", checked = withPoster, onCheckedChange = null)
            Text(tr("ui.transfer_media_components.also_use_my_chosen_where_they_fit",
                "Also use my chosen {chosenImages} where {value, select, yes {they fit} other {it fits}}",
                chosenImages, " and " in chosenImages), style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.Text, modifier = Modifier.weight(1f))
        }
        Button(onClick = { onApply(chosen, withPoster); done = true }, enabled = chosen.isNotEmpty() && !done,
            modifier = Modifier.heightIn(min = 48.dp)) { Text(if (done) tr("ui.transfer_media_components.requested", "Requested") else tr("ui.transfer_media_components.apply_to",
                "Apply to {chosenCount}",
                chosen.size)) }
    }
}

/** Shares this transfer's own image with one artist, author or film series: transfers shown now, and ones identified later. */
@Composable
private fun GroupImageOffer(group: io.github.gamesbyian.chunks.media.MediaImageGroup,
                            preview: io.github.gamesbyian.chunks.media.TransferMediaController.GroupPreview,
                            saved: Boolean, onApply: (List<MediaTransferKey>) -> Unit, onSave: () -> Unit) {
    var open by rememberSaveable(group.ref.id) { mutableStateOf(false) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.transfer_media_components.use_this_image_for_other",
            "Use this image for other {groupLabel}…",
            group.label)) }
        return
    }
    val shown = preview.open.take(MAX_RELATED_SHOWN)
    var excluded by remember(preview) { mutableStateOf(emptySet<MediaTransferKey>()) }
    Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("ui.transfer_media_components.other", "Other {groupLabel}", group.label), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        Text(tr("ui.transfer_media_components.matched_by_the_s_own_id_in",
            "Matched by the {noun}'s own ID in each transfer's identification. Only the image changes; each keeps its own title and " +
            "details.",
            group.noun),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (shown.isEmpty()) Text(tr("ui.transfer_media_components.no_other_transfer_here_is_identified_with",
            "No other transfer here is identified with this {noun} and without an image you chose.",
            group.noun),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text)
        shown.forEach { r ->
            val on = r.key !in excluded
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) {
                excluded = if (it) excluded - r.key else excluded + r.key },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                io.github.gamesbyian.chunks.Checkbox("TransferMediaComponents.3", checked = on, onCheckedChange = null)
                Text(r.originalName, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        if (preview.kept > 0) Text(tr("ui.transfer_media_components.more_with_an_image_or_crop_you",
            "{kept} more with an image or crop you chose {kept, plural, one {stays as it is.} other {stay as they are.}}",
            preview.kept),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        if (preview.open.size > shown.size) Text(tr("ui.transfer_media_components.more_are_not_included_apply_again_after_2",
            "{openCount} more are not included; apply again after these to review them.",
            preview.open.size - shown.size),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        val chosen = shown.map { it.key }.filter { it !in excluded }
        if (shown.isNotEmpty()) Button(onClick = { onApply(chosen) }, enabled = chosen.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("ui.transfer_media_components.use_this_image_for", "Use this image for {chosenCount}", chosen.size)) }
        if (saved) Text(tr("ui.transfer_media_components.identified_later_use_your_saved_image_remove",
            "{groupLabel} identified later use your saved image. Remove it in Options, under artwork.",
            group.label.replaceFirstChar(Char::uppercase)),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            TextButton(onClick = onSave, modifier = place) {
                Text(if (saved) tr("ui.transfer_media_components.replace_the_saved_image_with_this_one",
                    "Replace the saved image with this one") else tr("ui.transfer_media_components.also_use_it_for_ones_identified_later",
                    "Also use it for ones identified later")) }
            TextButton(onClick = { open = false }, modifier = place) { Text(tr("common.close", "Close")) }
        }
    }
}

/** Options list of images saved for an artist, author or film series. */
@Composable
fun SavedGroupImagesList(rules: List<io.github.gamesbyian.chunks.media.MediaGroupImageRule>, modifier: Modifier = Modifier,
                         onRemove: (io.github.gamesbyian.chunks.media.MediaGroupImageRule) -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("ui.transfer_media_components.saved_group_images", "Saved group images"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        Text(tr("ui.transfer_media_components.transfers_identified_later_use_these_a_rule",
            "Transfers identified later use these. A rule for one title, and any image you choose yourself, comes first. Removing one " +
            "keeps images already shown."), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        rules.asReversed().forEach { rule ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("common.your_image_for", "Your image for {groupLabel}", rule.group.label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
                TextButton(onClick = { onRemove(rule) }, modifier = Modifier.heightIn(min = 48.dp)
                    .semantics { contentDescription = tr("ui.transfer_media_components.remove_your_image_for",
                        "Remove your image for {groupLabel}",
                        rule.group.label) }) { Text(tr("common.remove", "Remove")) }
            }
        }
    }
}

private const val MAX_RELATED_SHOWN = 60

internal val categoryChoices = listOf(MediaKind.MOVIE, MediaKind.TV_SERIES, MediaKind.MUSIC_ALBUM, MediaKind.BOOK, MediaKind.AUDIOBOOK,
    MediaKind.COMIC, MediaKind.GAME, MediaKind.SOFTWARE, MediaKind.DOCUMENT, MediaKind.ARCHIVE, MediaKind.IMAGE, MediaKind.UNKNOWN)

@Composable
private fun MediaMetadataSummaryCompact(state: TransferMediaUiState) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        TransferMediaArtwork(state, 64.dp)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(state.artMatch?.title ?: state.recognition.title ?: tr("common.unknown_2", "Unknown"), style = MaterialTheme.typography.bodyLarge,
                color = ChunksColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            MediaStateChip(state.state)
        }
    }
}

@Composable
private fun ConsentCard(onEnable: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(ChunksColors.SurfaceRaised, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("ui.transfer_media_components.online_lookup_is_off", "Online lookup is off"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, fontWeight = FontWeight.Bold)
        Text(tr("ui.transfer_media_components.if_you_turn_it_on_chunks_sends",
            "If you turn it on, Chunks sends only a cleaned-up title (plus year, season or episode) to the named media databases. " +
            "Torrent names, links, trackers, file paths and connection details are never sent. Providers can see your network " +
            "address."), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        Button(onClick = onEnable, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.transfer_media_components.turn_on_online_lookup",
            "Turn on online lookup…")) }
    }
}

@Composable
private fun CandidateList(items: List<MediaCandidate>, selected: MediaCandidate?, probable: MediaCandidate?,
                          thumbnail: suspend (MediaCandidate) -> android.graphics.Bitmap?, onChoose: (MediaCandidate) -> Unit) {
    // The same title and year on several rows: say what else is known, so the rows can be told apart.
    val alike = remember(items) { items.groupingBy { it.title.lowercase() to it.year }.eachCount() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.take(12).forEach { c ->
            androidx.compose.runtime.key(c.ref) {
                CandidateRow(c, selected?.ref == c.ref, probable?.ref == c.ref, (alike[c.title.lowercase() to c.year] ?: 1) > 1, thumbnail) { onChoose(c) }
            }
        }
    }
}

@Composable
private fun CandidateRow(c: MediaCandidate, selected: Boolean, probable: Boolean, alike: Boolean,
                         thumbnail: suspend (MediaCandidate) -> android.graphics.Bitmap?, onChoose: () -> Unit) {
    // Null while loading, then its outcome: a picture, or nothing to show.
    val picture by androidx.compose.runtime.produceState<Result<android.graphics.Bitmap?>?>(null, c.ref) { value = Result.success(thumbnail(c)) }
    Row(Modifier.fillMaxWidth().heightIn(min = 84.dp).clip(RoundedCornerShape(12.dp))
        .background(if (selected) ChunksColors.Muted else ChunksColors.Surface)
        .selectable(selected, role = Role.RadioButton, onClick = onChoose).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CandidatePicture(c, picture)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(c.title, style = MaterialTheme.typography.bodyLarge, color = ChunksColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            c.originalTitle?.takeIf { it != c.title }?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                color = ChunksColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(candidateSubtitle(c), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            c.overview?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ChunksColors.Text,
                maxLines = 2, overflow = TextOverflow.Ellipsis) }
            Text(listOfNotNull(if (selected) tr("ui.transfer_media_components.in_use", "✓ In use") else if (probable) "Likeliest" else null, c.attribution.providerName +
                if (alike) " #${c.ref.externalId}" else "").joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
        }
    }
}

@Composable
private fun CandidatePicture(c: MediaCandidate, picture: Result<android.graphics.Bitmap?>?) {
    val bitmap = picture?.getOrNull()
    Box(Modifier.size(46.dp, 68.dp), contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> {
                val fitted = artworkBounds(bitmap.width, bitmap.height, 46f, 68f)
                Image(remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null, contentScale = ContentScale.Fit,
                    modifier = Modifier.size(fitted.first.dp, fitted.second.dp).clip(RoundedCornerShape(6.dp)))
            }
            picture == null && c.artwork.isNotEmpty() -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else -> Text(tr("ui.transfer_media_components.no_image", "No image"), style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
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
        Text(tr("ui.transfer_media_components.search_by_title", "Search by title"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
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
        OutlinedTextField(text, { text = it.take(100) }, label = { Text(tr("ui.transfer_media_components.title", "Title")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch(kind, text, year.toIntOrNull()) }))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(year, { v -> year = v.filter { it.isDigit() }.take(4) }, label = { Text(tr("ui.transfer_media_components.year_optional",
                "Year (optional)")) }, singleLine = true,
                modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            Button(onClick = { onSearch(kind, text, year.toIntOrNull()) }, enabled = text.isNotBlank() && !state.busy,
                modifier = Modifier.heightIn(min = 48.dp)) { GlyphLabel(R.drawable.chunks_glyph_search, tr("common.search", "Search")) }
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
    onChange: ((MediaPrivacySettings) -> MediaPrivacySettings) -> Unit,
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
        if (showHeading) Text(tr("ui.transfer_media_components.media_artwork_info", "Media artwork & info"), style = MaterialTheme.typography.titleMedium, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        SettingSwitch(tr("ui.transfer_media_components.online_lookup", "Online lookup"), tr("ui.transfer_media_components.send_cleaned_up_media_titles_to_enabled",
            "Send cleaned-up media titles to enabled providers. On by default; turn off anytime."),
            settings.onlineLookupConsent) { checked -> onChange { it.copy(onlineLookupConsent = checked) } }
        // Identification and online lookup are independently reversible preferences.
        SettingSwitch(tr("ui.transfer_media_components.identify_automatically", "Identify automatically"), tr("ui.transfer_media_components.identify_eligible_transfers_automatically_while_online_l",
            "Identify eligible transfers automatically while online lookup is enabled."),
            settings.automaticLookup) { checked -> onChange { it.copy(automaticLookup = checked) } }
        if (settings.automaticLookup) AutomaticFamilyChips(settings, onChange)
        SettingSwitch(tr("common.show_artwork", "Show artwork"), tr("ui.transfer_media_components.off_shows_built_in_category_art_everywhere",
            "Off shows built-in category art everywhere."), settings.showArtwork) { checked ->
            onChange { it.copy(showArtwork = checked) }
        }
        SettingSwitch(tr("common.download_artwork", "Download artwork"), tr("ui.transfer_media_components.metadata_can_be_used_without_downloading_images",
            "Metadata can be used without downloading images."), settings.downloadArtwork) { checked ->
            onChange { it.copy(downloadArtwork = checked) }
        }
        SettingSwitch(tr("ui.transfer_media_components.artwork_on_mobile_data", "Artwork on mobile data"), tr("ui.transfer_media_components.download_images_on_metered_networks",
            "Download images on metered networks."), settings.artworkOnMeteredNetwork,
            enabled = settings.downloadArtwork) { checked -> onChange { it.copy(artworkOnMeteredNetwork = checked) } }
        SettingSwitch(tr("ui.transfer_media_components.larger_artwork_in_lists", "Larger artwork in lists"), tr("ui.transfer_media_components.increase_cover_height_where_space_allows_narrow",
            "Increase cover height where space allows. Narrow cards still protect room for text."),
            settings.largeListArtwork) { checked -> onChange { it.copy(largeListArtwork = checked) } }
        SettingSwitch(tr("ui.transfer_media_components.similar_transfers_in_details", "Similar transfers in details"), tr("ui.transfer_media_components.related_transfers_by_confirmed_identity_never_from",
            "Related transfers by confirmed identity; never from names alone."),
            settings.showSimilarTransfers) { checked -> onChange { it.copy(showSimilarTransfers = checked) } }
        SettingSwitch(tr("ui.transfer_media_components.similar_transfers_this_client_only", "Similar transfers: this client only"), tr("ui.transfer_media_components.off_searches_every_client_you_have_set",
            "Off searches every client you have set up."),
            settings.similarSameEnvironmentOnly, enabled = settings.showSimilarTransfers) { checked ->
            onChange { it.copy(similarSameEnvironmentOnly = checked) }
        }
        if (settings.showSimilarTransfers) {
            Text(tr("ui.transfer_media_components.similar_transfers_shown_before_expanding", "Similar transfers shown before expanding"), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                io.github.gamesbyian.chunks.media.MediaSettingsStore.SIMILAR_COUNTS.forEach { count ->
                    androidx.compose.material3.FilterChip(
                        selected = count == settings.similarPreviewCount,
                        onClick = { onChange { it.copy(similarPreviewCount = count) } },
                        label = { Text(count.toString()) },
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }
        }
        Text(tr("ui.transfer_media_components.adult_content_is_never_looked_up_and",
            "Adult content is never looked up and always uses neutral art."), style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)

        val confirmSensitive = rememberSensitiveActionGate()
        Text(tr("ui.transfer_media_components.providers", "Providers"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text, modifier = Modifier.semantics { heading() })
        providers.forEach { p ->
            val on = settings.providerOn(p)
            Column(Modifier.fillMaxWidth().background(ChunksColors.Surface, RoundedCornerShape(12.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingSwitch(p.displayName, p.kinds.map { it.label }.distinct().joinToString(", ") +
                    (if (p.requiresUserKey) (if (configured(p.id)) tr("ui.transfer_media_components.your_key_is_set", " · your key is set") else tr("ui.transfer_media_components.needs_your_own_key",
                        " · needs your own key")) else "") +
                    (if (!p.enabledByDefault) tr("ui.transfer_media_components.off_unless_you_turn_it_on", " · off unless you turn it on") else ""), on) { checked ->
                    onChange { current ->
                        if (p.enabledByDefault) {
                            val disabled = current.disabledProviders
                            current.copy(disabledProviders = if (checked) disabled - p.id else disabled + p.id)
                        } else {
                            val enabled = current.enabledProviders
                            current.copy(enabledProviders = if (checked) enabled + p.id else enabled - p.id)
                        }
                    }
                }
                Text(p.attribution, style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary)
                if (p.requiresUserKey && onSetProviderKey != null) {
                    if (keyEditor == p.id) {
                        SecurePasswordInput(keyText, { keyText = it.trim().take(400) }, label = tr("ui.transfer_media_components.api_key_or_token",
                            "{displayName} API key or token",
                            p.displayName))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onSetProviderKey(p.id, keyText); keyEditor = null; keyText = "" }, enabled = keyText.isNotBlank(),
                                modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("ui.transfer_media_components.save_key", "Save key")) }
                            TextButton(onClick = { keyEditor = null; keyText = "" }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
                                "Cancel")) }
                        }
                    } else ResponsiveActionGroup(maxColumns = 2) { place ->
                        TextButton(onClick = {
                            val edit = { keyEditor = p.id }
                            if (configured(p.id)) confirmSensitive(tr("common.change_a_saved_key", "Change a saved key"), edit) else edit()
                        }, modifier = place) { Text(if (configured(p.id)) tr("common.replace_key", "Replace key…") else tr("ui.transfer_media_components.add_your_key",
                            "Add your key…")) }
                        if (configured(p.id)) TextButton(onClick = { confirmSensitive(tr("common.remove_a_saved_key", "Remove a saved key")) { onSetProviderKey(p.id, null) } }, modifier = place) { Text(tr("ui.transfer_media_components.remove_key",
                            "Remove key")) }
                    }
                }
            }
        }
        Text(cacheSummary, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
        OutlinedButton(onClick = onClearData, modifier = Modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = ChunksColors.Text)) { Text(tr("ui.transfer_media_components.clear_artwork_matches_lookup_history",
                "Clear artwork, matches & lookup history")) }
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
    val axis = if (wide) tr("common.left_to_right", "Left to right") else tr("ui.transfer_media_components.top_to_bottom", "Top to bottom")
    Text(tr("ui.transfer_media_components.detail_preview", "Detail {label} preview · {axis} · {percent}%", label, axis, percent), color = ChunksColors.Text)
    if (ratio == 3f) MediaDetailBanner(bitmap, focus, null)
    else Image(remember(bitmap) { bitmap.asImageBitmap() }, contentDescription = null,
        contentScale = ContentScale.Crop, alignment = detailAlignment(bitmap, ratio, focus),
        modifier = Modifier.size(96.dp, 144.dp))
    io.github.gamesbyian.chunks.ChunksSlider(identity = "detail-focus-$label", value = percent.toFloat(), onValueChange = { percent = it.roundToInt() },
        valueRange = 0f..100f, steps = 99, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
            contentDescription = tr("ui.transfer_media_components.detail_position", "Detail {label} position, {axis}", label, axis)
        })
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ choose(focus) }, enabled = current != focus, modifier = place) {
            Text(tr("ui.transfer_media_components.use_position_for_this_transfer", "Use {label} position for this transfer", label))
        }
        if (current != null) TextButton({ choose(null) }, modifier = place) {
            Text(tr("ui.transfer_media_components.show_whole", "Show whole {label}", label))
        }
    }
}
