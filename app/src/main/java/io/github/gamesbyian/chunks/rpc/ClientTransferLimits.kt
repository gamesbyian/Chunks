package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicBoolean
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One transfer's own limits, reviewed in any run state. Piece order can be changed only while it is stopped, so a
 * review of a [running] transfer leaves it out. Values are bytes/s. Only Transmission retains a dormant rate independently of the switch.
 */
internal data class ClientTransferLimits(
    val generation: Any, val hash: String, private val added: Long, private val path: String, private val size: Long,
    val values: Map<String, Long>, private val transmissionId: Long? = null, val honorsSession: Boolean? = null,
    val counts: Map<String, Long> = emptyMap(),
    private val sequentialFlag: Boolean? = null, val bandwidthPriority: Long? = null,
    private val normalFiles: Int? = null, private val edgeFlag: Boolean? = null,
    val settingsVersion: String? = null, val running: Boolean = false
) {
    // Deluge rebuilds piece priorities from the file list on disable. Restrict both
    // directions to complete normal-priority selections with sequential mode off.
    val firstLast get() = edgeFlag?.takeIf { transmissionId == null && normalFiles != null && sequentialFlag == false }
    val sequential get() = sequentialFlag?.takeIf { transmissionId != null || edgeFlag == false }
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

    fun proposed(field: String, target: Long): ClientTransferLimits? {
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
        if (field == "first-last") {
            if (firstLast == null || target !in 0L..1L || firstLast == (target == 1L)) return null
            return copy(edgeFlag = target == 1L)
        }
        if (field == "sequential") {
            if (target !in 0L..1L || sequential == null || sequential == (target == 1L)) return null
            return copy(sequentialFlag = target == 1L)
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

    suspend fun change(field: String, target: Long, read: suspend () -> ClientTransferLimits,
        write: suspend (beforeWrite: () -> Unit) -> Unit): ClientOperationOutcome {
        fun refused() = ClientOperationOutcome.Refused(hash, tr("rpc.client_transfer_limits.review_the_transfer_and_its_settings_again",
            "Review the transfer and its settings again."))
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
            else ClientOperationOutcome.Pending(hash, null, tr("rpc.client_transfer_limits.the_transfer_settings_were_not_confirmed",
                "The transfer settings were not confirmed."))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (sent) ClientOperationOutcome.Uncertain(hash, tr("rpc.client_transfer_limits.check_the_transfer_settings_before_continuing",
                "Check the transfer settings before continuing.")) else refused()
        }
    }

    override fun toString() = "Transfer limits (redacted)"
}
