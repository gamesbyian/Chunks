package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Device-local collection membership and private notes in canonical Details, for any scope that already owns a
 * Chunks display-name scope (the local app namespace or an authorized server alias
 * scope, exactly as the Organize screen uses). App-local data only: no engine or
 * server command. Store reads and writes stay off the UI thread.
 */
@Composable
internal fun DetailsCollections(
    scope: String,
    infoHash: String,
    displayName: String,
    /** MF02: the exact Details read for an optional device-local outcome; null omits the section. */
    outcome: OutcomeObservation? = null,
    noteCopyOwner: DetailCopyOwner? = null,
    originalName: String? = null,
    requireEditOwner: Boolean = false,
    localRegistration: String? = null,
    /** Exact media identity key; lets a confirmed identity suggest a collection name. */
    mediaKey: io.github.gamesbyian.chunks.media.MediaTransferKey? = null
) {
    val context = LocalContext.current
    val store = remember(context) { TransferCollectionStore(context) }
    val membershipRevision by TransferCollectionStore.membershipRevision.collectAsState()
    val registry = remember(context) { CollectionNameRegistry(context) }
    var revision by remember(scope, infoHash) { mutableIntStateOf(0) }
    var known by remember(scope, infoHash) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(scope, infoHash, revision, membershipRevision) {
        known = withContext(Dispatchers.IO) {
            CollectionNameRegistryRules.ordered(registry.names(scope) + store.forTransfer(scope, infoHash))
        }
    }
    val editOwner = noteCopyOwner?.takeIf { it.current() && (!requireEditOwner || outcome?.current == true) }
    InSection(DetailsSection.COLLECTIONS) { key(scope, infoHash) {
        // A Details read that goes stale retains the hash and scope. The unsaved selection stays, but nothing
        // can be saved until the reviewed observation has its current owner again.
        val mounted = remember { AtomicBoolean(true) }
        DisposableEffect(mounted) { onDispose { mounted.set(false) } }
        val latestOwner by rememberUpdatedState(editOwner)
        val canEdit: () -> Boolean = {
            mounted.get() && (latestOwner?.current() ?: (!requireEditOwner && noteCopyOwner == null))
        }
        val coroutines = rememberCoroutineScope()
        val suggestions: CollectionSuggestionSlot? =
            if (originalName == null || editOwner == null || outcome?.current != true) null else ({ listed, shown, add ->
                CollectionSuggestionControls(scope, originalName, registry, revision,
                    DetailCopyOwner(editOwner.generation, current = canEdit), mediaKey, listed, shown, add)
            })
        val earlier: (@Composable () -> Unit)? =
            if (scope != TransferCollectionStore.LOCAL_ENGINE_SCOPE || localRegistration == null || editOwner == null) null
            else ({ EarlierLocalMemberships(infoHash, localRegistration, store, canEdit) })
        TransferCollectionEditor(infoHash, displayName, scope, store, known, title = null,
            suggestions = suggestions, more = earlier, canEdit = canEdit) {
            coroutines.launch {
                withContext(Dispatchers.IO) {
                    // Register names only after an explicit, verified membership save.
                    store.forTransfer(scope, infoHash).forEach { registry.create(scope, it) }
                }
                revision++
            }
        }
    } }
    InSection(DetailsSection.NOTES) {
        TransferNotesSection(scope, infoHash, noteCopyOwner, localRegistration)
        noteCopyOwner?.let { TransferAnnotationsSection(scope, infoHash, it, localRegistration) }
    }
    // Records a verified download as soon as Details observes it, whether or not this view was opened.
    outcome?.let { InSection(DetailsSection.NOTES, always = true) {
        TransferOutcomeSection(scope, infoHash, it, copyOwner = noteCopyOwner, localRegistration = localRegistration)
    } }
}
