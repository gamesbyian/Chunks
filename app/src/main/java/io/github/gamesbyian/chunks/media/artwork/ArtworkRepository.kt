package io.github.gamesbyian.chunks.media.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import io.github.gamesbyian.chunks.media.ArtworkCandidate
import io.github.gamesbyian.chunks.media.ArtworkRole
import io.github.gamesbyian.chunks.media.MediaHostPolicy
import io.github.gamesbyian.chunks.media.MediaHttp
import io.github.gamesbyian.chunks.media.MediaHttpException
import io.github.gamesbyian.chunks.media.MediaHttpFailure
import io.github.gamesbyian.chunks.media.whileAllowed
import java.io.ByteArrayOutputStream
import io.github.gamesbyian.chunks.l10n.tr

sealed class ArtworkLoadResult {
    data class Loaded(val bitmap: Bitmap, val source: ArtworkCandidate, val fromCache: Boolean) : ArtworkLoadResult()
    /** No usable image; callers show bundled category art. [reasons] are safe diagnostics. */
    data class Unavailable(val reasons: List<String>) : ArtworkLoadResult()
}

/**
 * Bounds decoding and fits artwork without changing its aspect ratio.
 */
object ArtworkComposer {
    fun decodeBounded(bytes: ByteArray, target: Int): Pair<Bitmap?, String?> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        ArtworkBytesPolicy.dimensionsOk(bounds.outWidth, bounds.outHeight)?.let { return null to it }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ArtworkBytesPolicy.sampleSize(bounds.outWidth, bounds.outHeight, target)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
            ?: return null to tr("artwork.artwork_repository.image_could_not_be_decoded", "Image could not be decoded")
        return bmp to null
    }

    fun fit(src: Bitmap, maxEdge: Int): Bitmap {
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(src.width, src.height))
        if (scale >= 1f) return src
        return Bitmap.createScaledBitmap(src, maxOf(1, (src.width * scale).toInt()), maxOf(1, (src.height * scale).toInt()), true)
    }

    fun encode(b: Bitmap): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
}

/**
 * Artwork retrieval with memory + disk caches, negative caching, offline fallback and deterministic
 * candidate order. Blocking; call from a background dispatcher. Never writes outside [disk]'s
 * app-private directory and never touches transfer payloads.
 */
