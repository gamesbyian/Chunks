package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.MediaNameCategory
import io.github.gamesbyian.chunks.model.MediaNameInterpreter
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview

/** Local filename hints for an editable Add checkbox. Never schedule a policy from a category. */
internal enum class FinishOrderCategory(val label: String) {
    EPISODES("TV episodes"), VIDEO("Videos"), AUDIO("Audio"), BOOK("Books"), COMIC("Comics");

    companion object {
        fun of(preview: LocalMetainfoPreview?): FinishOrderCategory? =
            preview?.files?.takeIf { it.size in 2..256 }?.filter { !it.padding && it.sizeBytes > 0 }
                ?.let { files -> classify(files.map { it.path }) }

        fun classify(paths: List<String>): FinishOrderCategory? {
            if (paths.size !in 2..256) return null
            var result: FinishOrderCategory? = null
            var count = 0
            for (path in paths) {
                if (path.length > 1024) return null
                if (path.substringAfterLast('.', "").lowercase() in companions) continue
                val category = when (MediaNameInterpreter.interpret(path).category) {
                    MediaNameCategory.TV_EPISODE -> EPISODES
                    MediaNameCategory.VIDEO -> VIDEO
                    MediaNameCategory.AUDIO -> AUDIO
                    MediaNameCategory.BOOK -> BOOK
                    MediaNameCategory.COMIC -> COMIC
                    else -> return null
                }
                if (result != null && category != result) return null
                result = category
                count++
            }
            return result?.takeIf { count >= 2 }
        }

        private val companions = setOf("srt", "vtt", "ass", "ssa", "sub", "idx", "nfo", "jpg", "png")
    }
}

@Composable
internal fun FinishCategoryChoice(store: FinishInOrderStore, category: FinishOrderCategory?, enabled: Boolean) {
    if (category == null) return
    val scope = rememberCoroutineScope()
    var saved by remember(store, category) { mutableStateOf<Boolean?>(null) }
    var pending by remember(store, category) { mutableStateOf(true) }
    LaunchedEffect(store, category) {
        saved = withContext(Dispatchers.IO) { store.categoryDefault(category) }
        pending = false
    }
    var editing by remember(store, category) { mutableStateOf(false) }
    var failed by remember(store, category) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ editing = !editing }, button, enabled = enabled && !pending) {
        if (pending) Text("Checking ${category.label} default…") else Text("${category.label} · " + when (saved) {
            true -> "Tick for future Adds"
            false -> "Leave unticked for future Adds"
            null -> "Use general default"
        })
    }
    if (!editing) return
    Text("For future multi-file .torrent reviews in this account, use filenames to suggest Finish in Order. This choice leaves the current review and all existing jobs unchanged.")
    fun save(value: Boolean?) {
        if (pending || !enabled) return
        pending = true
        val expected = saved
        scope.launch {
            failed = !withContext(Dispatchers.IO) { store.saveCategoryDefault(category, expected, value) }
            if (!failed) {
                saved = value
                editing = false
            }
            pending = false
        }
    }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ save(true) }, place, enabled = enabled && !pending) { Text("Tick for ${category.label}") }
        OutlinedButton({ save(false) }, place, enabled = enabled && !pending) { Text("Leave unticked for ${category.label}") }
        if (saved != null) OutlinedButton({ save(null) }, place, enabled = enabled && !pending) { Text("Use general default again") }
    }
    if (failed) Text("Could not confirm the change. Reopen to check the saved default.")
}
