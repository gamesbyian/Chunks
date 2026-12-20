package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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

internal data class CollectionNameSuggestion(val collection: String, val evidence: String)

/** A collection name implied by a confirmed identity: the show, the comic series, the album artist or book author. */
internal fun identifiedCollectionSuggestion(match: io.github.gamesbyian.chunks.media.MediaCandidate?): CollectionNameSuggestion? {
    match ?: return null
    val source = match.attribution.providerName
    val (name, what) = when {
        match.kind.isTv -> match.title to "TV series"
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.MOVIE -> (match.franchise?.name ?: return null) to "film series"
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.GAME -> (match.franchise?.name ?: return null) to "game series"
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.COMIC ||
            match.kind == io.github.gamesbyian.chunks.media.MediaKind.MAGAZINE -> match.title to match.kind.label.lowercase()
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.MUSIC_ALBUM -> (MediaRelationBridge.credits(match).firstOrNull { it.role == MediaCreditRole.PERFORMER }?.displayName ?: return null) to "album artist"
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.BOOK ||
            match.kind == io.github.gamesbyian.chunks.media.MediaKind.AUDIOBOOK -> (MediaRelationBridge.credits(match).firstOrNull { it.role == MediaCreditRole.WRITER }?.displayName ?: return null) to "author"
        else -> return null
    }
    val clean = CollectionMembershipRules.cleanName(name) ?: return null
    return CollectionNameSuggestion(clean, "Confirmed identity: $what from $source.")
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
                MediaCreditRole.PERFORMER -> if (match.kind == MediaKind.MUSIC_ALBUM) "album artist" else "performer"
                MediaCreditRole.BIOGRAPHICAL_SUBJECT -> "subject"
            }
            (registeredName(clean) ?: clean) to role
        }.groupBy { it.first.lowercase(java.util.Locale.ROOT) }
        for (group in credits.values.sortedByDescending { it.first().first in registered }.take(8)) {
            val roles = group.map { it.second }.distinct().joinToString(", ")
            add(CollectionNameSuggestion(group.first().first, "Confirmed $roles from $source."))
        }
        for (topic in match.creatorRefs.filter { it.id.startsWith("wikidata:topic:") }.take(2)) {
            val existing = registeredName(topic.name) ?: continue
            add(CollectionNameSuggestion(existing, "Subject from $source matches this Collection."))
        }
        for (genre in match.genres.take(8)) {
            val existing = registered.firstOrNull { it.equals(genre.trim(), ignoreCase = true) } ?: continue
            add(CollectionNameSuggestion(existing, "Genre from $source matches this Collection."))
        }
    }.distinctBy { it.collection.lowercase(java.util.Locale.ROOT) }
}

/** A name hint never confirms an identity. Weaker hints may only reuse an exact saved name. */
internal fun offlineCollectionChoice(hint: io.github.gamesbyian.chunks.media.MediaRecognition?,
                                     registered: List<String>): CollectionNameSuggestion? {
    if (hint == null || hint.isSensitive || "multi-work-pack" in hint.ambiguities ||
        "multiple-episode-markers" in hint.ambiguities) return null
    val (candidate, evidence) = when {
        hint.kind.isTv && hint.season != null -> hint.title to "TV series"
        hint.kind == MediaKind.MUSIC_ALBUM -> hint.artist to "album artist"
        hint.kind == MediaKind.BOOK || hint.kind == MediaKind.AUDIOBOOK -> hint.artist to "author"
        hint.kind == MediaKind.COMIC && hint.issue != null -> hint.title to "comic series"
        hint.kind == MediaKind.MAGAZINE && hint.issueDate != null -> hint.title to "periodical"
        else -> return null
    }
    val clean = CollectionMembershipRules.cleanName(candidate ?: return null) ?: return null
    val existing = registered.firstOrNull { it.equals(clean, ignoreCase = true) }
    if (hint.confidence == MediaConfidence.NONE || (hint.confidence == MediaConfidence.LOW && existing == null)) return null
    return CollectionNameSuggestion(existing ?: clean, "Possible $evidence from offline recognition. Check the name before saving.")
}

internal fun collectionNameSuggestions(originalName: String, rules: List<CollectionNameRegistry.NameRule>,
                                       registeredNames: List<String>,
                                       identified: CollectionNameSuggestion? = null): List<CollectionNameSuggestion> = buildList {
    identified?.let { add(it) }
    for (rule in rules) {
        if (rule.collection in registeredNames && rule.matches(originalName))
            add(CollectionNameSuggestion(rule.collection, "Saved original-name rule matched “${rule.phrase}”."))
    }
    val inferred = Classifier.suggest(originalName)
    inferred.collection?.let { collection ->
        add(CollectionNameSuggestion(collection, "Offline classification recognized the franchise in the original name."))
    }
}.distinctBy { it.collection.lowercase(java.util.Locale.ROOT) }

