package io.github.gamesbyian.chunks.media.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.model.MediaRelationEvidence
import io.github.gamesbyian.chunks.model.MediaRelationKind
import io.github.gamesbyian.chunks.model.RelatedTransferCandidate
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.l10n.tr

/** What the host knows about a related row from its existing inventory (no extra RPC). */
data class SimilarTransferDisplay(
    val name: String,
    /** The environment's user-visible name; always shown as text, colour is only an accent. */
    val environmentName: String,
    val environmentColor: Color,
    val statusText: String,
    /** True when the row comes from a cached, offline or stale observation. */
    val stale: Boolean = false
)

/** Specific, evidence-derived wording (SHARED-MEDIA-IDENTITY "relationship labels"). */
fun similarRelationLabel(c: RelatedTransferCandidate, targetEnvironmentName: String): String {
    return relationLabel(c.evidence.first(), targetEnvironmentName) + memberCoverage(c)
}

private fun memberCoverage(c: RelatedTransferCandidate): String =
    if (c.observedMembers > 1 && c.matchedMembers < c.observedMembers && c.matchedMembers > 0)
        " (${c.matchedMembers} of ${c.observedMembers})" else ""

private fun relationLabel(first: MediaRelationEvidence, targetEnvironmentName: String): String =
    when (first.kind) {
        MediaRelationKind.SAME_TORRENT -> tr("ui.similar_transfers_section.also_on",
            "Also on {targetEnvironmentName}",
            targetEnvironmentName)
        MediaRelationKind.SAME_WORK -> tr("ui.similar_transfers_section.same_work", "Same work")
        MediaRelationKind.ADJACENT_EPISODE -> tr("ui.similar_transfers_section.nearby_episode", "Nearby episode")
        MediaRelationKind.ADAPTATION -> tr("ui.similar_transfers_section.adaptation_of_the_same_work", "Adaptation of the same work")
        MediaRelationKind.COMES_AFTER -> tr("ui.similar_transfers_section.comes_after_this", "Comes after this")
        MediaRelationKind.COMES_BEFORE -> tr("ui.similar_transfers_section.comes_before_this", "Comes before this")
        MediaRelationKind.SOURCE_WORK -> tr("ui.similar_transfers_section.this_is_based_on_it", "This is based on it")
        MediaRelationKind.BASED_ON_THIS -> tr("ui.similar_transfers_section.based_on_this", "Based on this")
        MediaRelationKind.SAME_SERIES -> tr("ui.similar_transfers_section.same_series", "Same series")
        MediaRelationKind.SAME_UNIVERSE -> first.name?.let { tr("ui.similar_transfers_section.same_universe", "Same universe: {value}", it) } ?: tr("ui.similar_transfers_section.same_universe_2",
            "Same universe")
        MediaRelationKind.SAME_CHARACTER -> first.name?.let { tr("ui.similar_transfers_section.same_character",
            "Same character: {value}",
            it) } ?: tr("ui.similar_transfers_section.same_character_2",
            "Same character")
        MediaRelationKind.SHARED_WRITER -> first.name?.let { tr("ui.similar_transfers_section.same_writer", "Same writer: {value}", it) } ?: tr("ui.similar_transfers_section.same_writer_2",
            "Same writer")
        MediaRelationKind.BIOGRAPHICAL_SUBJECT_AND_ARTIST -> first.name?.let { tr("ui.similar_transfers_section.about", "About {value}", it) } ?: tr("ui.similar_transfers_section.about_the_artist",
            "About the artist")
        MediaRelationKind.SAME_COMPOSER -> first.name?.let { tr("ui.similar_transfers_section.same_composer", "Same composer · {value}", it) } ?: tr("ui.similar_transfers_section.same_composer_2",
            "Same composer")
        MediaRelationKind.COMPOSER_AND_ARTIST -> first.name?.let { tr("ui.similar_transfers_section.composer_and_artist",
            "Composer and artist · {value}",
            it) } ?: tr("ui.similar_transfers_section.composer_and_artist_2",
            "Composer and artist")
        MediaRelationKind.SAME_ARTIST -> first.name?.let { tr("ui.similar_transfers_section.same_artist", "Same artist: {value}", it) } ?: tr("ui.similar_transfers_section.same_artist_2",
            "Same artist")
        MediaRelationKind.SHARED_DIRECTOR -> first.name?.let { tr("ui.similar_transfers_section.same_director",
            "Same director · {value}",
            it) } ?: tr("ui.similar_transfers_section.same_director_2",
            "Same director")
        MediaRelationKind.SHARED_ACTOR -> first.name?.let { tr("ui.similar_transfers_section.featuring", "Featuring {value}", it) } ?: tr("ui.similar_transfers_section.shared_cast",
            "Shared cast")
        MediaRelationKind.SHARED_TOPIC -> first.name?.let { tr("ui.similar_transfers_section.also_about", "Also about {value}", it) } ?: tr("ui.similar_transfers_section.related_topic",
            "Related topic")
    }

/** Which catalogs state the facts behind a reason; a torrent match needs none. */
private fun statedBy(evidence: List<MediaRelationEvidence>): String =
    evidence.flatMap { it.statedBy }.distinct().sorted().joinToString().let { if (it.isEmpty()) "" else tr("ui.similar_transfers_section.stated_by",
        "Stated by {value}",
        it) }

