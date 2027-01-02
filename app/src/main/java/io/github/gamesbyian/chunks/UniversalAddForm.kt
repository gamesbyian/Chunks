package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.model.UniversalAddCoordinator.Phase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

internal data class UniversalAddToggle(
    val checked: Boolean,
    val enabled: Boolean,
    val onChange: (Boolean) -> Unit
)

internal data class UniversalAddAction(
    val enabled: Boolean,
    val onSubmit: () -> Unit,
    val unavailableReason: String? = null
)

/** Which optional parts of the one Add form are open. Holds no source, folder or other entry. */
internal class UniversalAddDisclosures(options: Boolean = false, place: Boolean = false, artwork: Boolean = false,
    private var source: Int? = null) {
    val options = mutableStateOf(options)
    val place = mutableStateOf(place)
    val artwork = mutableStateOf(artwork)

    /** [source] only tells one accepted source from the next. */
    fun accept(source: Int) {
        if (this.source != null && this.source != source) { options.value = false; place.value = false }
        this.source = source
    }

    companion object {
        val Saver = androidx.compose.runtime.saveable.listSaver<UniversalAddDisclosures, Any?>(
            save = { listOf(it.options.value, it.place.value, it.artwork.value, it.source) },
            restore = { UniversalAddDisclosures(it[0] as Boolean, it[1] as Boolean, it[2] as Boolean, it[3] as Int?) })
    }
}

/**
 * The one Add form. With an accepted source it opens on what will be added, where, and Add transfer; the source
 * controls appear only without one or on Change source. Rarely needed choices wait under Additional options.
 * Client content supplies the reviewed source and client-specific inputs and evidence. The form never creates,
 * executes or resets an attempt.
 */
@Composable
internal fun UniversalAddForm(
    capabilities: UniversalAddClientCapabilities,
    /** The source Add would use now; null while there is none, or while two compete. */
    chosen: UniversalAddChosen?,
    source: @Composable () -> Unit,
    destination: @Composable () -> Unit,
    place: UniversalAddPlaceLine?,
    changePlace: @Composable ColumnScope.() -> Unit,
    start: UniversalAddToggle?,
    files: @Composable (UniversalAddClientCapabilities) -> Unit,
    artwork: UniversalAddToggle?,
    /** Never hidden: what can go wrong with this exact Add. */
    warnings: @Composable () -> Unit,
    options: @Composable () -> Unit,
    submit: UniversalAddAction?,
    status: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    /** Changes when a new outcome is worth reading; null while there is none. */
    statusKey: Any? = null,
    bodyTag: String? = null,
    lazy: Boolean = false,
    /** Names the transfer in Chunks; null hides the choice. */
    displayName: MutableState<String>? = null,
    disclosures: UniversalAddDisclosures? = null,
    originalHandling: OriginalTorrentHandling? = null,
    onBack: (() -> Unit)? = null,
    backEnabled: Boolean = true,
    /** Set by a screen that scrolls this form itself and shows [UniversalAddFooter] outside that scrolling. */
    footer: UniversalAddFooterHost? = null,
    /** Another source is still at hand, so the controls that switch back to it stay in view. */
    sourceOpen: Boolean = false,
    simulated: Boolean = false
) {
    val artworkOffered = capabilities.artworkChoice && rememberAddArtworkChoiceOffered()
    // Owned outside all LazyColumn items. A temporary change of Add status
    // or lazy disposal must never collapse what the person is using.
    val open = disclosures ?: rememberSaveable(saver = UniversalAddDisclosures.Saver) { UniversalAddDisclosures() }
    var moreOptions by open.options
    var changingPlace by open.place
    // Leaving Add and coming back keeps what was open. A different source starts compact again.
    // A file read again for the same Add is still the same source.
    val sourceMark = chosen?.let { (it.key as? String ?: (it.name + it.facts)).hashCode() }
    LaunchedEffect(sourceMark) { sourceMark?.let(open::accept) }
    val typing = remember { mutableStateOf(false) }
    // A newly accepted source closes the source controls.
    var changingSource by remember(chosen?.key) { mutableStateOf(false) }
    val nameProblem = displayName != null && !validUniversalAddAlias(displayName.value)
    val scroll = footer?.scroll ?: rememberScrollState()
    val list = rememberLazyListState()
    // What happened to an Add is shown first, wherever the person had scrolled to.
    LaunchedEffect(statusKey) {
        if (statusKey != null) { if (lazy) list.scrollToItem(0) else scroll.scrollTo(0) }
    }
    if (footer != null) {
        SideEffect { footer.submit = submit }
        DisposableEffect(footer) { onDispose { footer.submit = null } }
    }
    fun section(id: String, content: @Composable () -> Unit) = id to content
    val sections = listOfNotNull(
        section("title") { UniversalAddHeader(onBack, backEnabled) },
        section("status", status),
        section("source") {
            if (chosen != null && !changingSource && !typing.value && !sourceOpen) UniversalAddChosenSource(chosen) { changingSource = true }
            else {
                CompositionLocalProvider(LocalAddSourceTyping provides typing) { source() }
                if (chosen != null && !sourceOpen) OutlinedButton(onClick = { changingSource = false; typing.value = false },
                    modifier = Modifier.heightIn(min = 48.dp).testTag(ADD_KEEP_SOURCE)) {
                    Text(if (typing.value) tr("universal_add_form.use_this_source", "Use this source") else tr("universal_add_form.keep_current_source", "Keep current source"))
                }
            }
        },
        section("warnings", warnings),
        section("destination", destination),
        place?.takeIf { chosen != null }?.let { line -> section("save-to") { UniversalAddPlace(line, changingPlace, { changingPlace = it }, changePlace) } },
        start?.takeIf { chosen != null }?.let { section("start") {
            UniversalAddStartChoice(it.checked, it.enabled, it.onChange, stoppedOnly = capabilities.stoppedOnly)
            if (it.checked && !capabilities.stoppedOnly && !simulated) {
                Text(tr("universal_add_form.sharing_on_start",
                    "The selected client may share pieces with other participants while it downloads. It can keep sharing after the download finishes."),
                    style = MaterialTheme.typography.bodySmall)
            }
        } },
        section("files") { if (chosen != null) files(capabilities) },
        if (chosen == null || submit == null) null else section("options") {
            OutlinedButton(onClick = { moreOptions = !moreOptions },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ADD_MORE_OPTIONS).semantics {
                    stateDescription = if (moreOptions) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
                Text(if (moreOptions) tr("universal_add_form.hide_additional_options", "Hide additional options") else tr("universal_add_form.additional_options", "Additional options"))
            }
            if (moreOptions) {
                displayName?.let { UniversalAddDisplayName(it.value, { text -> it.value = text }, chosen?.name, start?.enabled != false) }
                artwork?.let { AddArtworkChoice(it.checked, it.enabled, artworkOffered,
                    expandedState = open.artwork, onAutomatic = it.onChange) }
                if (capabilities.originalSourcePolicy && originalHandling != null)
                    OriginalTorrentHandlingSummary(originalHandling)
                options()
            } else if (nameProblem) Text(tr("universal_add_form.check_the_display_name_in_additional_options",
                "Check the display name in Additional options."),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    )
    if (footer != null) {
        Column(modifier) {
            sections.forEach { (id, content) -> key(id) { UniversalAddFormSection(content) } }
        }
        return
    }
    val body = Modifier.fillMaxWidth().let { if (bodyTag == null) it else it.testTag(bodyTag) }
    Column(modifier.fillMaxSize()) {
        if (lazy) LazyColumn(Modifier.weight(1f).then(body), state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp)) {
            sections.forEach { (id, content) -> item(key = id) { UniversalAddFormSection(content) } }
        } else Column(Modifier.weight(1f).then(body).verticalScroll(scroll)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
            sections.forEach { (id, content) -> key(id) { UniversalAddFormSection(content) } }
        }
        UniversalAddFooter(submit)
    }
}

@Composable
private fun UniversalAddFormSection(content: @Composable () -> Unit) {
    // A section with nothing to say takes no room, not even a gap.
    Column(Modifier.fillMaxWidth().layout { measurable, constraints ->
        val placed = measurable.measure(constraints)
        layout(placed.width, if (placed.height == 0) 0 else placed.height + 12.dp.roundToPx()) { placed.place(0, 0) }
    }, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        content()
    }
}

@Composable
internal fun UniversalAddContinuationAction(
    tag: String,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    OutlinedButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)) {
        Text(label)
    }
}

