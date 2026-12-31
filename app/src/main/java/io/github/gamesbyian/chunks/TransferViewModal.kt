package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.MediaTypeGroup
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Whether a choice in the Filter tab leaves transfers out of the list. Sorting, grouping and display never do. The
 * chosen clients and the search text do, but each is always on show in its own control above the list.
 */
internal fun transferFiltersActive(query: UnifiedTransferQuery, session: CombinedSessionView) =
    query.filter != UnifiedTransferFilter.ALL || session.narrowing

/** Every choice of the window, held apart from the list until it is applied as one. */
internal class TransferViewDraft(query: UnifiedTransferQuery, val session: CombinedSessionView) {
    var query by mutableStateOf(query)
    val filtered get() = transferFiltersActive(query, session)

    /** Leaves sorting, grouping, display, the chosen clients and the search as they are. */
    fun clearFilters() {
        query = query.copy(filter = UnifiedTransferFilter.ALL)
        session.showAll()
    }

    companion object {
        fun of(query: UnifiedTransferQuery, session: CombinedSessionView) = TransferViewDraft(query,
            CombinedSessionView(session.collection, session.type, session.byType, session.label))

        val Saver = listSaver<TransferViewDraft, Any?>(
            save = { with(it) { listOf(CombinedViewPreferences.encode(query), query.search, session.collection,
                session.type?.name, session.byType, session.label) } },
            restore = { saved ->
                TransferViewDraft(CombinedViewPreferences.decode(saved[0] as String).copy(search = saved[1] as String),
                    CombinedSessionView(saved[2] as String?, MediaTypeGroup.entries.firstOrNull { it.name == saved[3] },
                        saved[4] as Boolean, saved[5] as String?))
            })
    }
}

internal enum class TransferViewTab(private val labelMessage: Message) { FILTER(message("transfer_view_modal.filter", "Filter")), SORT(message("transfer_view_modal.sort", "Sort")), DISPLAY(message("transfer_view_modal.display",
    "Display")), SAVED(message("common.saved_2",
    "Saved"));
    val label: String get() = labelMessage.text }

/**
 * Filter, sorting, display and saved views in one window. Nothing changes until Apply, which hands the whole draft over
 * at once. × and Back drop it.
 */
