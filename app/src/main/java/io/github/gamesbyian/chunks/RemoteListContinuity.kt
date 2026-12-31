package io.github.gamesbyian.chunks

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.Saver
import java.security.MessageDigest

/**
 * Navigation-only rTorrent list continuity, owned above the route switch.
 *
 * Each exact authenticated account (alias scope: endpoint + user) keeps its
 * own list position while the person visits the local device, All environments,
 * Places or settings, and the most recently shown account's position and
 * search survive Activity recreation. A different account always starts at
 * the top with an empty search. Nothing here holds selection, expansion,
 * confirmation, credentials or command state, and restoring it never
 * connects, refreshes or mutates a server.
 *
 * Saved instance state stores only a one-way digest of the scope, never the
 * endpoint or user name.
 */
internal class RemoteListContinuity(
    restoredTag: AccountTag? = null,
    restoredIndex: Int = 0,
    restoredOffset: Int = 0,
    restoredQuery: String = ""
) {
    @JvmInline
    value class AccountTag internal constructor(val digest: String)

    private class AccountView(
        var query: String = "",
        val initialIndex: Int = 0,
        val initialOffset: Int = 0
    ) {
        var list: LazyListState? = null
    }

    private val views = mutableMapOf<AccountTag, AccountView>().apply {
        restoredTag?.let { put(it, AccountView(restoredQuery, restoredIndex, restoredOffset)) }
    }
    private var lastTag: AccountTag? = restoredTag

    /** The same state object for repeated calls with one authenticated account. */
    fun listState(tag: AccountTag?): LazyListState {
        if (tag == null) return LazyListState()
        lastTag = tag
        val row = views.getOrPut(tag) { AccountView() }
        return row.list ?: LazyListState(row.initialIndex, row.initialOffset).also { row.list = it }
    }

    fun query(tag: AccountTag?): String = tag?.let { views[it]?.query }.orEmpty()

    fun rememberQuery(tag: AccountTag?, query: String) {
        if (tag != null) views.getOrPut(tag) { AccountView() }.query = query
    }

    private fun snapshot(): List<Any> {
        val tag = lastTag ?: return emptyList()
        val row = views.getValue(tag)
        return listOf(
            tag.digest,
            row.list?.firstVisibleItemIndex ?: row.initialIndex,
            row.list?.firstVisibleItemScrollOffset ?: row.initialOffset,
            row.query
        )
    }

    companion object {
        fun tagOf(aliasScope: String): AccountTag? {
            if (aliasScope.isBlank()) return null
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(aliasScope.toByteArray(Charsets.UTF_8))
            return AccountTag(digest.toHexString(0, 12))
        }

        val Saver: Saver<RemoteListContinuity, Any> = Saver(
            save = { it.snapshot() },
            restore = { saved ->
                val values = saved as? List<*>
                val tag = values?.getOrNull(0) as? String
                if (tag == null) RemoteListContinuity()
                else RemoteListContinuity(
                    restoredTag = AccountTag(tag),
                    restoredIndex = (values.getOrNull(1) as? Int ?: 0).coerceAtLeast(0),
                    restoredOffset = (values.getOrNull(2) as? Int ?: 0).coerceAtLeast(0),
                    restoredQuery = values.getOrNull(3) as? String ?: ""
                )
            }
        )
    }
}
