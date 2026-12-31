package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * A presentation-only priority chooser. The owning controller retains
 * exact hash/file-index authorization, review, and readback requirements.
 */
@Composable
internal fun RemoteFilePriorityChoices(
    fileIndex: Int,
    filePath: String,
    desired: Int,
    onChoose: (Int) -> Unit
) {
    RemoteFileActionGroup(equalWidths = false, stackSpacing = 6.dp) { cell ->
        priorities.forEachIndexed { index, name ->
            FilePriorityChoice(index, name, fileIndex, filePath, desired == index, cell, onChoose)
        }
    }
}

private val priorities = listOf("Skip", "Normal", "High")

@Composable
private fun FilePriorityChoice(
    value: Int,
    name: String,
    fileIndex: Int,
    filePath: String,
    selected: Boolean,
    modifier: Modifier,
    onChoose: (Int) -> Unit
) {
    FilterChip(
        selected = selected,
        onClick = { onChoose(value) },
        label = { Text(name) },
        modifier = modifier.heightIn(min = 48.dp).semantics {
            contentDescription = "Choose $name priority for file ${fileIndex + 1}: $filePath"
        }
    )
}
