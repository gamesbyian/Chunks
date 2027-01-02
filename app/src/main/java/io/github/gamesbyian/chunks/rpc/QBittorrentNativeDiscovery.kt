package io.github.gamesbyian.chunks.rpc

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Observed daemon settings. A section is null when its exact API response could not be verified. */
internal data class QBittorrentNativeDiscovery(
    val plugins: List<Switch>?, val feeds: List<Feed>?, val rules: List<Switch>?
) {
    data class Switch(val name: String, val enabled: Boolean)
    data class Feed(val name: String, val items: FeedItems? = null) {
        override fun toString(): String = "qBittorrent feed (<redacted>)"
    }
    data class FeedItems(val titles: List<String>, val more: Boolean, val updating: Boolean, val error: Boolean) {
        override fun toString(): String = "qBittorrent feed items (<redacted>)"
    }
    override fun toString(): String = "qBittorrent native discovery (<redacted>)"

    companion object {
        private const val MAX_ENTRIES = 128
        private const val MAX_ITEMS_PER_FEED = 5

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

        fun parseFeeds(body: String, withItems: Boolean = false): List<Feed> {
            val found = ArrayList<Feed>()
            var entries = 0
            fun read(folder: JSONObject, path: String, depth: Int) {
                require(depth <= 8)
                for (key in folder.keys()) {
                    require(++entries <= MAX_ENTRIES)
                    val label = if (path.isEmpty()) name(key) else "$path / ${name(key)}"
                    val item = folder.get(key)
                    when {
                        item is String -> found += Feed(label)
                        item !is JSONObject -> error("Unexpected native feed entry")
                        withItems && item.opt("url") is String && item.opt("articles") is JSONArray ->
                            found += Feed(label, feedItems(item))
                        isFeed(item) -> found += Feed(label)
                        else -> read(item, label, depth + 1)
                    }
                }
            }
            read(ExactRpcJson.objectBody(body), "", 0)
            return found.sortedBy(Feed::name)
        }

        private fun feedItems(item: JSONObject): FeedItems {
            val articles = item.getJSONArray("articles")
            val titles = (0 until minOf(MAX_ITEMS_PER_FEED, articles.length())).map { index ->
                val title = articles.getJSONObject(index).get("title") as? String ?: error("Expected article title")
                title.filterNot(Char::isISOControl).trim().take(180).ifBlank { error("Missing article title") }
            }
            return FeedItems(titles, articles.length() > MAX_ITEMS_PER_FEED,
                item.opt("isLoading") == true, item.opt("hasError") == true)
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
