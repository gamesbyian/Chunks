package io.github.gamesbyian.chunks

import android.os.ParcelFileDescriptor
import java.io.Closeable

/** An exact, ordered set of read-only archive inputs for a synchronous decoder. */
internal abstract class LocalArchiveInputStage : Closeable {
    abstract val sha256: List<String>
    protected abstract fun openVolume(index: Int): ArchiveReadOnlyVolume?
    protected abstract fun release()

    private val lifecycle = Any()
    private var closed = false
    private var lending = false

    protected fun isOpen(): Boolean = synchronized(lifecycle) { !closed }

    /** Implementations backed by named inputs check their identity before publication. */
    open fun intact(): Boolean = true

    final override fun close() {
        synchronized(lifecycle) {
            if (closed) return
            closed = true
            if (!lending) release()
        }
    }

    /** The consumer must finish using every borrowed descriptor before returning. */
    open fun <T> withReadOnlyVolumes(consume: (List<ArchiveReadOnlyVolume>) -> T): T? {
        synchronized(lifecycle) {
            if (closed || lending || Thread.currentThread().isInterrupted) return null
            lending = true
        }
        val borrowed = ArrayList<ArchiveReadOnlyVolume>(sha256.size)
        try {
            for (index in sha256.indices) {
                if (Thread.currentThread().isInterrupted) return null
                borrowed += openVolume(index) ?: return null
            }
            if (Thread.currentThread().isInterrupted) return null
            return consume(borrowed)
        } finally {
            borrowed.forEach { volume -> runCatching { volume.descriptor.close() } }
            synchronized(lifecycle) {
                lending = false
                if (closed) release()
            }
        }
    }
}

internal data class ArchiveReadOnlyVolume(
    val descriptor: ParcelFileDescriptor,
    val size: Long,
    val sha256: String
)
