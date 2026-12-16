package io.github.gamesbyian.chunks.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.util.Locale

/**
 * Where Details controls hand a file list they have ALREADY read for their exact job (the user
 * opened Files) to media classification. A remote transfer's name alone often cannot tell a
 * film from a photo set or an album; its files can. Never issue a read just to feed this.
 */
fun interface DetailFileEvidenceSink {
    /** Call off the main thread with the hash the read was made for; another job's list is ignored. */
    fun offer(hash: String, files: List<MediaFileHint>)
}

val LocalDetailFileEvidence = staticCompositionLocalOf<DetailFileEvidenceSink?> { null }

/** Binds the sink to Details' exact observed job and its original (client-reported) name. */
@Composable
fun ProvideDetailFileEvidence(key: UnifiedTransferKey?, originalName: String?, content: @Composable () -> Unit) {
    val controller = LocalTransferMediaController.current
    val sink = remember(controller, key, originalName) {
        if (controller == null || key == null || originalName.isNullOrBlank()) null
        else detailFileEvidenceSink(key, originalName) { k, name, files -> controller.offerFileEvidence(k, name, files) }
    }
    CompositionLocalProvider(LocalDetailFileEvidence provides sink, content = content)
}

/**
 * Offers a file list a screen has just shown for one exact job (outside Details' operations, e.g. an
 * expanded server card). Same rules as [ProvideDetailFileEvidence]: no read of its own.
 */
@Composable
fun OfferShownFileEvidence(key: UnifiedTransferKey?, originalName: String, files: List<MediaFileHint>?) {
    val controller = LocalTransferMediaController.current ?: return
    if (key == null || files.isNullOrEmpty() || originalName.isBlank()) return
    androidx.compose.runtime.LaunchedEffect(controller, key, originalName, files) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            detailFileEvidenceSink(key, originalName) { k, n, f -> controller.offerFileEvidence(k, n, f) }.offer(key.infoHash, files)
        }
    }
}

internal fun detailFileEvidenceSink(
    key: UnifiedTransferKey, originalName: String,
    offer: (MediaTransferKey, String, List<MediaFileHint>) -> Unit
): DetailFileEvidenceSink {
    val mediaKey = MediaTransferKey.of(key)
    val exact = key.infoHash.lowercase(Locale.ROOT)
    return DetailFileEvidenceSink { hash, files ->
        if (hash.lowercase(Locale.ROOT) == exact && files.isNotEmpty())
            offer(mediaKey, originalName, files.take(LocalEngineMediaFileEvidence.MAX_FILES))
    }
}