@Composable
internal fun CollectionSuggestionControls(scope: String, originalName: String, registry: CollectionNameRegistry,
                                          membershipRevision: Int, owner: DetailCopyOwner,
                                          mediaKey: io.github.gamesbyian.chunks.media.MediaTransferKey? = null,
                                          onUse: (String) -> Unit) {
    val media = io.github.gamesbyian.chunks.media.LocalTransferMediaController.current
    val assignment = media?.assignmentRevision?.collectAsState()?.value
    val evidenceRevision = media?.fileEvidenceRevision?.collectAsState()?.value
    var identified by remember(scope, owner.generation, originalName, mediaKey, media, assignment, evidenceRevision, membershipRevision) {
        mutableStateOf(emptyList<CollectionNameSuggestion>())
    }
    val coroutine = rememberCoroutineScope()
    val currentOwner by rememberUpdatedState(owner)
    var opened by remember(scope, owner.generation) { mutableStateOf(false) }
    var loading by remember(scope, owner.generation) { mutableStateOf(false) }
    var data by remember(scope, owner.generation) { mutableStateOf<Pair<List<String>, List<CollectionNameRegistry.NameRule>?>?>(null) }
    var revision by remember(scope, owner.generation) { mutableIntStateOf(0) }
    var manage by remember(scope, owner.generation) { mutableStateOf(false) }
    var phrase by remember(scope, owner.generation) { mutableStateOf("") }
    var collection by remember(scope, owner.generation) { mutableStateOf<String?>(null) }
    var status by remember(scope, owner.generation) { mutableStateOf<String?>(null) }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun allowed() = currentOwner.generation == owner.generation && currentOwner.current()
    LaunchedEffect(opened, scope, membershipRevision, owner.generation, revision, originalName, mediaKey, media, assignment, evidenceRevision) {
        if (opened && allowed()) {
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
                    status = if (saved) done else "The Collection rule change could not be confirmed."
                    revision++
                }
            } finally { loading = false }
        }
    }
    OutlinedButton(onClick = { if (allowed()) opened = !opened }, modifier = target) {
        Text(if (opened) "Hide collection suggestions" else "Review collection suggestions")
    }
    val confirmed = data
    if (!opened || !allowed()) return
    if (confirmed == null) {
        Text("Reading Collection rules…")
        return
    }
    val (registeredNames, rules) = confirmed
    val suggestions = (identified + collectionNameSuggestions(originalName, rules.orEmpty(), registeredNames))
        .distinctBy { it.collection.lowercase(java.util.Locale.ROOT) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (suggestions.isEmpty()) Text("No Collection suggestion matched the original torrent name or its identity.")
        suggestions.forEach { suggestion ->
            Text(suggestion.collection, style = MaterialTheme.typography.titleSmall)
            Text(suggestion.evidence, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { if (allowed()) onUse(suggestion.collection) }, enabled = !loading, modifier = target) {
                Text("Use ${suggestion.collection} in the editor")
            }
        }
        if (rules == null) Text("Saved Collection rules are unavailable.")
        else OutlinedButton(onClick = { manage = !manage }, enabled = !loading, modifier = target) {
            Text(if (manage) "Close Collection rules" else "Manage Collection rules")
        }
        if (manage && rules != null) {
            rules.forEach { rule ->
                Text("${rule.collection} when the original name contains “${rule.phrase}”")
                if (rule.collection !in registeredNames) Text("The Collection name is no longer registered.")
                OutlinedButton(onClick = { edit("Collection rule removed.") { registry.removeNameRule(scope, rule, ::allowed) } },
                    enabled = !loading, modifier = target) { Text("Remove rule for ${rule.phrase}") }
            }
            if (registeredNames.isEmpty()) Text("Save a Collection name to use it in a rule.")
            else if (rules.size >= 16) Text("Remove an existing Collection rule to make room.")
            else {
                OutlinedTextField(phrase, { if (it.length <= 96) phrase = it }, label = { Text("Original name contains") },
                    singleLine = true, enabled = !loading, modifier = target)
                registeredNames.forEach { name ->
                    FilterChip(selected = collection == name, onClick = { collection = name }, enabled = !loading,
                        label = { Text(name) }, modifier = Modifier.heightIn(min = 48.dp))
                }
                val destination = collection
                val criterion = phrase.trim()
                OutlinedButton(onClick = {
                    if (destination != null) edit("Collection rule saved.") {
                        registry.saveNameRule(scope, criterion, destination, ::allowed)
                    }
                }, enabled = !loading && destination in registeredNames && CollectionNameRegistry.NameRule.validPhrase(criterion),
                    modifier = target) { Text("Save suggestion rule") }
            }
        }
        status?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}
