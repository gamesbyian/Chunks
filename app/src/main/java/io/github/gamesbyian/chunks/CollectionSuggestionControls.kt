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
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.MUSIC_ALBUM -> (match.creatorRefs.firstOrNull()?.name ?: return null) to "album artist"
        match.kind == io.github.gamesbyian.chunks.media.MediaKind.BOOK ||
            match.kind == io.github.gamesbyian.chunks.media.MediaKind.AUDIOBOOK -> (match.creatorRefs.firstOrNull()?.name ?: return null) to "author"
        else -> return null
    }
    val clean = name.trim().take(80).takeIf { it.isNotEmpty() } ?: return null
    return CollectionNameSuggestion(clean, "Confirmed identity: $what from $source.")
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
    var identified by remember(scope, owner.generation, mediaKey) { mutableStateOf<CollectionNameSuggestion?>(null) }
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
    LaunchedEffect(opened, scope, membershipRevision, owner.generation, revision) {
        if (opened && allowed()) {
            loading = true
            val saved = withContext(Dispatchers.IO) { registry.names(scope) to registry.nameRules(scope) }
            val fromIdentity = withContext(Dispatchers.IO) {
                mediaKey?.let { k -> media?.let { identifiedCollectionSuggestion(it.confirmedMatch(k)) } }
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
    val suggestions = collectionNameSuggestions(originalName, rules.orEmpty(), registeredNames, identified)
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
