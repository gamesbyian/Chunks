package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One focused editing task over the current screen: a fixed header with ×, content that scrolls by itself and
 * a fixed footer. The × and Back only call [onDismiss]; the footer alone holds what applies the task.
 */
@Composable
internal fun ChunksModal(
    title: String, onDismiss: () -> Unit, footer: @Composable () -> Unit,
    /** False for a short form, which then takes only the height it needs. */
    tall: Boolean = true,
    /** A thin fixed line under the title, e.g. progress. */
    status: (@Composable () -> Unit)? = null,
    content: @Composable (Modifier) -> Unit
) {
    // Outside touches are ignored: a slip beside the window must not drop a selection.
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Box(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 14.dp), contentAlignment = Alignment.Center) {
            Surface(color = ChunksColors.Background, contentColor = ChunksColors.Text, shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, ChunksColors.Outline),
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().testTag(ChunksSemantics.MODAL)
                    .semantics { paneTitle = title }) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f).semantics { heading() })
                        TextButton(onClick = onDismiss, modifier = Modifier.size(48.dp).testTag(ChunksSemantics.MODAL_CLOSE)
                            .semantics { contentDescription = tr("chunks_modal.close", "Close {title}", title) }) {
                            Text("×", style = MaterialTheme.typography.titleLarge, color = ChunksColors.Text)
                        }
                    }
                    status?.invoke()
                    HorizontalDivider(color = ChunksColors.Outline)
                    content(if (tall) Modifier.weight(1f).fillMaxWidth() else Modifier.weight(1f, fill = false).fillMaxWidth())
                    HorizontalDivider(color = ChunksColors.Outline)
                    Box(Modifier.fillMaxWidth().padding(12.dp)) { footer() }
                }
            }
        }
    }
}

/** The usual footer: a quiet way out and the one action that applies. */
@Composable
internal fun ModalActions(cancel: String, onCancel: () -> Unit, apply: String, enabled: Boolean, onApply: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(cancel) }
        Button(onClick = onApply, enabled = enabled,
            modifier = Modifier.weight(1.6f).heightIn(min = 48.dp).testTag(ChunksSemantics.MODAL_APPLY)) { Text(apply) }
    }
}
