package io.github.gamesbyian.chunks.model

/** The Unicode directional embeddings, overrides and isolates and their terminators. */
internal fun Char.isBidiFormattingControl(): Boolean = this in '\u202A'..'\u202E' || this in '\u2066'..'\u2069'

/** The same controls, plus Unicode line and paragraph separators for single-line evidence. */
internal fun Char.isBidiFormattingOrLineSeparator(): Boolean = isBidiFormattingControl() || this == '\u2028' || this == '\u2029'
