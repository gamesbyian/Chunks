package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Read one displayed setting on demand and after its Local mutation settles. */
@Composable
internal fun <T> rememberLocalDetailsRead(
    infoHash: String, registration: UnifiedTransferObservation?, shown: Boolean,
    refresh: Any? = null, clearOnRefresh: Boolean = false, read: () -> T?
): T? {
    val revision = LocalDetailsRuns.revisions[infoHash] ?: 0
    val observation = remember(
        infoHash, registration?.key, registration?.localRegistration, registration?.reportedSaveFolder,
        revision.takeIf { clearOnRefresh }, refresh.takeIf { clearOnRefresh }, shown.takeIf { clearOnRefresh }
    ) { mutableStateOf<T?>(null) }
    LaunchedEffect(observation, shown, revision, refresh) {
        if (!shown) return@LaunchedEffect
        observation.value = withContext(Dispatchers.IO) {
            try { read() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    return observation.value
}
