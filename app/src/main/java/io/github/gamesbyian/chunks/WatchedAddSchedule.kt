package io.github.gamesbyian.chunks

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class WatchedOrigin private constructor(val folder: Uri, val entry: LocalWatchedFolder.Entry) {
    companion object {
        // Called on the document reader's IO lane. Exclude tracker, web seed and DHT node lists.
        fun eligible(folder: Uri, entry: LocalWatchedFolder.Entry, read: PendingLocalAdd): WatchedOrigin? {
            val p = read.preview
            if (p.isPrivate || p.trackerCount != 0 || p.v2InfoHash != null || p.files.isNotEmpty() ||
                p.fileCount != 1 || LocalOwnedAddFolder.normalizedName(p.name) != p.name || p.name.isBlank()) return null
            if (TorrentMetainfoReader.publicLinks(read.bytes, p.identity) == null) return null
            val copy = runCatching { TorrentMetainfoReader.infoOnlyCopy(read.bytes) }.getOrNull() ?: return null
            if (copy.namesSource || copy.droppedKeys.any { it !in setOf("created by", "creation date", "comment", "encoding") })
                return null
            return WatchedOrigin(folder, entry)
        }
    }
}

/** One foreground consent. Consumed even if the provider fails or submission loses its reply. */
internal class WatchedAddSchedule(
    private val draft: PendingLocalAdd,
    private val destination: File,
    private val due: Long
) {
    private val taken = AtomicBoolean()
    private val cancelled = AtomicBoolean()
    fun cancel() { cancelled.set(true) }

    suspend fun dispatch(store: LocalWatchedFolder, now: () -> Long, current: () -> Boolean, mayRead: () -> Boolean, submit: () -> Unit): Boolean {
        fun live() = !cancelled.get() && now() in due..(due + 30_000)
        if (now() < due || !taken.compareAndSet(false, true) || !live() || !current()) return false
        val origin = draft.watchedOrigin ?: return false
        val checked = withContext(Dispatchers.IO) {
            try {
                val fresh = store.review(origin.folder, origin.entry) { live() && mayRead() }?.readOnlyReview
                fresh?.watchedOrigin != null && fresh.preview == draft.preview &&
                    draft.stillMatchesReviewedSource(fresh.bytes) && draft.stillMatchesReviewedSource(draft.bytes) &&
                    Files.notExists(File(destination, draft.preview.name).toPath(), LinkOption.NOFOLLOW_LINKS)
            } catch (_: SecurityException) { false }
        }
        if (!checked || !live() || !current()) return false
        submit()
        return true
    }
}

@Composable
internal fun WatchedAddTimer(
    draft: PendingLocalAdd, place: LocalDownloadPlace, destination: File, start: Boolean, artwork: Boolean,
    current: () -> Boolean, submit: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestCurrent by rememberUpdatedState(current)
    val latestSubmit by rememberUpdatedState(submit)
    var review by remember(draft, place, destination, start, artwork, lifecycle) { mutableStateOf<FolderDisclosure?>(null) }
    OutlinedButton(onClick = {
        val disclosure = folderDisclosure(context)
        if (current() && currentFolderDisclosure(context, disclosure)) review = disclosure
    }) { Text("Schedule this Add once") }
    val disclosure = review ?: return
    var timer by remember(disclosure) { mutableStateOf<WatchedAddSchedule?>(null) }
    var refused by remember(disclosure) { mutableStateOf(false) }
    fun close() {
        timer?.cancel()
        review = null
    }
    DisposableEffect(lifecycle, disclosure) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) close() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            timer?.cancel()
        }
    }
    fun active() = review === disclosure && lifecycle.currentState == Lifecycle.State.RESUMED &&
        currentFolderDisclosure(context, disclosure) && latestCurrent()
    LaunchedEffect(timer) {
        val scheduled = timer ?: return@LaunchedEffect
        delay(60_000)
        if (scheduled.dispatch(LocalWatchedFolder(context), SystemClock::elapsedRealtime, ::active,
                { currentFolderDisclosure(context, disclosure) }, latestSubmit))
            close()
        else refused = true
    }
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(if (refused) "Schedule expired" else if (timer == null) "Add in one minute?" else "Waiting to add") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(draft.watchedOrigin!!.entry.name)
                Text(draft.preview.expectedHash)
                Text("This device · " + place.title)
                Text(File(destination, draft.preview.name).path)
                Text(if (start) "Start after adding. Download and upload may use data." else "Keep stopped.")
                Text(if (artwork) "Automatic artwork on." else "Automatic artwork off.")
                Text("Keep this review open. Chunks checks the file again and keeps the original. Leaving before submission cancels the timer. Once submitted, Add can finish after you leave.")
                if (refused) Text("Checks failed or the time window passed. Nothing was submitted.")
            }
        },
        confirmButton = {
            if (timer == null) TextButton(onClick = {
                if (active()) timer = WatchedAddSchedule(draft, destination, SystemClock.elapsedRealtime() + 60_000)
                else close()
            }) { Text(if (start) "Schedule Add and Start" else "Schedule stopped Add") }
        },
        dismissButton = { TextButton(onClick = ::close) { Text(if (refused) "Close" else "Cancel") } }
    )
}
