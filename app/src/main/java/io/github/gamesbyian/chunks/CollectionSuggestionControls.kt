package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaConfidence
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaRelationBridge
import io.github.gamesbyian.chunks.model.MediaCreditRole
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.organize.Classifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal data class CollectionNameSuggestion(val collection: String, val evidence: String)

/** A collection name implied by a confirmed identity: the show, the comic series, the album artist or book author. */
internal fun identifiedCollectionSuggestion(match: io.github.gamesbyian.chunks.media.MediaCandidate?): CollectionNameSuggestion? {
    match ?: return null
    val source = match.attribution.providerName
    val (name, what) = when {
        match.kind.isTv -> match.title to tr("common.tv_series", "TV series")
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.MOVIE -> (match.franchise?.name ?: return null) to tr("common.film_series",
            "film series")
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.GAME -> (match.franchise?.name ?: return null) to tr("collection_suggestion_controls.game_series",
            "game series")
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.COMIC ||
            match.kind == io.github.gamesbyian.chunks.media.MediaKind.MAGAZINE -> match.title to match.kind.label.lowercase()
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.MUSIC_ALBUM -> (MediaRelationBridge.credits(match).firstOrNull { it.role == MediaCreditRole.PERFORMER }?.displayName ?: return null) to tr("collection_suggestion_controls.album_artist",
            "album artist")
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.BOOK ||
            match.kind == io.github.gamesbyian.chunks.media.MediaKind.AUDIOBOOK -> (MediaRelationBridge.credits(match).firstOrNull { it.role == MediaCreditRole.WRITER }?.displayName ?: return null) to "author"
        else -> return null
    }
    val clean = CollectionMembershipRules.cleanName(name) ?: return null
    return CollectionNameSuggestion(clean, tr("collection_suggestion_controls.confirmed_identity_from",
        "Confirmed identity: {what} from {source}.",
        what, source))
}

/** Provider evidence can suggest existing genre or credit groups without creating a taxonomy. */
internal fun confirmedCollectionChoices(match: MediaCandidate?, registered: List<String>): List<CollectionNameSuggestion> {
    if (match == null || match.kind == MediaKind.ADULT) return emptyList()
    val source = match.attribution.providerName
    return buildList<CollectionNameSuggestion> {
        fun registeredName(name: String) = registered.firstOrNull { it.equals(name, ignoreCase = true) }
        identifiedCollectionSuggestion(match)?.let { add(it.copy(collection = registeredName(it.collection) ?: it.collection)) }
        // A provider may give the same person several IDs. Group only for the editor label,
        // retaining each role without asserting that matching names establish identity.
        val credits = MediaRelationBridge.credits(match).mapNotNull { credit ->
            val clean = CollectionMembershipRules.cleanName(credit.displayName) ?: return@mapNotNull null
            val role = when (credit.role) {
                MediaCreditRole.DIRECTOR -> "director"
                MediaCreditRole.COMPOSER -> "composer"
                MediaCreditRole.ACTOR -> "cast"
                MediaCreditRole.WRITER -> if (match.kind in setOf(MediaKind.BOOK, MediaKind.AUDIOBOOK)) "author" else "writer"
                MediaCreditRole.PERFORMER -> if (match.kind == MediaKind.MUSIC_ALBUM) tr("collection_suggestion_controls.album_artist",
                    "album artist") else "performer"
                MediaCreditRole.BIOGRAPHICAL_SUBJECT -> "subject"
            }
            (registeredName(clean) ?: clean) to role
        }.groupBy { it.first.lowercase(java.util.Locale.ROOT) }
        for (group in credits.values.sortedByDescending { it.first().first in registered }.take(8)) {
            val roles = group.map { it.second }.distinct().joinToString(", ")
            add(CollectionNameSuggestion(group.first().first, tr("collection_suggestion_controls.confirmed_from",
                "Confirmed {roles} from {source}.",
                roles, source)))
        }
        for (topic in match.creatorRefs.filter { it.id.startsWith("wikidata:topic:") }.take(2)) {
            val existing = registeredName(topic.name) ?: continue
            add(CollectionNameSuggestion(existing, tr("collection_suggestion_controls.subject_from_matches_this_collection",
                "Subject from {source} matches this Collection.",
                source)))
        }
        for (genre in match.genres.take(8)) {
            val existing = registered.firstOrNull { it.equals(genre.trim(), ignoreCase = true) } ?: continue
            add(CollectionNameSuggestion(existing, tr("collection_suggestion_controls.genre_from_matches_this_collection",
                "Genre from {source} matches this Collection.",
                source)))
        }
    }.distinctBy { it.collection.lowercase(java.util.Locale.ROOT) }
}

