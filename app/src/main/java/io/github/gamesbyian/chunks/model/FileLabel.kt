package io.github.gamesbyian.chunks.model

/** Untrusted display labels may contain either path separator regardless of Android's filesystem. */
internal fun String.fileLabelLeaf(): String = substring(fileLabelLeafStart())

internal fun String.fileLabelExtension(): String {
    val dot = lastIndexOf('.')
    return if (dot >= fileLabelLeafStart()) substring(dot + 1) else ""
}

private fun String.fileLabelLeafStart(): Int = maxOf(lastIndexOf('/'), lastIndexOf('\\')) + 1
