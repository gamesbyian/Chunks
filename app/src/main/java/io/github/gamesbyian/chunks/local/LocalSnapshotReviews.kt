package io.github.gamesbyian.chunks.local

import kotlin.coroutines.CoroutineContext
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import io.github.gamesbyian.chunks.LocalMutationFence
import io.github.gamesbyian.chunks.PendingLocalAdd
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchRecoveryDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotBatchStoppedRestoreDraft
import io.github.gamesbyian.chunks.snapshots.LocalSnapshotStoppedRestoreDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The stopped-restore reviews a verified snapshot can put on the Add pane. Preparing one only reads: no
 * journal is written and nothing is added. A draft is published only if the inventory it was compared
 * with is still the current one, and it replaces any other review or pending torrent.
 */
internal class LocalSnapshotReviews(
    private val actions: LocalActionState,
    private val source: LocalSourceRead,
    private val pending: MutableState<PendingLocalAdd?>,
    private val io: CoroutineContext = Dispatchers.IO
) {
    var restore by mutableStateOf<LocalSnapshotStoppedRestoreDraft?>(null)
        private set
    var batch by mutableStateOf<LocalSnapshotBatchStoppedRestoreDraft?>(null)
        private set
    var batchRecovery by mutableStateOf<LocalSnapshotBatchRecoveryDraft?>(null)
        private set
    private var revision = 0

    fun clear() {
        restore = null
        batch = null
        batchRecovery = null
    }

    fun clearRestore() { restore = null }
    fun clearBatch() { batch = null }
    fun clearBatchRecovery() { batchRecovery = null }

    fun showRestore(draft: LocalSnapshotStoppedRestoreDraft) { clear(); restore = draft }
    fun showBatch(draft: LocalSnapshotBatchStoppedRestoreDraft) { clear(); batch = draft }
    fun showBatchRecovery(draft: LocalSnapshotBatchRecoveryDraft) { clear(); batchRecovery = draft }

    /**
     * Builds a draft off the UI thread, then [publish]es it if the inventory is still [generation] and no
     * newer review was asked for. [reveal] brings the published review into view.
     */
    fun <D> prepare(
        scope: CoroutineScope,
        generation: Long,
        publish: (D) -> Unit,
        published: () -> String,
        changed: () -> String,
        failed: () -> String,
        reveal: suspend () -> Unit,
        /** Last, so a call can give it as its trailing block. */
        build: () -> D
    ) {
        val request = ++revision
        scope.launch {
            val read = source.begin()
            try {
                snapshotFlow { actions.busy }.first { !it }
                val draft = withContext(io) { build() }
                if (!source.current(read)) return@launch
                if (request == revision && LocalMutationFence.revision.snapshot() == generation &&
                    !LocalMutationFence.revision.blocksMutations()) {
                    publish(draft)
                    pending.value = null
                    actions.message = published()
                    reveal()
                } else actions.noteProblem(changed())
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (source.current(read)) actions.noteProblem(failed())
            } finally {
                source.finished(read)
            }
        }
    }
}
