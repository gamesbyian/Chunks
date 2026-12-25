package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.routing.RoutingCondition

/** Values entered as rule settings. Observed torrent names, paths and tracker URLs are never saved. */
internal enum class SmartRoutingConditionInput(val label: String) {
    DISPLAY_NAME("Exact Add display name"), NAME_CONTAINS("Name contains"), FILE_EXTENSION("File extension"), FOLDER("Folder name"),
    TRACKER_HOST("Tracker hostname"), MIN_SIZE("Minimum size in bytes"), MAX_SIZE("Maximum size in bytes"),
    EVERY_EXTENSION("Every file has extension"), FILE_COUNT("Exact file count excluding padding (1–2000)"),
    NAME_EXCLUDES("Name does not contain"), PRIVATE_TORRENT("Private torrent"),
    NAME_ANY("Name contains any of"), EXTENSION_ANY("File extension is any of"), TRACKER_ANY("Tracker hostname is any of"),
    MIN_FILES("At least this many files"), MAX_FILES("At most this many files");

    /** These take several values, separated by commas. */
    val takesSeveral get() = this == NAME_ANY || this == EXTENSION_ANY || this == TRACKER_ANY

    fun parse(input: String): RoutingCondition? {
        val value = input.trim().takeIf { it.isNotEmpty() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
        return try {
            when (this) {
                EVERY_EXTENSION -> RoutingCondition.EveryExtension(value)
                NAME_ANY -> anyOf(value) { RoutingCondition.NameContains(it.lowercase(java.util.Locale.ROOT)) }
                EXTENSION_ANY -> anyOf(value) { RoutingCondition.Extension(it.removePrefix(".").lowercase(java.util.Locale.ROOT)) }
                TRACKER_ANY -> anyOf(value) { RoutingCondition.TrackerHost(it.lowercase(java.util.Locale.ROOT)) }
                MIN_FILES -> value.toIntOrNull()?.let { RoutingCondition.MinimumFiles(it) }
                MAX_FILES -> value.toIntOrNull()?.let { RoutingCondition.MaximumFiles(it) }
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

    private fun anyOf(value: String, one: (String) -> RoutingCondition) =
        RoutingCondition.AnyOf(value.split(',').map(String::trim).filter(String::isNotEmpty).map(one).distinct())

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
            is RoutingCondition.MinimumFiles -> MIN_FILES to condition.value.toString()
            is RoutingCondition.MaximumFiles -> MAX_FILES to condition.value.toString()
            is RoutingCondition.AnyOf -> condition.options.map { from(it) ?: return null }.let { options ->
                when (options.first().first) {
                    NAME_CONTAINS -> NAME_ANY
                    FILE_EXTENSION -> EXTENSION_ANY
                    TRACKER_HOST -> TRACKER_ANY
                    else -> return null
                } to options.joinToString(", ") { it.second }
            }
            is RoutingCondition.Kind -> null
        }
    }
}