/** A name hint never confirms an identity. Weaker hints may only reuse an exact saved name. */
internal fun offlineCollectionChoice(hint: io.github.gamesbyian.chunks.media.MediaRecognition?,
                                     registered: List<String>): CollectionNameSuggestion? {
    if (hint == null || hint.isSensitive || "multi-work-pack" in hint.ambiguities ||
        "multiple-episode-markers" in hint.ambiguities) return null
    val (candidate, evidence) = when {
        hint.kind.isTv && hint.season != null -> hint.title to tr("common.tv_series", "TV series")
        hint.kind == MediaKind.MUSIC_ALBUM -> hint.artist to tr("collection_suggestion_controls.album_artist", "album artist")
        hint.kind == MediaKind.BOOK || hint.kind == MediaKind.AUDIOBOOK -> hint.artist to "author"
        hint.kind == MediaKind.COMIC && hint.issue != null -> hint.title to tr("collection_suggestion_controls.comic_series",
            "comic series")
        hint.kind == MediaKind.MAGAZINE && hint.issueDate != null -> hint.title to "periodical"
        else -> return null
    }
    val clean = CollectionMembershipRules.cleanName(candidate ?: return null) ?: return null
    val existing = registered.firstOrNull { it.equals(clean, ignoreCase = true) }
    if (hint.confidence == MediaConfidence.NONE || (hint.confidence == MediaConfidence.LOW && existing == null)) return null
    return CollectionNameSuggestion(existing ?: clean, tr("collection_suggestion_controls.possible_from_offline_recognition_check_the_name",
        "Possible {evidence} from offline recognition. Check the name before saving.",
        evidence))
}

internal fun collectionNameSuggestions(originalName: String, rules: List<CollectionNameRegistry.NameRule>,
                                       registeredNames: List<String>,
                                       identified: CollectionNameSuggestion? = null): List<CollectionNameSuggestion> = buildList {
    identified?.let { add(it) }
    for (rule in rules) {
        if (rule.collection in registeredNames && rule.matches(originalName))
            add(CollectionNameSuggestion(rule.collection, tr("collection_suggestion_controls.saved_original_name_rule_matched",
                "Saved original-name rule matched “{phrase}”.",
                rule.phrase)))
    }
    Classifier.collectionHint(originalName)?.let { collection ->
        add(CollectionNameSuggestion(collection, tr("collection_suggestion_controls.offline_classification_recognized_the_franchise_in_the",
            "Offline classification recognized the franchise in the original name.")))
    }
}.distinctBy { it.collection.lowercase(java.util.Locale.ROOT) }

