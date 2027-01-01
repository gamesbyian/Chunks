package io.github.gamesbyian.chunks.remote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.RememberedRemoteProfileRoster
import io.github.gamesbyian.chunks.RemoteListContinuity
import io.github.gamesbyian.chunks.RemoteSessionOwner
import io.github.gamesbyian.chunks.RemoteTransferFilterStore
import io.github.gamesbyian.chunks.TransferAliasEditSession
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.TransferListSortStore
import io.github.gamesbyian.chunks.model.TransferFilter
import io.github.gamesbyian.chunks.model.TransferOrder
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.readableFailure
import io.github.gamesbyian.chunks.rpc.RemoteFile
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * How the signed-in account's list is being looked at: its search, filter, order, the one transfer whose
 * files are open and the names being edited. View state only; the only thing read from the client is the
 * file list, and nothing is ever written to it. Each account keeps its own, and a different account never
 * inherits another's search or filter.
 */
internal class RemoteListViewState(
    private val continuity: RemoteListContinuity,
    private val sortStore: TransferListSortStore,
    private val filterStore: RemoteTransferFilterStore,
    val aliasStore: TransferAliasStore
) {
    var query by mutableStateOf("")
        private set
    var filter by mutableStateOf(TransferFilter.ALL)
        private set
    var order by mutableStateOf(TransferOrder.NAME)
        private set
    var direction by mutableStateOf(TransferOrder.NAME.naturalDirection)
        private set
    var expandedHash by mutableStateOf<String?>(null)
        private set
    var files by mutableStateOf<List<RemoteFile>?>(null)
        private set
    var filesError by mutableStateOf<String?>(null)
        private set
    var filesLoading by mutableStateOf(false)
        private set
    var aliasRevision by mutableIntStateOf(0)
        private set
    // Owned by the connected app, not the recyclable list card. A plain map prevents writes during
    // composition from being rolled back; each value has its own observable state.
    val aliasSessions = mutableMapOf<String, TransferAliasEditSession>()

    private var account = ""
    private var environment: String? = null
    var listTag: RemoteListContinuity.AccountTag? = null
        private set

    /** Which account is being looked at. Its own saved view arrives with [load]. */
    fun attach(aliasScope: String) {
        if (aliasScope == account) return
        account = aliasScope
        listTag = RemoteListContinuity.tagOf(aliasScope)
        environment = aliasScope.takeIf { it.isNotBlank() }?.let {
            RememberedRemoteProfileRoster.identityOf(it.substringBefore('\u0000'), it.substringAfter('\u0000', ""))
        }
    }

    fun load() {
        val saved = environment?.let { sortStore.get(it, TransferOrder.entries.toTypedArray()) }
        order = saved?.first ?: TransferOrder.NAME
        direction = saved?.second ?: order.naturalDirection
        // Search is transient; only this exact account's filter is restored from durable preferences.
        filter = filterStore.load(environment)
        query = if (environment == null) "" else continuity.query(listTag)
    }

    fun search(value: String) {
        query = value
        continuity.rememberQuery(listTag, value)
    }

    fun show(next: TransferFilter) {
        filter = next
        filterStore.save(environment, next)
    }

    fun clearSearchAndFilter() {
        search("")
        show(TransferFilter.ALL)
    }

    fun sortBy(key: TransferOrder, toward: UnifiedSortDirection) {
        order = key
        direction = toward
        environment?.let { sortStore.set(it, key, toward) }
    }

    fun aliasesChanged() { aliasRevision++ }

    fun listState() = continuity.listState(listTag)

    fun closeInspection() {
        expandedHash = null
        files = null
        filesError = null
        filesLoading = false
    }

    /** The account was signed out or replaced. */
    fun forgetSession() {
        aliasSessions.clear()
        closeInspection()
    }

    /** Opens one transfer's files, or closes them. A late answer for anything else is dropped. */
    fun inspect(transfer: RemoteTransfer, session: RemoteSessionOwner, scope: CoroutineScope) {
        val fence = session.inspectionFence
        if (expandedHash == transfer.hash) {
            fence.invalidate()
            expandedHash = null
            filesLoading = false
            return
        }
        val remote = session.server.value
        val hash = transfer.hash
        val ticket = fence.begin(session.currentView.value)
        expandedHash = hash
        files = null
        filesError = null
        filesLoading = true
        fun stillWanted() = remote != null && session.server.value === remote && fence.current(ticket) &&
            session.currentView.value == ticket.view && expandedHash == hash
        scope.launch {
            try {
                val loaded = remote?.listFiles(hash)
                if (stillWanted()) files = loaded
            } catch (failure: Exception) {
                if (stillWanted()) filesError = readableFailure(failure)
            } finally {
                if (stillWanted()) filesLoading = false
            }
        }
    }
}

/**
 * [continuity] is per account: list position and search survive moving between screens (this device, all
 * clients, Places) and Activity recreation.
 */
@Composable
internal fun rememberRemoteListViewState(aliasScope: String): RemoteListViewState {
    val context = LocalContext.current
    val continuity = rememberSaveable(saver = RemoteListContinuity.Saver) { RemoteListContinuity() }
    val view = remember(context, continuity) {
        RemoteListViewState(continuity, TransferListSortStore(context), RemoteTransferFilterStore(context),
            TransferAliasStore(context))
    }
    view.attach(aliasScope)
    LaunchedEffect(view.listTag) { view.load() }
    return view
}