class ArtworkRepository(
    private val http: MediaHttp,
    private val disk: ArtworkDiskCache,
    /** Provider id → artwork host policy (from MediaProviderInfo.artworkHosts). */
    private val hostPolicyFor: (String) -> MediaHostPolicy?,
    memoryBytes: Int = defaultMemoryBytes(),
    /** Durable app-private storage for explicit imported images, distinct from reclaimable poster cache. */
    private val importedDisk: ArtworkDiskCache = disk
) {
    companion object {
        const val SQUARE_SIZE = 384
        const val POSTER_EDGE = 720
        const val NEGATIVE_TTL_MS = 6L * 3600_000
        const val NOT_FOUND_TTL_MS = 3L * 24 * 3600_000
        fun defaultMemoryBytes(): Int = (Runtime.getRuntime().maxMemory() / 16).coerceAtMost(24L * 1024 * 1024).toInt()
    }

    /** Serializes a user purge with downloaded derivative and failure-marker writes. */
    private val mutationLock = Any()

    private val memory = object : LruCache<String, Bitmap>(memoryBytes) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun memoryCached(source: ArtworkCandidate, role: ArtworkRole): Bitmap? = memory.get(key(source, role))

    /**
     * Cheap disk presence check for offscreen prefetch decisions. Invoke off the main thread.
     * A cached derivative is already available to future rows; don't re-decode it on every
     * inventory notification. Negative cache deadlines still govern failed image URLs.
     */
    fun hasCachedSquare(candidates: List<ArtworkCandidate>, role: ArtworkRole = ArtworkRole.SQUARE): Boolean =
        ArtworkSelector.order(candidates, role).any { cachedDerivative(it, role) }

    internal fun hasCachedArtwork(candidate: ArtworkCandidate, role: ArtworkRole): Boolean =
        ArtworkSelector.supports(candidate.role, role) && cachedDerivative(candidate, role)

    private fun cachedDerivative(candidate: ArtworkCandidate, role: ArtworkRole): Boolean {
        val key = key(candidate, role)
        return memory.get(key) != null || importedDisk.hasPlausibleProcessedJpeg(key) ||
            (importedDisk !== disk && disk.hasPlausibleProcessedJpeg(key))
    }

    private fun key(source: ArtworkCandidate, role: ArtworkRole) =
        ArtworkBytesPolicy.cacheKey(if (source.provider == io.github.gamesbyian.chunks.media.LOCAL_PROVIDER) source.url else "natural|" + source.url, role, if (role == ArtworkRole.SQUARE) SQUARE_SIZE else POSTER_EDGE)

    /** Explicitly selected images are durable, including official-provider alternatives.
     * An image chosen before its HTTP response is available is pinned first, then stored on fetch.
     * Ordinary automatically fetched provider art stays in the reclaimable LRU cache. */
    fun pin(source: ArtworkCandidate, role: ArtworkRole) = synchronized(mutationLock) {
        val k = key(source, role)
        if (source.provider != io.github.gamesbyian.chunks.media.LOCAL_PROVIDER && importedDisk !== disk) {
            // A chosen image may still exist only in decoded memory after Android
            // reclaimed cacheDir. Encode that already-processed bitmap if necessary.
            val bytes = disk.get(k) ?: memory.get(k)?.let(ArtworkComposer::encode)
            if (bytes != null) importedDisk.putPinned(k, bytes)
            disk.unpin(k) // Legacy provider pin moves to the durable store.
        }
        importedDisk.pin(k)
    }

    fun unpin(source: ArtworkCandidate, role: ArtworkRole) = synchronized(mutationLock) {
        val k = key(source, role)
        importedDisk.unpin(k)
        if (source.provider != io.github.gamesbyian.chunks.media.LOCAL_PROVIDER) {
            // Only a deliberate selected image belongs in persistent storage.
            // Ordinary provider cache copies remain available until LRU eviction.
            if (importedDisk !== disk) importedDisk.remove(k)
            disk.unpin(k)
        }
    }

    /** Try candidates in deterministic order; the first usable one wins. */
    fun load(candidates: List<ArtworkCandidate>, role: ArtworkRole, allowNetwork: Boolean, providerOrder: List<String> = emptyList(), requestAllowed: () -> Boolean = { true }): ArtworkLoadResult {
        val reasons = mutableListOf<String>()
        for (c in ArtworkSelector.order(candidates, role, providerOrder)) {
            when (val r = loadOne(c, role, allowNetwork, requestAllowed)) {
                is ArtworkLoadResult.Loaded -> return r
                is ArtworkLoadResult.Unavailable -> reasons.addAll(r.reasons)
            }
        }
        if (candidates.isEmpty()) reasons.add(tr("artwork.artwork_repository.no_artwork_offered", "No artwork offered"))
        return ArtworkLoadResult.Unavailable(reasons)
    }

    /**
     * Import a user-picked image (already read with a size bound). Same validation and composition as
     * remote art; the derivative is pinned in app-private storage, so the original URI is not retained.
     */
    fun importLocal(bytes: ByteArray): Pair<ArtworkCandidate?, String?> {
        val check = ArtworkBytesPolicy.check(bytes, null)
        if (check is ArtworkBytesCheck.Rejected) return null to check.reason
        val (decoded, err) = ArtworkComposer.decodeBounded(bytes, POSTER_EDGE)
        if (decoded == null) return null to (err ?: tr("artwork.artwork_repository.image_could_not_be_decoded",
            "Image could not be decoded"))
        val processed = ArtworkComposer.fit(decoded, POSTER_EDGE)
        if (processed !== decoded) decoded.recycle()
        val encoded = ArtworkComposer.encode(processed)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(encoded).toHexString(0, 20)
        val candidate = ArtworkCandidate(io.github.gamesbyian.chunks.media.LOCAL_PROVIDER, "local:$digest", ArtworkRole.SQUARE,
            processed.width, processed.height)
        val k = key(candidate, ArtworkRole.SQUARE)
        synchronized(mutationLock) {
            importedDisk.putPinned(k, encoded)
            memory.put(k, processed)
        }
        return candidate to null
    }

    /**
     * Explicit user "Use image URL": bounded download under [UserImageUrlPolicy] (public HTTPS hosts
     * only, every redirect hop rechecked), then the same validation as a device import.
     */
    fun importFromUrl(
        url: String, hostPolicy: MediaHostPolicy = UserImageUrlPolicy.hostPolicy(), requestAllowed: () -> Boolean = { true }
    ): Pair<ArtworkCandidate?, String?> {
        if (!requestAllowed()) return null to tr("artwork.artwork_repository.image_link_is_no_longer_authorized",
            "Image link is no longer authorized")
        val checked = when (val c = UserImageUrlPolicy.check(url)) {
            is UserImageUrlPolicy.Check.Refused -> return null to c.reason
            is UserImageUrlPolicy.Check.Ok -> c.url
        }
        val resp = try {
            http.get(checked, hostPolicy.whileAllowed(requestAllowed),
                mapOf("Accept" to "image/jpeg,image/png,image/webp"), ArtworkBytesPolicy.MAX_BYTES)
        } catch (e: MediaHttpException) {
            return null to when (e.failure) {
                MediaHttpFailure.BLOCKED_HOST -> tr("common.local_or_private_addresses_are_not_allowed",
                    "Local or private addresses are not allowed")
                MediaHttpFailure.TOO_LARGE -> tr("common.image_too_large", "Image too large")
                MediaHttpFailure.OFFLINE -> tr("common.offline", "Offline")
                MediaHttpFailure.TIMEOUT -> tr("common.timed_out", "Timed out")
                else -> tr("artwork.artwork_repository.download_failed", "Download failed")
            }
        }
        if (!requestAllowed()) return null to tr("artwork.artwork_repository.image_link_is_no_longer_authorized",
            "Image link is no longer authorized")
        if (resp.status != 200) return null to tr("artwork.artwork_repository.image_link_returned",
            "Image link returned {status}",
            resp.status)
        val check = ArtworkBytesPolicy.check(resp.body, resp.header("Content-Type"))
        if (check is ArtworkBytesCheck.Rejected) return null to check.reason
        return importLocal(resp.body)
    }

    /** Forget a user import (caller has verified no other assignment references it). */
    fun removeLocal(c: ArtworkCandidate) {
        if (c.provider != io.github.gamesbyian.chunks.media.LOCAL_PROVIDER) return
        val k = key(c, ArtworkRole.SQUARE)
        synchronized(mutationLock) {
            memory.remove(k)
            importedDisk.remove(k)
            // Remove a legacy cached import as well, avoiding resurrection from the migration path.
            if (importedDisk !== disk) disk.remove(k)
        }
    }

    /** A memory hit alone cannot establish that another assignment can retain an import. */
    internal fun verifiedImport(c: ArtworkCandidate): ArtworkLoadResult.Loaded? = synchronized(mutationLock) {
        if (c.provider != io.github.gamesbyian.chunks.media.LOCAL_PROVIDER || c.role != ArtworkRole.SQUARE)
            return@synchronized null
        val k = key(c, ArtworkRole.SQUARE)
        val bytes = importedDisk.get(k) ?: return@synchronized null
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(0, 20)
        if (c.url != "local:$digest" || !importedDisk.isPinned(k)) return@synchronized null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@synchronized null
        ArtworkLoadResult.Loaded(bitmap, c, true)
    }

    fun loadOne(c: ArtworkCandidate, role: ArtworkRole, allowNetwork: Boolean, requestAllowed: () -> Boolean = { true }): ArtworkLoadResult {
        val local = c.provider == io.github.gamesbyian.chunks.media.LOCAL_PROVIDER
        val k = key(c, if (local) ArtworkRole.SQUARE else role)
        memory.get(k)?.let { return ArtworkLoadResult.Loaded(it, c, true) }
        if (!local) synchronized(mutationLock) {
            val legacyKey = ArtworkBytesPolicy.cacheKey(c.url, role,
                if (role == ArtworkRole.SQUARE) SQUARE_SIZE else POSTER_EDGE)
            val legacy = listOf(importedDisk, disk).firstOrNull { it.isPinned(legacyKey) }
            legacy?.get(legacyKey)?.let { bytes ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { bitmap ->
                    importedDisk.putPinned(k, bytes)
                    legacy.unpin(legacyKey)
                    memory.put(k, bitmap)
                    return ArtworkLoadResult.Loaded(bitmap, c, true)
                }
            }
        }
        synchronized(mutationLock) {
            // User-imported images are durable presentation choices. Earlier app versions kept
            // them in cacheDir; migrate such an image on its first successful read without
            // changing its digest/assignment identity or exposing the original imported URI.
            val retainPin = local || importedDisk.isPinned(k) || disk.isPinned(k)
            val stores = if (importedDisk !== disk) listOf(importedDisk, disk) else listOf(disk)
            for (store in stores) {
                val bytes = store.get(k) ?: continue
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (decoded != null) {
                    if (store !== importedDisk && retainPin) {
                        importedDisk.putPinned(k, bytes)
                        if (importedDisk !== disk) disk.unpin(k)
                    }
                    memory.put(k, decoded)
                    return ArtworkLoadResult.Loaded(decoded, c, true)
                }
                if (!local || store === importedDisk) store.remove(k)
            }
            // Preserve a chosen image's intent even if its previous durable
            // derivative was corrupt: a later permitted fetch can repair it.
            if (retainPin && !importedDisk.isPinned(k)) importedDisk.pin(k)
        }
        if (local) return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.your_image_is_no_longer_stored",
            "Your image is no longer stored")))
        if (disk.isNegative(k)) return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.recently_failed_will_retry_later",
            "Recently failed; will retry later")))
        if (!allowNetwork || !requestAllowed()) return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.not_cached_network_not_allowed",
            "Not cached; network not allowed")))
        val policy = hostPolicyFor(c.provider) ?: return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.unknown_artwork_source",
            "Unknown artwork source")))
        val resp = try {
            http.get(c.url, policy.whileAllowed(requestAllowed), mapOf("Accept" to "image/jpeg,image/png,image/webp"), ArtworkBytesPolicy.MAX_BYTES)
        } catch (e: MediaHttpException) {
            // Revocation is not a provider/image failure and must not poison the shared cache.
            if (!requestAllowed()) return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.not_cached_network_not_allowed",
                "Not cached; network not allowed")))
            if (e.failure != MediaHttpFailure.OFFLINE) markFailedIfAllowed(k, NEGATIVE_TTL_MS, requestAllowed)
            return ArtworkLoadResult.Unavailable(listOf(e.message ?: tr("artwork.artwork_repository.download_failed", "Download failed")))
        }
        if (!requestAllowed()) return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.not_cached_network_not_allowed",
            "Not cached; network not allowed")))
        if (resp.status == 404) { markFailedIfAllowed(k, NOT_FOUND_TTL_MS, requestAllowed); return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.no_image_at_source",
            "No image at source"))) }
        if (resp.status != 200) { markFailedIfAllowed(k, NEGATIVE_TTL_MS, requestAllowed); return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.image_source_error",
            "Image source error {status}",
            resp.status))) }
        val check = ArtworkBytesPolicy.check(resp.body, resp.header("Content-Type"))
        if (check is ArtworkBytesCheck.Rejected) { markFailedIfAllowed(k, NOT_FOUND_TTL_MS, requestAllowed); return ArtworkLoadResult.Unavailable(listOf(check.reason)) }
        val target = if (role == ArtworkRole.SQUARE) SQUARE_SIZE else POSTER_EDGE
        val (decoded, err) = ArtworkComposer.decodeBounded(resp.body, target)
        if (decoded == null) { markFailedIfAllowed(k, NOT_FOUND_TTL_MS, requestAllowed); return ArtworkLoadResult.Unavailable(listOf(err ?: tr("artwork.artwork_repository.decode_failed",
            "Decode failed"))) }
        val processed = ArtworkComposer.fit(decoded, target)
        if (processed !== decoded) decoded.recycle()
        val encoded = ArtworkComposer.encode(processed)
        synchronized(mutationLock) {
            // The same lock protects Clear-all. If revocation wins first, no image or
            // negative-cache side effect may reappear on disk or in memory.
            if (!requestAllowed()) return ArtworkLoadResult.Unavailable(listOf(tr("artwork.artwork_repository.not_cached_network_not_allowed",
                "Not cached; network not allowed")))
            disk.put(k, encoded)
            if (importedDisk !== disk && (importedDisk.isPinned(k) || disk.isPinned(k))) {
                // Choosing a poster can precede its first HTTP response.
                // Keep a durable processed derivative only for that explicit selection.
                importedDisk.putPinned(k, encoded)
                disk.unpin(k)
            }
            memory.put(k, processed)
        }
        return ArtworkLoadResult.Loaded(processed, c, false)
    }

    /** Called by Clear-all after the controller has synchronously revoked in-flight generations. */
    fun clearSafely(clearDisk: () -> Unit) = synchronized(mutationLock) {
        clearDisk()
        memory.evictAll()
    }

    fun clearMemory() = synchronized(mutationLock) { memory.evictAll() }

    private fun markFailedIfAllowed(key: String, ttlMs: Long, requestAllowed: () -> Boolean) {
        synchronized(mutationLock) {
            if (requestAllowed()) disk.markFailed(key, ttlMs)
        }
    }
}
