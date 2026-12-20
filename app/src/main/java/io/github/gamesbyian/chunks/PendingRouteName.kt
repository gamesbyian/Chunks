package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration

/** Local history only. Never an engine argument or an assertion about destination files. */
internal data class PendingRouteName(val index: Int, val original: String, val desired: String) {
    init {
        require(index in 0..511 && original != desired)
        for (leaf in listOf(original, desired)) {
            require(leaf.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9 ._()\\[\\]-]{0,159}")) &&
                !leaf.endsWith('.') && !leaf.endsWith(' '))
        }
    }
    override fun toString() = "Private pending name"
    fun encode() = "$index:$original:$desired"

    companion object {
        fun decode(value: String): PendingRouteName {
            val parts = value.split(':')
            require(parts.size == 3)
            return PendingRouteName(parts.first().toInt(), parts[1], parts[2])
        }

        fun capture(engine: LocalTorrentEngine, hash: String, registration: LocalJobRegistration,
                    current: () -> Boolean): List<PendingRouteName> = synchronized(engine) {
            if (!current()) return@synchronized emptyList()
            val owner = LocalFolderOwner(TorrentIdentity(hash, null), registration.token, registration.place)
            val names = engine.originalNamesForRename(owner)
            if (names.size !in 1..32) return@synchronized emptyList()
            val rows = engine.readFilePriorities(hash, 256) ?: return@synchronized emptyList()
            val result = names.map { (index, original) ->
                val row = rows.single { it.index == index && it.registration == owner }
                PendingRouteName(index, original, row.path.substringAfterLast('/'))
            }
            if (current()) result else emptyList()
        }
    }
}