@Composable
internal fun UniversalAddBackAction(onBack: () -> Unit, enabled: Boolean = true) {
    OutlinedButton(onClick = onBack, enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp).testTag(ChunksSemantics.ADD_BACK_TO_TRANSFERS)) {
        Text(tr("common.back_to_transfers", "Back to transfers"))
    }
}

@Composable
internal fun UniversalAddNextAction(phase: Phase, enabled: Boolean = true, onClick: () -> Unit) {
    val label = when (phase) {
        Phase.VERIFIED -> tr("universal_add_form.start_another_add", "Start another Add")
        Phase.SESSION_CONFIRMED -> tr("universal_add_form.acknowledge_session_and_start_another_add",
            "Acknowledge session and start another Add")
        Phase.JOB_CONFIRMED_START_UNVERIFIED -> tr("universal_add_form.acknowledge_registered_job_start_unverified",
            "Acknowledge registered job; Start unverified")
        Phase.REVIEWED -> tr("universal_add_form.review_again", "Review again")
        else -> return
    }
    UniversalAddContinuationAction(ChunksSemantics.ADD_ANOTHER, label, enabled, onClick)
}

internal data class UniversalAddOriginalPolicy(
    val handling: OriginalTorrentHandling,
    val deletable: Boolean
)

/** Read the same global policy for each reviewed Android document. */
@Composable
internal fun rememberUniversalAddOriginalPolicy(
    document: Uri?,
    reviewedSource: Any?
): UniversalAddOriginalPolicy? {
    val context = LocalContext.current
    // Replacing a source with a second review of the same URI must not carry a
    // previous delete capability or policy through the new read.
    return key(document, reviewedSource) {
        produceState<UniversalAddOriginalPolicy?>(null, context, document) {
            if (document != null) value = withContext(Dispatchers.IO) {
                val saved = OriginalTorrentHandlingStore(context).default
                val deletable = OriginalTorrentDocuments.supportsDelete(context, document)
                val effective = if (saved == OriginalTorrentHandling.DELETE && !deletable)
                    OriginalTorrentHandling.ARCHIVE else saved
                UniversalAddOriginalPolicy(effective, deletable)
            }
        }.value
    }
}
