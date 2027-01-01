package io.github.gamesbyian.chunks

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Folder listings read for one transfer and used again for the next ones the person chose in the same recovery review.
 * It holds names, sizes and dates only, and only for as long as that review is open: never a file's bytes, never a proof.
 * Whatever a search finds through it is opened and checked afresh, and so is the folder each transfer last used.
 *
 * One scope at a time: the exact saved account, folder rule, sign-in and lock state. Anything else starts empty. Every
 * search reads under its own authority and counts what it covers against its own limits, so one that is cancelled or
 * revoked takes nothing from another.
 */
internal class RecoveryListings(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Kept(val page: MappedTree.Listing, val at: Long)

    private val kept = LinkedHashMap<String, Kept>(16, 0.75f, true)
    private val searched = HashSet<String>()
    private var rows = 0
    private var epoch = 0L
    private var scope: Any? = null
    private var signedIn: () -> Boolean = { false }

    /** [current] is the sign-in these listings were read with. A second search for the same transfer reads everything again. */
    @Synchronized fun view(scope: Any, transfer: String, current: () -> Boolean): View {
        if (scope != this.scope || !signedIn() || transfer in searched) clear()
        this.scope = scope
        signedIn = current
        searched += transfer
        return View(epoch)
    }

    /** Before anything is written there, and when access changes. */
    @Synchronized fun clear() {
        kept.clear(); searched.clear(); rows = 0; epoch++
    }

    /** One search's use of the listings. It ends when they are cleared, whoever did that. */
    inner class View internal constructor(private val opened: Long) {
        fun get(folder: String): MappedTree.Listing? = synchronized(this@RecoveryListings) {
            if (opened != epoch || !signedIn()) return null
            val entry = kept[folder] ?: return null
            if (now() - entry.at > MAX_AGE_MILLIS) { drop(folder); null } else entry.page
        }

        fun put(folder: String, page: MappedTree.Listing) = synchronized(this@RecoveryListings) {
            if (opened != epoch || page.truncated || page.rows > MAX_ROWS) return
            drop(folder)
            kept[folder] = Kept(page, now())
            rows += page.rows
            while (kept.size > MAX_FOLDERS || rows > MAX_ROWS) drop(kept.keys.first())
        }

        private fun drop(folder: String) { kept.remove(folder)?.let { rows -= it.page.rows } }
    }

    companion object {
        const val MAX_FOLDERS = 500
        const val MAX_ROWS = 20_000
        const val MAX_AGE_MILLIS = 5L * 60 * 1000
    }
}

/** Set only inside the review of several chosen transfers. A single search shares nothing. */
internal val LocalRecoveryListings = staticCompositionLocalOf<RecoveryListings?> { null }
