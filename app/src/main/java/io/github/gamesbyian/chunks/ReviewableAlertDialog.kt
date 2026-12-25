package io.github.gamesbyian.chunks

import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties

/**
 * The app's confirmation and review dialog. A dialog is its own window, so it
 * carries its own [SelectTextAction] beside its buttons; that review covers
 * only this dialog's text and never presses either button. Its text also
 * selects in place with a long press.
 */
@Composable
internal fun ReviewableAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties()
) {
    val selection = rememberProseSelection()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = {
            CopySelectedText(selection)
            SelectTextAction()
            dismissButton?.invoke()
        },
        icon = icon,
        title = title,
        text = text?.let { shown -> { ProseSelectionArea(selection, shown) } },
        properties = properties
    )
}