@Composable
private fun RelationReasons(candidate: RelatedTransferCandidate, display: SimilarTransferDisplay) {
    // The first reason is already the row's label; here it adds only who states it.
    val stated = remember(candidate, display.environmentName) {
        candidate.evidence.groupBy { relationLabel(it, display.environmentName) }.map { (label, same) -> label to statedBy(same) }
    }
    val reasons = stated.drop(1)
    val source = stated.first().second
    if (reasons.isEmpty() && source.isEmpty()) return
    var shown by remember(candidate, display) { mutableStateOf(0) }
    val button = Modifier.heightIn(min = 48.dp)
    TextButton(onClick = { shown = if (shown == 0) 5 else 0 }, modifier = button.semantics {
        contentDescription = (if (shown == 0) tr("ui.similar_transfers_section.show", "Show") else tr("ui.similar_transfers_section.hide", "Hide")) +
            (if (reasons.isEmpty()) tr("ui.similar_transfers_section.why", " why {displayName}", display.name) else tr("ui.similar_transfers_section.other_matches_for",
                " other matches for {displayName}",
                display.name)) +
            (if (reasons.isEmpty()) tr("ui.similar_transfers_section.is_related_on",
                " is related on {environmentName}",
                display.environmentName) else tr("ui.similar_transfers_section.on",
                " on {environmentName}",
                display.environmentName))
    }) {
        Text(when {
            reasons.isEmpty() -> if (shown == 0) tr("ui.similar_transfers_section.why_related", "Why related") else tr("common.hide_why", "Hide why")
            shown == 0 -> tr("ui.similar_transfers_section.more_reasons", "More reasons ({reasonsCount})", reasons.size)
            else -> tr("ui.similar_transfers_section.hide_other_reasons", "Hide other reasons")
        })
    }
    if (shown == 0) return
    if (source.isNotEmpty()) Text(source, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    if (candidate.observedMembers > 1 && candidate.matchedMembers > 0)
        Text(tr("ui.similar_transfers_section.across_all_reasons_of_items_match",
            "Across all reasons, {matchedMembers} of {observedMembers} items match.",
            candidate.matchedMembers, candidate.observedMembers),
            style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    for ((reason, by) in reasons.take(shown)) {
        Text(reason, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text)
        if (by.isNotEmpty()) Text(by, style = MaterialTheme.typography.bodySmall, color = ChunksColors.TextSecondary)
    }
    if (shown < reasons.size) TextButton(onClick = { shown += 5 }, modifier = button) { Text(tr("ui.similar_transfers_section.show_more_reasons",
        "Show more reasons")) }
}

/**
 * Compact "Similar transfers" for expanded details. Renders nothing when there are no candidates.
 * The host supplies already-authorized, privacy-filtered candidates (e.g. from
 * `MediaRelationIndex.similar` over `MediaRelationBridge.members(...)`) and resolves each to display
 * facts from its existing inventory; [onOpen] navigates to that exact environment + transfer.
 */
@Composable
fun SimilarTransfersSection(
    candidates: List<RelatedTransferCandidate>,
    display: (UnifiedTransferKey) -> SimilarTransferDisplay?,
    onOpen: (UnifiedTransferKey) -> Unit,
    modifier: Modifier = Modifier,
    defaultLimit: Int = 5
) {
    val rows = candidates.mapNotNull { c -> display(c.key)?.let { c to it } }
    var showAll by rememberSaveable(defaultLimit) { mutableStateOf(false) }
    if (rows.isEmpty()) return
    val visible = if (showAll) rows else rows.take(defaultLimit)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("ui.similar_transfers_section.similar_transfers", "Similar transfers"), style = MaterialTheme.typography.titleSmall, color = ChunksColors.Text,
            modifier = Modifier.semantics { heading() })
        visible.forEach { (c, d) ->
            val label = similarRelationLabel(c, d.environmentName)
            val spoken = listOfNotNull(d.name, label, d.environmentName, d.statusText, if (d.stale) tr("ui.similar_transfers_section.cached_may_be_out_of_date",
                "cached, may be out of date") else null)
                .joinToString(", ")
            Row(Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min).heightIn(min = 56.dp).clip(io.github.gamesbyian.chunks.TransferShapes.card(c.key)).background(ChunksColors.Surface)
                .clickable(role = Role.Button, onClickLabel = tr("ui.similar_transfers_section.open_transfer", "Open transfer")) { onOpen(c.key) }
                .semantics(mergeDescendants = true) { contentDescription = spoken },
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(5.dp).fillMaxHeight().background(d.environmentColor).clearAndSetSemantics {})
                Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = ChunksColors.TextSecondary, fontWeight = FontWeight.SemiBold)
                    Text(d.name, style = MaterialTheme.typography.bodyMedium, color = ChunksColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(tr("ui.similar_transfers_section.cached",
                        "{environmentName} · {statusText}{stale, select, yes { · cached} other {}}",
                        d.environmentName, d.statusText, d.stale),
                        style = MaterialTheme.typography.labelSmall, color = ChunksColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            RelationReasons(c, d)
        }
        if (rows.size > defaultLimit) TextButton(onClick = { showAll = !showAll }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (showAll) tr("ui.similar_transfers_section.show_fewer", "Show fewer") else tr("ui.similar_transfers_section.show_all", "Show all {rowsCount}", rows.size))
        }
    }
}
