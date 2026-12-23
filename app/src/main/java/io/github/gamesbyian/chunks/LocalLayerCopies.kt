package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import io.github.gamesbyian.chunks.engine.LocalPeerLayers
import io.github.gamesbyian.chunks.rpc.readAtMost
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One transient read per selected document. No persisted grants, names or path assumptions. */
internal suspend fun ContentResolver.readLayerCopies(uris: List<Uri>, reserved: List<LocalStoppedSwarmReview.Sample> = emptyList()): List<ByteArray>? {
    if (uris.size !in 1..LocalPeerLayers.MAX_COPIES || uris.distinct().size != uris.size ||
        uris.any { it.scheme != ContentResolver.SCHEME_CONTENT }) return null
    if (reserved.size > LocalPeerLayers.MAX_COPIES - uris.size ||
        reserved.any { it.job.readSize !in 1L..LocalPeerLayers.LIMIT.toLong() }) return null
    var remaining = minOf(LocalPeerLayers.LIMIT - reserved.sumOf { it.job.readSize }, LocalPeerLayers.DOCUMENT_LIMIT.toLong()).toInt()
    if (remaining < uris.size) return null
    return uris.map { uri ->
        currentCoroutineContext().ensureActive()
        if (remaining == 0) return null
        val bytes = openInputStream(uri)?.use { it.readAtMost(remaining + 1) } ?: return null
        if (bytes.size !in 1..remaining) return null
        remaining -= bytes.size
        bytes
    }
}

/** Stage transient grants only. Reject a whole picker result if it would leave an ambiguous set. */
internal fun addLayerDocuments(previous: List<Uri>, picked: List<Uri>): List<Uri>? {
    if (picked.size !in 1..LocalPeerLayers.MAX_COPIES ||
        previous.size > LocalPeerLayers.MAX_COPIES - picked.size) return null
    return (previous + picked).takeIf { all ->
        all.all { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() } &&
            all.distinct().size == all.size
    }
}
