package io.github.gamesbyian.chunks.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * At most one pending native resume-save request per infohash and handle.
 * Timed-out requests remain pending until their callback or explicit cancellation,
 * so a timeout alone never makes a subsequent request eligible for an old alert.
 * The native handle identity is required for completion and cancellation: an
 * alert for a removed handle cannot acknowledge a re-added torrent of the same hash.
 */
internal class LocalResumeSaveRequests<H : Any> {
    internal class Request<H : Any>(val handle: H, val promotion: LocalRetainedFileMap.Record? = null) {
        private val latch = CountDownLatch(1)
        @Volatile private var confirmed = false
        /** Used on the alert dispatcher when completion needs a fresh native snapshot. */
        var saveAgainAfterCompletion = false

        fun resolve(success: Boolean) {
            confirmed = success
            latch.countDown()
        }

        /** A completed FAILED request can still be followed by a fresh save;
         * an unresolved old callback must never acknowledge a new checkpoint. */
        fun awaitSettled(timeoutNanos: Long): Boolean =
            latch.await(timeoutNanos.coerceAtLeast(0L), TimeUnit.NANOSECONDS)

        fun awaitConfirmed(timeoutNanos: Long): Boolean =
            awaitSettled(timeoutNanos) && confirmed
    }

    private val outstanding = ConcurrentHashMap<String, Request<H>>()

    /** Read-only witness of a pending pre-Stop save for this exact handle. */
    fun pendingFor(key: String, handle: H): Request<H>? =
        outstanding[key]?.takeIf { it.handle == handle }

    fun acquire(key: String, handle: H, promotion: LocalRetainedFileMap.Record? = null,
                invokeNative: () -> Unit): Request<H> {
        val proposed = Request(handle, promotion)
        val existing = outstanding.putIfAbsent(key, proposed)
        if (existing != null) {
            // Fail closed if removal/re-add raced an outstanding old generation.
            // Never coalesce two different native handles on the same infohash.
            // An ordinary checkpoint cannot authorize either promotion phase.
            if (existing.handle == handle && existing.promotion === promotion) return existing
            proposed.resolve(false)
            return proposed
        }
        try {
            invokeNative()
        } catch (_: Exception) {
            if (outstanding.remove(key, proposed)) proposed.resolve(false)
        }
        return proposed
    }

    fun complete(key: String, handle: H, persisted: Boolean) {
        val request = outstanding[key] ?: return
        if (request.handle == handle) completeRequest(key, request, persisted)
    }

    fun completeRequest(key: String, request: Request<H>, persisted: Boolean): Boolean {
        if (!outstanding.remove(key, request)) return false
        request.resolve(persisted)
        return true
    }

    fun cancel(key: String, handle: H) {
        val request = outstanding[key] ?: return
        if (request.handle == handle && outstanding.remove(key, request)) request.resolve(false)
    }

    fun cancelAll() {
        // Conditional removal prevents a retired generation's cancellation from
        // accidentally retiring a newly registered request at the same key.
        // The concurrent view can lose its last entry while taking the snapshot.
        // Its array copy tolerates that change and keeps the snapshot before resolution.
        outstanding.entries.toTypedArray().forEach { (key, request) ->
            if (outstanding.remove(key, request)) request.resolve(false)
        }
    }
}
