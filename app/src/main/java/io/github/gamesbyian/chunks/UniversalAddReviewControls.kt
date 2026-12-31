package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The single primary Add submit control across Local, rTorrent and protocol
 * clients. The caller's already-frozen [onClick] does the one admission/write;
 * this component cannot retry, infer success, or own engine state.
 */
@Composable
internal fun UniversalAddSubmitAction(
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    label: String = tr("universal_add_review_controls.add_transfer", "Add transfer"),
    unavailableReason: String? = null
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp)
            .testTag(ChunksSemantics.ADD_SUBMIT)
            .semantics {
                if (!enabled && !unavailableReason.isNullOrBlank())
                    stateDescription = tr("universal_add_review_controls.unavailable",
                        "Unavailable: {unavailableReason}",
                        unavailableReason)
            }
    ) {
        Text(label)
    }
}
