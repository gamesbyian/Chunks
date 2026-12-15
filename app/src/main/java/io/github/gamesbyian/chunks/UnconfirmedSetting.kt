package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.SettingEditOutcome

/** Screen-local comparison only. A later read cannot establish who changed a setting. */
internal class UnconfirmedSetting<F : Any> private constructor(
    val field: F, private val previous: Long, private val requested: Long
) {
    fun describe(label: String, display: (Long) -> String, current: Long?): String {
        val comparison = when (current) {
            null -> "Current value unavailable."
            requested -> "Current value matches the request."
            previous -> "Current value matches the previous setting."
            else -> "Current value differs from both."
        }
        return "$label · Previous ${display(previous)} · Requested ${display(requested)}\n" +
            (current?.let { "Current ${display(it)} · " } ?: "") + comparison +
            " The original change remains unconfirmed."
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