@Composable
internal fun TransferViewModal(
    query: UnifiedTransferQuery,
    session: CombinedSessionView,
    types: Map<UnifiedTransferKey, MediaTypeGroup>?,
    collections: Map<UnifiedTransferKey, List<String>>?,
    sources: List<EnvironmentTransferSnapshot>,
    labels: Map<EnvironmentId, String>,
    scopeAvailable: (EnvironmentViewScope) -> Boolean,
    onDismiss: () -> Unit,
    onApply: (UnifiedTransferQuery) -> Unit
) {
    val draft = rememberSaveable(saver = TransferViewDraft.Saver) { TransferViewDraft.of(query, session) }
    var tab by rememberSaveable { mutableStateOf(TransferViewTab.FILTER) }
    ChunksModal(tr("common.filter_sort_and_display", "Filter, sort and display"), onDismiss, status = { ViewTabs(tab, draft.filtered) { tab = it } }, footer = {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = draft::clearFilters, enabled = draft.filtered,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("transfers-view-clear")) { Text(tr("transfer_view_modal.clear_filters",
                    "Clear filters")) }
            Button(onClick = {
                val wanted = draft.query
                // A saved view's clients may have locked or gone since it was picked.
                val scope = if (wanted.scope == query.scope || scopeAvailable(wanted.scope)) wanted.scope else query.scope
                session.type = draft.session.type
                session.collection = draft.session.collection
                session.label = draft.session.label
                session.byType = draft.session.byType
                onApply(wanted.copy(scope = scope, environmentOrder = query.environmentOrder))
            }, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag(ChunksSemantics.MODAL_APPLY)) { Text(tr("transfer_view_modal.apply",
                "Apply")) }
        }
    }) { place ->
        androidx.compose.runtime.key(tab) {
            Column(place.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (tab) {
                    TransferViewTab.FILTER -> FilterChoices(draft, query, types, collections, sources, labels.size)
                    TransferViewTab.SORT -> {
                        SortChoices(draft)
                        UnreportedFactsNote(sources, labels, draft.query)
                    }
                    TransferViewTab.DISPLAY -> {
                        CombinedRowPresentationControls(draft.query.rowPresentation) {
                            draft.query = draft.query.copy(rowPresentation = it)
                        }
                        UnreportedFactsNote(sources, labels, draft.query)
                    }
                    TransferViewTab.SAVED -> {
                        CombinedNamedViewControls(draft.query, scopeAvailable) { draft.query = it }
                        PortableTransferDisplayControls(draft.query, labels, scopeAvailable) { draft.query = it }
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewTabs(chosen: TransferViewTab, filtered: Boolean, choose: (TransferViewTab) -> Unit) {
    val tabs: @Composable () -> Unit = {
        TransferViewTab.entries.forEach { tab ->
            Tab(tab == chosen, onClick = { choose(tab) }, selectedContentColor = ColourRole.ACCENT.color,
                unselectedContentColor = ChunksColors.Text, modifier = Modifier.testTag("transfers-view-tab.${tab.name}")) {
                // Material's own tab text keeps 16 dp on both sides, which cuts a word off on a narrow screen.
                Text(if (tab == TransferViewTab.FILTER && filtered) tr("transfer_view_modal.filter_2", "Filter •") else tab.label, maxLines = 1,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 14.dp).semantics {
                        if (tab == TransferViewTab.FILTER && filtered) contentDescriptionOf(tr("transfer_view_modal.filter_filters_chosen",
                            "Filter, filters chosen"))
                    })
            }
        }
    }
    if (LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale < 260f) SecondaryScrollableTabRow(chosen.ordinal, containerColor = ChunksColors.Background,
        contentColor = ColourRole.ACCENT.color, edgePadding = 0.dp, divider = {}, tabs = tabs)
    else SecondaryTabRow(chosen.ordinal, containerColor = ChunksColors.Background, contentColor = ColourRole.ACCENT.color,
        divider = {}, tabs = tabs)
}

private fun androidx.compose.ui.semantics.SemanticsPropertyReceiver.contentDescriptionOf(text: String) {
    this[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription] = listOf(text)
}

@Composable
private fun FilterChoices(draft: TransferViewDraft, shown: UnifiedTransferQuery, types: Map<UnifiedTransferKey, MediaTypeGroup>?,
                          collections: Map<UnifiedTransferKey, List<String>>?, sources: List<EnvironmentTransferSnapshot>, clients: Int) {
    ChoiceChips(tr("transfer_view_modal.status", "Status"), UnifiedTransferFilter.entries, draft.query.filter, { it.label() }) {
        draft.query = draft.query.copy(filter = it)
    }
    CombinedTypeChips(types, draft.session.type) { draft.session.type = it }
    CombinedCollectionChips(collections, draft.session.collection) { draft.session.collection = it }
    CombinedLabelChips(sources, draft.session.label) { draft.session.label = it }
    // What else keeps transfers out of the list, set above it. Turning one off here widens the view with Apply.
    val scope = shown.scope as? EnvironmentViewScope.Only
    if (scope != null || shown.search.isNotBlank()) ChoiceGroup(tr("transfer_view_modal.also_hiding_transfers", "Also hiding transfers")) {
        if (scope != null) {
            val on = draft.query.scope != EnvironmentViewScope.All
            FilterChip(on, { draft.query = draft.query.copy(scope = if (on) EnvironmentViewScope.All else scope) },
                { Text(tr("transfer_view_modal.of_clients", "{idsCount} of {clients} clients", scope.ids.size, clients)) }, Modifier.heightIn(min = 48.dp))
        }
        if (shown.search.isNotBlank()) {
            val on = draft.query.search.isNotBlank()
            FilterChip(on, { draft.query = draft.query.copy(search = if (on) "" else shown.search) },
                { Text(tr("transfer_view_modal.search_text", "Search text")) }, Modifier.heightIn(min = 48.dp))
        }
    }
}

@Composable
private fun SortChoices(draft: TransferViewDraft) {
    val query = draft.query
    ChoiceChips(tr("common.sort_by", "Sort by"), CombinedSortChoices, CombinedSortChoices.firstOrNull { it.first == query.sortKey }, { it.second }) { (key, _) ->
        if (query.sortKey != key) draft.query = query.copy(sortKey = key,
            direction = TransferSortOrdering.naturalDirection(key.orderingKind()))
    }
    ChoiceChips(tr("transfer_view_modal.order", "Order"), UnifiedSortDirection.entries, query.direction, { TransferSortOrdering.label(query.sortKey.orderingKind(), it) }) {
        draft.query = query.copy(direction = it)
    }
    // The type comes from this device's media identity, so grouping by it lasts for the session and is never saved
    // with a view. It leaves the saved client or status grouping as it was.
    ChoiceChips(tr("transfer_view_modal.group", "Group"), TransferGrouping.entries, TransferGrouping.of(query, draft.session.byType), { it.label }) { chosen ->
        draft.session.byType = chosen == TransferGrouping.TYPE
        if (chosen != TransferGrouping.TYPE) draft.query = query.copy(groupByEnvironment = chosen == TransferGrouping.CLIENT,
            groupByStatus = chosen == TransferGrouping.STATUS)
    }
}

internal enum class TransferGrouping(private val labelMessage: Message) {
    NONE(message("common.together", "Together")), CLIENT(message("common.by_client", "By client")), STATUS(message("common.by_status", "By status")), TYPE(message("common.by_type", "By type"));
    val label: String get() = labelMessage.text

    companion object {
        fun of(query: UnifiedTransferQuery, byType: Boolean) = when {
            byType -> TYPE
            query.groupByStatus -> STATUS
            query.groupByEnvironment -> CLIENT
            else -> NONE
        }
    }
}

/** How a transfer's card looks in the list. Size, artwork and any further facts it always shows. */
@Composable
internal fun CombinedRowPresentationControls(presentation: TransferRowPresentation, onChange: (TransferRowPresentation) -> Unit) {
    ChoiceChips(tr("transfer_view_modal.card_size", "Card size"), TransferRowDensity.entries, presentation.density, { it.label() }) {
        onChange(presentation.copy(density = it))
    }
    ChoiceChips(tr("transfer_view_modal.picture", "Picture"), listOf(false, true), presentation.textOnly, { if (it) tr("common.text_only", "Text only") else tr("common.with_artwork", "With artwork") }) {
        onChange(presentation.copy(textOnly = it))
    }
    ChoiceGroup(tr("transfer_view_modal.always_show_on_cards", "Always show on cards")) {
        TransferRowField.entries.forEach { field ->
            val shown = field in presentation.fields
            FilterChip(shown, { onChange(presentation.copy(fields = if (shown) presentation.fields - field else presentation.fields + field)) },
                { Text(field.label()) }, Modifier.heightIn(min = 48.dp))
        }
    }
}

@Composable
private fun <T> ChoiceChips(title: String, choices: List<T>, chosen: T?, label: (T) -> String, choose: (T) -> Unit) = ChoiceGroup(title) {
    choices.forEach { choice ->
        FilterChip(choice == chosen, { choose(choice) }, { Text(label(choice)) }, Modifier.heightIn(min = 48.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChoiceGroup(title: String, choices: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.semantics { heading() })
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) { choices() }
    }
}
