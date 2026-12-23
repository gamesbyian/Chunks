package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.FinishInOrderPlanner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.rpc.RemoteAddFileSkips

/**
 * A Finish in Order arrangement reviewed on the Add form, for every client. The form keeps it as [encoded] text
 * (mode and native file indexes) and it binds to the registered job only when index, path and size all match.
 */
internal data class AddFinishOrder(val mode: FinishInOrderPlanner.Mode, val files: List<DeclaredAddFile>) {
    /** Null when the job's files are not the reviewed ones: then no order is guessed. */
    fun policy(observed: List<LocalTransferFile>): FinishInOrderPlanner.Policy? {
        val byIndex = observed.associateBy { it.index }
        if (byIndex.size != observed.size) return null
        for (reviewed in files) {
            val row = byIndex[reviewed.index] ?: return null
            if (row.sizeBytes != reviewed.sizeBytes ||
                row.path != reviewed.path && row.path != RemoteAddFileSkips.withinRoot(reviewed.path)) return null
        }
        return FinishInOrderPlanner.policyFor(mode, observed, files.map { it.index })
    }

    companion object {
        fun encoded(mode: FinishInOrderPlanner.Mode, order: List<Int>) = mode.name + ":" + order.joinToString(",")

        /** Null when nothing was arranged, or the arrangement no longer fits the files that will download. */
        fun decode(text: String?, layout: List<DeclaredAddFile>?, skipped: Set<Int> = emptySet()): AddFinishOrder? {
            if (text == null || layout == null) return null
            val mode = FinishInOrderPlanner.Mode.entries.firstOrNull { it.name == text.substringBefore(':') } ?: return null
            val order = text.substringAfter(':').split(',').map { it.toIntOrNull() ?: return null }
            if (order.size !in 2..FinishInOrderPlanner.MAX_FILES || order.distinct().size != order.size) return null
            val byIndex = layout.associateBy { it.index }
            return AddFinishOrder(mode, order.map { index ->
                byIndex[index]?.takeIf { index !in skipped } ?: return null
            })
        }

        /** The order the form showed, frozen for the job: the arrangement, or else the order detected in [layout]. */
        fun shown(text: String?, layout: List<DeclaredAddFile>?, skipped: Set<Int> = emptySet()): AddFinishOrder? {
            decode(text, layout, skipped)?.let { return it }
            val found = layout?.let { FinishInOrderPlanner.suggest(reviewFiles(it, skipped)) } ?: return null
            val byIndex = layout.associateBy { it.index }
            return AddFinishOrder(FinishInOrderPlanner.Mode.BALANCED, found.order.map(byIndex::getValue))
        }

        fun reviewFiles(layout: List<DeclaredAddFile>, skipped: Set<Int>) = layout.map {
            LocalTransferFile(it.index, RemoteAddFileSkips.withinRoot(it.path), it.sizeBytes, 0L, it.index !in skipped)
        }

        private fun padding(file: LocalTransferFile) = file.path.split('/').dropLast(1).any { it == ".pad" }

        /** The arrangement if there is one, otherwise the detected order; a refusal says why there is neither. */
        fun plan(files: List<LocalTransferFile>, reviewed: AddFinishOrder?): Plan {
            if (reviewed != null) return reviewed.policy(files)?.let { Plan(it, null) }
                ?: Plan(null, "Finish in Order was not set up: the files differ from the ones reviewed before adding.")
            val found = FinishInOrderPlanner.suggest(files.filterNot(::padding)) ?: return Plan(null, NO_ORDER)
            return Plan(FinishInOrderPlanner.policyFor(FinishInOrderPlanner.Mode.BALANCED, files, found.order), null)
        }

        const val NO_ORDER = "Finish in Order was not set up: no episode or numbered order was found. " +
            "You can arrange one from the transfer's files."
    }

    data class Plan(val policy: FinishInOrderPlanner.Policy?, val refusal: String?)
}

/** Shows which order a ticked Finish in Order will use and lets the person arrange another before adding. */
@Composable
internal fun AddFinishOrderChoice(
    layout: List<DeclaredAddFile>, skipped: Set<Int>, arranged: String?, enabled: Boolean,
    twoBands: Boolean, sequentialSupported: Boolean = false, onArranged: (String?) -> Unit
) {
    var reviewing by remember(layout) { mutableStateOf(false) }
    val files = remember(layout, skipped) { AddFinishOrder.reviewFiles(layout, skipped) }
    val found = remember(files) { FinishInOrderPlanner.suggest(files) }
    val chosen = remember(arranged, layout, skipped) { AddFinishOrder.decode(arranged, layout, skipped) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val first = chosen?.files?.first()?.let { RemoteAddFileSkips.withinRoot(it.path) }
            ?: found?.order?.firstOrNull()?.let { index -> files.first { it.index == index }.path }
        Text(when {
            chosen != null -> "Your order: ${chosen.files.size} files, starting with $first."
            found != null -> "Detected order: ${found.order.size} files, starting with $first."
            else -> "No episode or numbered order was found. Arrange one, or Finish in Order will not be set up."
        }, style = MaterialTheme.typography.bodySmall)
        if (reviewing) FinishInOrderReview(files,
            chosen?.files?.map { it.index } ?: found?.order ?: files.filter { it.wanted && it.sizeBytes > 0 }
                .sortedWith { a, b -> FinishInOrderPlanner.naturalCompare(a.path, b.path) }.map { it.index },
            if (chosen == null) found?.source else null, busy = !enabled,
            onConfirm = { mode, order ->
                reviewing = false
                onArranged(AddFinishOrder.encoded(mode, order))
            },
            onCancel = { reviewing = false },
            initialMode = chosen?.mode ?: FinishInOrderPlanner.Mode.BALANCED,
            confirmLabel = "Use this order", sequentialSupported = sequentialSupported, twoBands = twoBands)
        else {
            OutlinedButton(onClick = { reviewing = true }, enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Arrange the order…") }
            if (chosen != null) OutlinedButton(onClick = { onArranged(null) }, enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (found != null) "Use the detected order" else "Clear this order")
            }
        }
    }
}
