package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.ActiveLanguage
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/**
 * The app's confirmation and review dialog. A dialog is its own window, so it
 * carries its own [SelectTextAction] beside its buttons; that review covers
 * only this dialog's text and never presses either button. Its text also
 * selects in place with a long press.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
    // One fixed width. A window that asks its content for a width keeps switching between two sizes when the
    // content fills whatever it is offered.
    val width = minOf(LocalConfiguration.current.screenWidthDp - 32, 560).dp
    BasicAlertDialog(onDismissRequest = onDismissRequest, modifier = modifier.width(width).padding(vertical = 16.dp),
        properties = DialogProperties(dismissOnBackPress = properties.dismissOnBackPress,
            dismissOnClickOutside = properties.dismissOnClickOutside, securePolicy = properties.securePolicy,
            usePlatformDefaultWidth = false, decorFitsSystemWindows = properties.decorFitsSystemWindows)) {
        Surface(shape = AlertDialogDefaults.shape, color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation) {
            Column(Modifier.padding(start = 20.dp, top = 18.dp, end = 20.dp, bottom = 10.dp)) {
                // On a short window or with very large text the body shrinks and scrolls. The title and the actions never cover it.
                Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).heightIn(max = (LocalConfiguration.current.screenHeightDp / 3).dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    icon?.let { CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.iconContentColor, content = it) }
                    title?.let {
                        CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.titleContentColor) {
                            ProvideTextStyle(MaterialTheme.typography.titleMedium, it) }
                    }
                }
                if (text != null) Box(Modifier.weight(1f, fill = false)) {
                    CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) { ProseSelectionArea(selection, text) }
                    }
                }
                FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    CopySelectedText(selection)
                    EnglishTextAction()
                    SelectTextAction()
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}

/** With a language pack in use, shows this dialog's built-in English and back. It presses nothing and changes no setting. */
@Composable
private fun EnglishTextAction() {
    if (ActiveLanguage.chosen == null) return
    // Kept on by the Language settings, or by this dialog until it closes.
    val before = remember { ActiveLanguage.showsEnglish }
    DisposableEffect(Unit) { onDispose { ActiveLanguage.showsEnglish = before } }
    TextButton({ ActiveLanguage.showsEnglish = !ActiveLanguage.showsEnglish }, Modifier.testTag("dialog.english")) {
        Text(if (ActiveLanguage.showsEnglish) ActiveLanguage.chosen?.name.orEmpty() else "English")
    }
}
