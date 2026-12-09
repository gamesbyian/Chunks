package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.json.JSONObject

/** The device-wide presentation settings allowed in a portable setup. */
internal data class PortableSetupAppearance(
    val showClientColours: Boolean,
    val deviceColour: EnvironmentHue?,
    val transferLayout: UnifiedTransferQuery
) {
    init { require(transferLayout == CombinedViewPreferences.presentationLayout(transferLayout)) }

    fun encode(): JSONObject = JSONObject().put("showClientColours", showClientColours)
        .put("deviceColour", deviceColour?.name ?: JSONObject.NULL)
        .put("transferLayout", CombinedViewPreferences.encode(transferLayout))

    companion object {
        fun decode(value: JSONObject): PortableSetupAppearance? {
            if (value.length() != 3 || !value.has("deviceColour")) return null
            val colours = value.opt("showClientColours") as? Boolean ?: return null
            val hue = if (value.isNull("deviceColour")) null else
                EnvironmentHue.entries.firstOrNull { it.name == value.opt("deviceColour") } ?: return null
            val wire = (value.opt("transferLayout") as? String)?.takeIf { it.length <= 1024 } ?: return null
            val query = CombinedViewPreferences.decode(wire)
            if (CombinedViewPreferences.encode(query) != wire || query != CombinedViewPreferences.presentationLayout(query)) return null
            return PortableSetupAppearance(colours, hue, query)
        }
    }
}

internal class PortableSetupAppearancePort(context: Context) {
    private val colours = EnvironmentColourStore(context)
    private val transfers = CombinedViewPreferences(context)

    fun snapshot(): PortableSetupAppearance {
        val (visible, hue) = colours.setupAppearance()
        return PortableSetupAppearance(visible, hue, checkNotNull(transfers.setupLayout()))
    }

    fun readForReview(): PortableSetupAppearance? = runCatching { snapshot() }.getOrNull()

    data class ApplyResult(val coloursConfirmed: Boolean, val layoutConfirmed: Boolean)

    /** Each domain checks that its reviewed values are current and commits only its own fields. */
    fun apply(expected: PortableSetupAppearance, next: PortableSetupAppearance): ApplyResult {
        val coloursConfirmed = runCatching {
            colours.restoreSetupAppearance(expected.showClientColours, expected.deviceColour, next.showClientColours, next.deviceColour)
        }.getOrDefault(false)
        val layoutConfirmed = runCatching { transfers.restoreSetupLayout(expected.transferLayout, next.transferLayout) }.getOrDefault(false)
        return ApplyResult(coloursConfirmed, layoutConfirmed)
    }
}
