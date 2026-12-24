package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.routing.RoutingCondition

/** Values entered as rule settings. Observed torrent names, paths and tracker URLs are never saved. */
internal enum class SmartRoutingConditionInput(val label: String) {
    DISPLAY_NAME("Exact Add display name"), NAME_CONTAINS("Name contains"), FILE_EXTENSION("File extension"), FOLDER("Folder name"),
    TRACKER_HOST("Tracker hostname"), MIN_SIZE("Minimum size in bytes"), MAX_SIZE("Maximum size in bytes"),
    EVERY_EXTENSION("Every file has extension"), FILE_COUNT("Exact file count excluding padding (1–2000)"),
    NAME_EXCLUDES("Name does not contain"), PRIVATE_TORRENT("Private torrent");

    fun parse(input: String): RoutingCondition? {
        val value = input.trim().takeIf { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
        return try {
            when (this) {
                EVERY_EXTENSION -> RoutingCondition.EveryExtension(value)
                FILE_COUNT -> value.toIntOrNull()?.let { RoutingCondition.FileCount(it) }
                NAME_EXCLUDES -> RoutingCondition.NameExcludes(value)
                PRIVATE_TORRENT -> when (value) {
                    "yes" -> RoutingCondition.PrivateTorrent(true)
                    "no" -> RoutingCondition.PrivateTorrent(false)
                    else -> null
                }
                DISPLAY_NAME -> RoutingCondition.DisplayName(value)
                NAME_CONTAINS -> RoutingCondition.NameContains(value)
                FILE_EXTENSION -> RoutingCondition.Extension(value)
                FOLDER -> RoutingCondition.Folder(value)
                TRACKER_HOST -> RoutingCondition.TrackerHost(value)
                MIN_SIZE -> value.toLongOrNull()?.let { RoutingCondition.MinimumBytes(it) }
                MAX_SIZE -> value.toLongOrNull()?.let { RoutingCondition.MaximumBytes(it) }
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        fun from(condition: RoutingCondition): Pair<SmartRoutingConditionInput, String>? = when (condition) {
            is RoutingCondition.EveryExtension -> EVERY_EXTENSION to condition.value
            is RoutingCondition.FileCount -> FILE_COUNT to condition.value.toString()
            is RoutingCondition.NameExcludes -> NAME_EXCLUDES to condition.value
            is RoutingCondition.PrivateTorrent -> PRIVATE_TORRENT to if (condition.value) "yes" else "no"
            is RoutingCondition.DisplayName -> DISPLAY_NAME to condition.value
            is RoutingCondition.NameContains -> NAME_CONTAINS to condition.value
            is RoutingCondition.Extension -> FILE_EXTENSION to condition.value
            is RoutingCondition.Folder -> FOLDER to condition.value
            is RoutingCondition.TrackerHost -> TRACKER_HOST to condition.value
            is RoutingCondition.MinimumBytes -> MIN_SIZE to condition.value.toString()
            is RoutingCondition.MaximumBytes -> MAX_SIZE to condition.value.toString()
            is RoutingCondition.Kind -> null
        }
    }
}
