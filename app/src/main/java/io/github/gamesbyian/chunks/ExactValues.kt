package io.github.gamesbyian.chunks

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import java.time.Instant
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O195: text that shows a rounded size, rate, ratio or time carries the exact values behind it.
 * [SelectTextAction] lists them beside the text, each labelled and copyable on its own.
 * They are the values already on screen: nothing is read or computed again to copy them.
 */
internal val ExactValues = SemanticsPropertyKey<List<ExactValue>>("ChunksExactValues")
private var SemanticsPropertyReceiver.exactValues by ExactValues

/** [value] alone is what is copied; the label and unit say what it is. */
internal data class ExactValue(val label: String, val value: String, val unit: String = "") {
    override fun toString() = "$label: $value" + if (unit.isEmpty()) "" else " $unit"
}

internal class ExactValueList {
    val lines = ArrayList<ExactValue>()
    /** Under 1 KiB the shown text is already exact. */
    fun bytes(label: String, value: Long?) { if (value != null && value >= 1024) lines += ExactValue(label, "$value", "bytes") }
    fun rate(label: String, value: Long?) { if (value != null && value >= 1024) lines += ExactValue(label, "$value", tr("exact_values.bytes_per_second",
        "bytes per second")) }
    fun time(label: String, epochMillis: Long?) { if (epochMillis != null) lines += ExactValue(label, Instant.ofEpochMilli(epochMillis).toString()) }
    fun ratio(label: String, thousandths: Long?) { if (thousandths != null && thousandths >= 0) lines += ExactValue(label,
        java.math.BigDecimal.valueOf(thousandths, 3).toPlainString()) }
    fun percent(label: String, ppm: Int?) { if (ppm != null && ppm % 10_000 != 0) lines += ExactValue(label,
        java.math.BigDecimal.valueOf(ppm.toLong(), 4).stripTrailingZeros().toPlainString() + "%") }
}

internal fun Modifier.exactValues(build: ExactValueList.() -> Unit): Modifier = semantics {
    val lines = ExactValueList().apply(build).lines
    if (lines.isNotEmpty()) exactValues = lines
}
