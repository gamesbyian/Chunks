package io.github.gamesbyian.chunks.rpc

import org.json.JSONObject
import java.util.UUID

/** Observed daemon settings. A section is null when its exact API response could not be verified. */
internal data class QBittorrentNativeDiscovery(
    val plugins: List<Switch>?, val feeds: List<String>?, val rules: List<Switch>?
) {
    data class Switch(val name: String, val enabled: Boolean)
    override fun toString(): String = "qBittorrent native discovery (<redacted>)"

    companion object {
        private const val MAX_ENTRIES = 128

        fun parsePlugins(body: String): List<Switch> {
            val rows = ExactRpcJson.arrayBody(body)
            require(rows.length() <= MAX_ENTRIES)
            val ids = HashSet<String>()
            return (0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                val id = name(row.get("name"))
                require(ids.add(id))
                Switch(name(row.get("fullName")), flag(row))
            }
        }

        fun parseFeeds(body: String): List<String> {
            val found = ArrayList<String>()
            var entries = 0
            fun read(folder: JSONObject, path: String, depth: Int) {
                require(depth <= 8)
                for (key in folder.keys()) {
                    require(++entries <= MAX_ENTRIES)
                    val label = if (path.isEmpty()) name(key) else "$path / ${name(key)}"
                    when (val item = folder.get(key)) {
                        is String -> found += label
                        is JSONObject -> if (isFeed(item)) found += label else read(item, label, depth + 1)
                        else -> error("Unexpected native feed entry")
                    }
                }
            }
            read(ExactRpcJson.objectBody(body), "", 0)
            return found.sorted()
        }

        private fun isFeed(item: JSONObject): Boolean {
            // Newer qBittorrent returns feed identity and URL even with withData=false.
            if (item.length() != 2 || item.opt("url") !is String) return false
            val id = item.opt("uid") as? String ?: return false
            if (id.length != 38 || id.first() != '{' || id.last() != '}') return false
            val value = id.substring(1, id.lastIndex)
            return runCatching { UUID.fromString(value).toString().equals(value, ignoreCase = true) }.getOrDefault(false)
        }

        fun parseRules(body: String): List<Switch> {
            val rows = ExactRpcJson.objectBody(body)
            require(rows.length() <= MAX_ENTRIES)
            return rows.keys().asSequence().sorted().map { key ->
                Switch(name(key), flag(rows.getJSONObject(key)))
            }.toList()
        }

        private fun name(value: Any?): String =
            requireNotNull((value as? String)?.trim()?.takeIf { it.length in 1..180 && it.none(Char::isISOControl) })

        private fun flag(row: JSONObject): Boolean = row.get("enabled") as? Boolean ?: error("Expected enabled flag")
    }
}
