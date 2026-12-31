package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.l10n.tr

/** Screen-local comparison only. A later read cannot establish who changed a setting. */
internal class UnconfirmedSetting<F : Any> private constructor(
    val field: F, private val previous: Long, private val requested: Long
) {
    fun describe(label: String, display: (Long) -> String, current: Long?): String {
        val comparison = when (current) {
            null -> tr("unconfirmed_setting.current_value_unavailable", "Current value unavailable.")
            requested -> tr("unconfirmed_setting.current_value_matches_the_request", "Current value matches the request.")
            previous -> tr("unconfirmed_setting.current_value_matches_the_previous_setting", "Current value matches the previous setting.")
            else -> tr("unconfirmed_setting.current_value_differs_from_both", "Current value differs from both.")
        }
        return tr("unconfirmed_setting.previous_requested_the_original_change_remains_unconfirm",
            "{label} · Previous {previous} · Requested {requested}\n{current}{comparison} The original change remains unconfirmed.",
            label, display(previous), display(requested), (current?.let { tr("unconfirmed_setting.current", "Current {value} · ", display(it)) } ?: ""), comparison)
    }

    override fun toString() = "Unconfirmed setting"

    companion object {
        fun <F : Any> after(result: SettingEditOutcome<*>?, field: F, previous: Long, requested: Long) =
            when (result) {
                null, is SettingEditOutcome.Pending, is SettingEditOutcome.Uncertain ->
                    UnconfirmedSetting(field, previous, requested)
                else -> null
            }
    }
}
