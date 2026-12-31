package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/** [content] with a small "i" beside it that shows or hides [help] under it. For what is worth knowing, not a warning. */
@Composable
internal fun WithHelp(about: String, help: String, content: @Composable () -> Unit) = Column(Modifier.fillMaxWidth()) {
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { content() }
        IconButton(onClick = { open = !open }, modifier = Modifier.size(48.dp).semantics {
            contentDescription = tr("context_help.about", "About {about}", about); stateDescription = if (open) tr("common.expanded", "Expanded") else tr("common.collapsed", "Collapsed") }) {
            ChunksGlyph(R.drawable.chunks_glyph_info, 18.dp)
        }
    }
    if (open) Text(help, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall,
        color = ChunksColors.TextSecondary)
}
