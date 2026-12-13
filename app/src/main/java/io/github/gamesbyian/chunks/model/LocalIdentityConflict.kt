package io.github.gamesbyian.chunks.model

/** Refusal only. A common Local or wire locator cannot establish equality or authorize a command. */
internal fun TorrentIdentity.conflictsWithLocal(other: TorrentIdentity): Boolean {
    val first = legacyLocator()
    val second = other.legacyLocator()
    val v2Prefix = v2?.take(40)
    val otherPrefix = other.v2?.take(40)
    return first == second || first == otherPrefix || second == v2Prefix ||
        v2Prefix != null && v2Prefix == otherPrefix
}
