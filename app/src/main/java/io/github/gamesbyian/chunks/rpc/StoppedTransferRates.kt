package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean

/** Values are bytes/s. Only Transmission retains a dormant rate independently of the switch. */
internal data class StoppedTransferRates(
    val generation: Any, val hash: String, private val added: Long, private val path: String, private val size: Long,
    val values: Map<String, Long>, private val transmissionId: Long? = null, val honorsSession: Boolean? = null,
    val counts: Map<String, Long> = emptyMap(),
    val sequential: Boolean? = null, val bandwidthPriority: Long? = null
) {
    val step = if (transmissionId == null) 1024L else 1000L
    val allowsUnlimitedCount get() = transmissionId == null
    private val consumed = AtomicBoolean()

    init {
        require(added > 0 && size > 0 && path.isNotBlank())
        require(counts.all { (name, count) ->
            (name == "peers" || allowsUnlimitedCount && name == "upload-slots") &&
                (count in 1..ClientNetworkEditor.MAX_PEERS || allowsUnlimitedCount && count == -1L)
        })
        require(values.values.all { it in 0..Int.MAX_VALUE.toLong() && it % step == 0L })
        require(values.keys == if (transmissionId == null) setOf("download", "upload")
            else setOf("download", "upload", "stored-download", "stored-upload"))
    }

    fun proposed(field: String, target: Long): StoppedTransferRates? {
        if (field == "session-limits") {
            if (transmissionId == null || honorsSession == null || target !in 0L..1L ||
                honorsSession == (target == 1L)) return null
            return copy(honorsSession = target == 1L)
        }
        if (field == "bandwidth-priority") {
            if (transmissionId == null || bandwidthPriority == null || target !in -1L..1L ||
                bandwidthPriority == target) return null
            return copy(bandwidthPriority = target)
        }
        if (field == "sequential") {
            if (target !in 0L..1L || sequential == null || sequential == (target == 1L)) return null
            return copy(sequential = target == 1L)
        }
        if (field in counts) {
            if (target == counts[field] ||
                target !in 1..ClientNetworkEditor.MAX_PEERS && !(allowsUnlimitedCount && target == -1L)) return null
            return copy(counts = counts + (field to target))
        }
        if (field !in values || target == values[field] || target !in 0..Int.MAX_VALUE.toLong() ||
            target % step != 0L || field.startsWith("stored-") && values[field.removePrefix("stored-")] != 0L) return null
        val updated = values + (field to target)
        return copy(values = if (target > 0 && "stored-$field" in values)
            updated + ("stored-$field" to target) else updated)
    }

    suspend fun change(field: String, target: Long, read: suspend () -> StoppedTransferRates,
        write: suspend (beforeWrite: () -> Unit) -> Unit): ClientOperationOutcome {
        fun refused() = ClientOperationOutcome.Refused(hash, "Review the stopped transfer and its settings again.")
        val context = currentCoroutineContext()
        val boundary = context[ClientOperationWriteBoundary] ?: return refused()
        val expected = proposed(field, target) ?: return refused()
        if (context[RemoteWriteOwnerFence] == null || !consumed.compareAndSet(false, true)) return refused()
        var sent = false
        return try {
            if (read() != this) return refused()
            write {
                check(!sent)
                boundary.beforeWrite()
                sent = true
            }
            if (sent && read() == expected) ClientOperationOutcome.Verified(hash, null)
            else ClientOperationOutcome.Pending(hash, null, "The transfer settings were not confirmed.")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (sent) ClientOperationOutcome.Uncertain(hash, "Check the transfer settings before continuing.") else refused()
        }
    }

    override fun toString() = "Stopped transfer limits (redacted)"
}