/** Suggested Collections for this transfer inside the Collections editor, and the rules behind them. */
@Composable
internal fun CollectionSuggestionControls(scope: String, originalName: String, registry: CollectionNameRegistry,
                                          membershipRevision: Int, owner: DetailCopyOwner,
                                          mediaKey: io.github.gamesbyian.chunks.media.MediaTransferKey? = null,
                                          listed: (String) -> Boolean, shown: (List<String>) -> Unit, onAdd: (String) -> Unit) {
    val media = io.github.gamesbyian.chunks.media.LocalTransferMediaController.current
    val assignment = media?.assignmentRevision?.collectAsState()?.value
    val evidenceRevision = media?.fileEvidenceRevision?.collectAsState()?.value
    var identified by remember(scope, owner.generation, originalName, mediaKey, media, assignment, evidenceRevision, membershipRevision) {
        mutableStateOf(emptyList<CollectionNameSuggestion>())
    }
    val coroutine = rememberCoroutineScope()
    val currentOwner by rememberUpdatedState(owner)
    var loading by remember(scope, owner.generation) { mutableStateOf(false) }
    var data by remember(scope, owner.generation) { mutableStateOf<Pair<List<String>, List<CollectionNameRegistry.NameRule>?>?>(null) }
    var revision by remember(scope, owner.generation) { mutableIntStateOf(0) }
    var manage by remember(scope, owner.generation) { mutableStateOf(false) }
    var phrase by remember(scope, owner.generation) { mutableStateOf("") }
    var collection by remember(scope, owner.generation) { mutableStateOf<String?>(null) }
    var status by remember(scope, owner.generation) { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun allowed() = currentOwner.generation == owner.generation && currentOwner.current()
    LaunchedEffect(scope, membershipRevision, owner.generation, revision, originalName, mediaKey, media, assignment, evidenceRevision) {
        if (allowed()) {
            loading = true
            val saved = withContext(Dispatchers.IO) { registry.names(scope) to registry.nameRules(scope) }
            val fromIdentity = withContext(Dispatchers.IO) {
                val match = mediaKey?.let { media?.confirmedMatch(it) }
                if (match != null) confirmedCollectionChoices(match, saved.first)
                else listOfNotNull(offlineCollectionChoice(mediaKey?.let { media?.collectionHint(it, originalName) }, saved.first))
            }
            if (allowed()) {
                identified = fromIdentity
                data = saved
                loading = false
            }
        }
    }
    fun edit(done: String, change: () -> Boolean) {
        if (loading || !allowed()) return
        loading = true
        coroutine.launch {
            try {
                val saved = withContext(Dispatchers.IO) { change() }
                if (allowed()) {
                    status = if (saved) done else tr("collection_suggestion_controls.the_collection_rule_change_could_not_be",
                        "The Collection rule change could not be confirmed.")
                    revision++
                }
            } finally { loading = false }
        }
    }
    val (registeredNames, rules) = data ?: return
    if (!allowed()) return
    val suggestions = (identified + collectionNameSuggestions(originalName, rules.orEmpty(), registeredNames))
        .distinctBy { it.collection.lowercase(java.util.Locale.ROOT) }.filterNot { listed(it.collection) }
    LaunchedEffect(suggestions) { shown(suggestions.map { it.collection }) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (suggestions.isNotEmpty()) CollectionsHeading(tr("common.suggested", "Suggested"))
        suggestions.forEach { suggestion ->
            CollectionCheck(suggestion.collection, false, !loading, suggestion.evidence) {
                if (allowed()) onAdd(suggestion.collection)
            }
        }
        if (rules == null) Text(tr("collection_suggestion_controls.saved_collection_rules_are_unavailable",
            "Saved Collection rules are unavailable."))
        else OutlinedButton(onClick = { manage = !manage }, enabled = !loading, modifier = target) {
            Text(if (manage) tr("collection_suggestion_controls.close_collection_rules", "Close Collection rules") else tr("collection_suggestion_controls.manage_collection_rules",
                "Manage Collection rules"))
        }
        if (manage && rules != null) {
            rules.forEach { rule ->
                Text(tr("collection_suggestion_controls.when_the_original_name_contains",
                    "{collection} when the original name contains “{phrase}”",
                    rule.collection, rule.phrase))
                if (rule.collection !in registeredNames) Text(tr("collection_suggestion_controls.the_collection_name_is_no_longer_registered",
                    "The Collection name is no longer registered."))
                OutlinedButton(onClick = { edit(tr("collection_suggestion_controls.collection_rule_removed", "Collection rule removed.")) { registry.removeNameRule(scope, rule, ::allowed) } },
                    enabled = !loading, modifier = target) { Text(tr("collection_suggestion_controls.remove_rule_for",
                        "Remove rule for {phrase}",
                        rule.phrase)) }
            }
            if (registeredNames.isEmpty()) Text(tr("collection_suggestion_controls.save_a_collection_name_to_use_it",
                "Save a Collection name to use it in a rule."))
            else if (rules.size >= 16) Text(tr("collection_suggestion_controls.remove_an_existing_collection_rule_to_make",
                "Remove an existing Collection rule to make room."))
            else {
                OutlinedTextField(phrase, { if (it.length <= 96) phrase = it }, label = { Text(tr("collection_suggestion_controls.original_name_contains",
                    "Original name contains")) },
                    singleLine = true, enabled = !loading, modifier = target)
                registeredNames.forEach { name ->
                    FilterChip(selected = collection == name, onClick = { collection = name }, enabled = !loading,
                        label = { Text(name) }, modifier = Modifier.heightIn(min = 48.dp))
                }
                val destination = collection
                val criterion = phrase.trim()
                OutlinedButton(onClick = {
                    if (destination != null) edit(tr("collection_suggestion_controls.collection_rule_saved", "Collection rule saved.")) {
                        registry.saveNameRule(scope, criterion, destination, ::allowed)
                    }
                }, enabled = !loading && destination in registeredNames && CollectionNameRegistry.NameRule.validPhrase(criterion),
                    modifier = target) { Text(tr("collection_suggestion_controls.save_suggestion_rule", "Save suggestion rule")) }
            }
        }
        status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}
