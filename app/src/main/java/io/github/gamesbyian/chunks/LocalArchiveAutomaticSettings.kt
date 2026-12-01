package io.github.gamesbyian.chunks

import android.content.Context

/** Persistent Local-only timing preferences. The caller still needs an exact output approval. */
internal class LocalArchiveAutomaticSettings(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("local-archive-automatic",
        Context.MODE_PRIVATE)

    data class Values(val enabled: Boolean = false, val early: Boolean = false) {
        fun allows(review: LocalArchiveInventory.Review) =
            enabled && (early || (review.allFilesVerified && review.torrentProgressPpm == 1_000_000))
    }

    fun read(): Values = try {
        val snapshot = store.all
        Values(snapshot[ENABLED] == true, snapshot[EARLY] == true)
    } catch (_: RuntimeException) {
        Values()
    }

    fun save(values: Values): Boolean = try {
        store.edit().putBoolean(ENABLED, values.enabled).putBoolean(EARLY, values.early).commit()
    } catch (_: RuntimeException) {
        false
    }

    private companion object {
        const val ENABLED = "automatic-enabled"
        const val EARLY = "early-verified-archive-sets"
    }
}
