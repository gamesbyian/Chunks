package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.tr

/**
 * F02.08: one wording for every automatic retry: how often it failed in a row, why, and when it is tried again at the
 * earliest. Null when nothing failed. [next] is null while nothing is planned.
 */
internal fun retryLine(failures: Int, cause: String?, next: Long?, now: Long = System.currentTimeMillis(),
                       time: (Long) -> String = ::outcomeTime): String? {
    if (failures <= 0) return null
    val count = if (failures == 1) tr("retry_text.failed_once", "Failed once") else tr("retry_text.failed_times_in_a_row", "Failed {failures} times in a row", failures)
    val reason = cause?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }?.let { ": $it." } ?: "."
    return count + reason + when {
        next == null -> ""
        next <= now -> tr("retry_text.it_is_tried_again_at_the_next", " It is tried again at the next opportunity.")
        else -> tr("retry_text.next_try_no_earlier_than", " Next try no earlier than {time}.", time(next))
    }
}
