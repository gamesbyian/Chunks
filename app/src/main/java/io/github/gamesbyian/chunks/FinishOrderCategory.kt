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
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Local filename hints for an editable Add checkbox. Never schedule a policy from a category. */
internal enum class FinishOrderCategory(private val labelMessage: Message) {
    EPISODES(message("finish_order_category.tv_episodes", "TV episodes")), VIDEO(message("finish_order_category.videos", "Videos")), AUDIO(message("common.audio", "Audio")), BOOK(message("common.books", "Books")), COMIC(message("common.comics", "Comics"));
    val label: String get() = labelMessage.text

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
                val category = when (MediaNameInterpreter.category(path)) {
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
        if (pending) Text(tr("finish_order_category.checking_default", "Checking {categoryLabel} default…", category.label)) else Text("${category.label} · " + when (saved) {
            true -> tr("finish_order_category.tick_for_future_adds", "Tick for future Adds")
            false -> tr("finish_order_category.leave_unticked_for_future_adds", "Leave unticked for future Adds")
            null -> tr("finish_order_category.use_general_default", "Use general default")
        })
    }
    if (!editing) return
    Text(tr("finish_order_category.for_future_multi_file_torrent_reviews_in",
        "For future multi-file .torrent reviews in this account, use filenames to suggest Finish in Order. This choice leaves the " +
        "current review and all existing jobs unchanged."))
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
        OutlinedButton({ save(true) }, place, enabled = enabled && !pending) { Text(tr("finish_order_category.tick_for",
            "Tick for {categoryLabel}",
            category.label)) }
        OutlinedButton({ save(false) }, place, enabled = enabled && !pending) { Text(tr("finish_order_category.leave_unticked_for",
            "Leave unticked for {categoryLabel}",
            category.label)) }
        if (saved != null) OutlinedButton({ save(null) }, place, enabled = enabled && !pending) { Text(tr("finish_order_category.use_general_default_again",
            "Use general default again")) }
    }
    if (failed) Text(tr("finish_order_category.could_not_confirm_the_change_reopen_to",
        "Could not confirm the change. Reopen to check the saved default."))
}
