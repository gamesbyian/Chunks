package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** Expansion belongs to the exact Details presentation. Native settings and reviews are read afresh. */
internal class LocalSeedDisclosures(
    superSeeding: Boolean = false,
    uploadOnly: Boolean = false,
    shareMode: Boolean = false
) {
    var superSeeding by mutableStateOf(superSeeding)
    var uploadOnly by mutableStateOf(uploadOnly)
    var shareMode by mutableStateOf(shareMode)

    companion object {
        val Saver = listSaver<LocalSeedDisclosures, Boolean>(
            save = { listOf(it.superSeeding, it.uploadOnly, it.shareMode) },
            restore = { LocalSeedDisclosures(it[0], it[1], it[2]) }
        )
    }
}

internal val LocalSeedDisclosureState = staticCompositionLocalOf<LocalSeedDisclosures?> { null }
