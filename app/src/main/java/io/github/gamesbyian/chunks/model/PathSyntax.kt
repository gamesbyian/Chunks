package io.github.gamesbyian.chunks.model

/** A Windows drive designator, including drive-relative forms such as C:folder. */
internal fun String.hasWindowsDrivePrefix(): Boolean =
    length >= 2 && this[1] == ':' && (this[0] in 'A'..'Z' || this[0] in 'a'..'z')
