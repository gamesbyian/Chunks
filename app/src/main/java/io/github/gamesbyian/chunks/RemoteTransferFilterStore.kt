package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TransferFilter
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Remember the per-account remote Transfers filter, using the same exact
 * stable server profile identity as sort and environment color preferences.
 * Filters control *presentation only*: never infer a command target from one.
 * Search text is intentionally transient and is never saved.
 */
internal class RemoteTransferFilterStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "chunks-remote-transfer-filter-v1", Context.MODE_PRIVATE
    )

    fun load(environment: String?): TransferFilter {
        if (environment == null || !EnvironmentId.isRemoteProfileKey(environment)) return TransferFilter.ALL
        val raw = try { preferences.getString("filter_" + environment, null) }
            catch (_: ClassCastException) { null }
        return decode(raw)
    }

    fun save(environment: String?, filter: TransferFilter): Boolean {
        if (environment == null || !EnvironmentId.isRemoteProfileKey(environment)) return false
        return preferences.edit().putString("filter_" + environment, filter.name).commit()
    }

    companion object {
        fun decode(raw: String?): TransferFilter =
            TransferFilter.entries.firstOrNull { it.name == raw } ?: TransferFilter.ALL
    }
}

/** A filtered result is not evidence that a server has no transfers. */
internal object RemoteEmptyTransfers {
    fun explanation(totalInLoadedView: Int, loading: Boolean, stale: Boolean,
                    view: String, searching: Boolean, filtered: Boolean): String = when {
        loading -> tr("remote_transfer_filter_store.checking_this_remote_clients_transfers", "Checking this remote client's transfers…")
        stale -> tr("remote_transfer_filter_store.the_last_remote_list_may_be_out",
            "The last remote list may be out of date. Refresh before relying on these results.")
        totalInLoadedView == 0 && view != "main" ->
            tr("remote_transfer_filter_store.no_transfers_in_the_client_view_other",
                "No transfers in the '{view}' client view. Other client views may contain downloads.",
                view)
        totalInLoadedView == 0 -> tr("remote_transfer_filter_store.no_transfers_reported_in_the_last_main",
            "No transfers reported in the last main-view observation.")
        searching || filtered -> tr("common.no_transfers_match_this_search_or_filter", "No transfers match this search or filter.")
        else -> tr("remote_transfer_filter_store.no_transfers_are_visible_in_the_current",
            "No transfers are visible in the current client view.")
    }

    fun canClear(search: String, filter: TransferFilter): Boolean =
        search.isNotBlank() || filter != TransferFilter.ALL
}
