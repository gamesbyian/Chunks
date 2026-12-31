package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Finish in Order on any [TorrentClient] reached through the one shared
 * [ClientOperations] workflow (Transmission, qBittorrent, Deluge). The same
 * journaled [FinishInOrderRunner] decides each step; this port only observes
 * and applies.
 *
 * - Levels: a client that stores a distinct Low runs the planner's full mode
 *   (active High, lookahead Normal, background Low); one that does not runs
 *   two-band mode (active High, the rest Normal), so Low is never requested.
 * - Completion is the client's own per-file completed bytes. A client that
 *   does not report them makes the transfer not observable, so nothing is written.
 * - Each step is at most ONE [ClientOperations.setFilePriorities] write, after
 *   a fresh read confirms every changed file still has its expected level;
 *   that write is verified by the shared readback and never replayed.
 */
internal class ClientFinishInOrderPort(
    private val readFiles: suspend (infoHash: String) -> List<ClientFile>?,
    /** One checked, verified priority write. The layout must hold before and after; the precondition before. */
    private val writeLevels: suspend (infoHash: String, wanted: Map<Int, ClientFilePriority>,
        layoutValid: (List<ClientFile>) -> Boolean, precondition: (List<ClientFile>) -> Boolean) -> ClientOperationOutcome,
    storedLevels: Set<ClientFilePriority>,
    private val environment: String? = null,
    private val saveRecord: (String, FinishInOrderRecord) -> Boolean
) : FinishInOrderRunner.Port {
    constructor(
        operations: ClientOperations, storedLevels: Set<ClientFilePriority>, environment: String? = null,
        saveRecord: (String, FinishInOrderRecord) -> Boolean
    ) : this({ operations.files(it) }, { infoHash, wanted, layoutValid, precondition ->
        operations.setFilePrioritiesChecked(infoHash, wanted, layoutValid, precondition)
    }, storedLevels, environment, saveRecord)


    override val twoBands: Boolean = ClientFilePriority.LOW !in storedLevels

    override suspend fun observe(infoHash: String): List<FinishInOrderPlanner.Observed>? = try {
        readFiles(infoHash)?.let { files ->
            if (files.any { it.completedBytes == null }) null
            else files.map { file ->
                FinishInOrderPlanner.Observed(asPlannerFile(file), verifiedBytes = requireNotNull(file.completedBytes))
            }
        }
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }

    override suspend fun apply(
        infoHash: String, record: FinishInOrderRecord, changes: List<FinishInOrderPlanner.Change>
    ): LocalFileBatchOutcome {
        if (changes.isEmpty()) return LocalFileBatchOutcome.UNCHANGED
        val reviewed = record.policy.order.associateBy { it.index }
        if (changes.map { it.index }.toSet().size != changes.size ||
            changes.any { it.index !in reviewed }) return LocalFileBatchOutcome.STALE_REVIEW

        val wanted = changes.associate { it.index to toClient(it.requestedPriority) }
        return when (recordedRule(environment, infoHash, TransferActionKind.FILE_PRIORITY, TransferActionOrigin.ORDER) {
            writeLevels(infoHash, wanted,
            { files ->
                // These paths came from this adapter. Check the whole reviewed
                // order at the write boundary and on independent readback.
                val byIndex = files.associateBy { it.index }
                reviewed.values.all { file ->
                    val now = byIndex[file.index]
                    now != null && now.sizeBytes == file.sizeBytes && now.path == file.path
                }
            },
            { files ->
                val byIndex = files.associateBy { it.index }
                changes.all { change ->
                    val now = byIndex.getValue(change.index)
                    now.priority != ClientFilePriority.SKIP && toPlanner(now.priority) == change.expectedPriority
                }
            }) }) {
            is ClientOperationOutcome.Verified -> LocalFileBatchOutcome.VERIFIED
            // A definite refusal sent nothing.
            is ClientOperationOutcome.Refused -> LocalFileBatchOutcome.STALE_REVIEW
            // Pending or Uncertain: something may have landed; the runner reconciles, never replays.
            is ClientOperationOutcome.Pending, is ClientOperationOutcome.Uncertain -> LocalFileBatchOutcome.UNCERTAIN
        }
    }

    override fun save(infoHash: String, record: FinishInOrderRecord) = saveRecord(infoHash, record)

    internal companion object {
        fun toPlanner(priority: ClientFilePriority): Int = when (priority) {
            ClientFilePriority.SKIP -> 0
            ClientFilePriority.LOW -> FinishInOrderPlanner.LOW
            ClientFilePriority.NORMAL -> FinishInOrderPlanner.NORMAL
            ClientFilePriority.HIGH -> FinishInOrderPlanner.HIGH
        }

        fun toClient(planner: Int): ClientFilePriority {
            require(planner in 0..FinishInOrderPlanner.HIGH) { tr("common.unsupported_finish_in_order_priority",
                "Unsupported Finish in Order priority") }
            return when {
                planner == 0 -> ClientFilePriority.SKIP
                planner >= FinishInOrderPlanner.HIGH -> ClientFilePriority.HIGH
                planner <= FinishInOrderPlanner.LOW -> ClientFilePriority.LOW
                else -> ClientFilePriority.NORMAL
            }
        }

        /** The client's files in the planner's terms (index = client file index). */
        fun asPlannerFile(file: ClientFile) = LocalTransferFile(
            file.index, file.path, file.sizeBytes, doneBytes = file.completedBytes ?: 0L,
            wanted = file.priority != ClientFilePriority.SKIP, priority = toPlanner(file.priority))
    }
}
