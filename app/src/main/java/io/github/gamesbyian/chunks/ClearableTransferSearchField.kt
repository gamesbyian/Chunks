package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Controlled search input: caller retains query, environment subset, sort,
 * selection and persistence. A 48dp × inside the field clears only the text and
 * keeps the keyboard there; it is present exactly while there is text to clear.
 * No engine, server or transfer side effects.
 */
@Composable
internal fun ClearableTransferSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    semanticTag: String? = null
) {
    val fieldFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val clear: () -> Unit = {
        onValueChange("")
        // Only re-focus after an explicit clear gesture, not recomposition.
        fieldFocus.requestFocus()
    }
    // The same trailing control at every width and text size: it never pushes the results down.
    Box(modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            // Results already filter as you type, so the keyboard's Search
            // key just closes the keyboard and returns the persistent footer.
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                keyboard?.hide()
                focusManager.clearFocus()
            }),
            trailingIcon = if (value.isNotEmpty()) {
                {
                    IconButton(
                        onClick = clear,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = tr("common.clear_search", "Clear search") }
                    ) {
                        Text("×", style = MaterialTheme.typography.headlineSmall)
                    }
                }
            } else null,
            modifier = Modifier.fillMaxWidth()
                .then(semanticTag?.let { Modifier.testTag(it) } ?: Modifier)
                .focusRequester(fieldFocus)
        )
    }
}
