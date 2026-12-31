package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The everyday brand header leaves the first viewport available for inventory. */
@Composable
internal fun ChunksBrandHeader(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(horizontal = ScreenInset, vertical = 4.dp)) {
        CompactChunksHeader()
    }
}

/**
 * The header of every screen: the wordmark, and Select text at its end. About four fifths of its earlier height, which
 * was a 48dp row and an 8dp gap. Select text keeps its full touch target, which reaches a little past the header.
 */
@Composable
internal fun AppHeader() {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ChunksBrandHeader(Modifier.weight(1f))
        SelectTextAction(Modifier.padding(end = 8.dp).overhangHeight(HeaderHeight))
    }
}

internal val HeaderHeight = 44.dp
