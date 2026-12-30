package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The everyday brand header leaves the first viewport available for inventory. */
@Composable
internal fun ChunksBrandHeader(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        CompactChunksHeader()
    }
}
