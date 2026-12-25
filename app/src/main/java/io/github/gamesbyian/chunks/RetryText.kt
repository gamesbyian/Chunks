package io.github.gamesbyian.chunks

/**
 * F02.08: one wording for every automatic retry: how often it failed in a row, why, and when it is tried again at the
 * earliest. Null when nothing failed. [next] is null while nothing is planned.
 */
internal fun retryLine(failures: Int, cause: String?, next: Long?, now: Long = System.currentTimeMillis(),
                       time: (Long) -> String = ::outcomeTime): String? {
    if (failures <= 0) return null
    val count = if (failures == 1) "Failed once" else "Failed $failures times in a row"
    val reason = cause?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }?.let { ": $it." } ?: "."
    return count + reason + when {
        next == null -> ""
        next <= now -> " It is tried again at the next opportunity."
        else -> " Next try no earlier than ${time(next)}."
    }
}
