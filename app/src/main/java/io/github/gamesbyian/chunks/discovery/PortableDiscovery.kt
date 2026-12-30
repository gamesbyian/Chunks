package io.github.gamesbyian.chunks.discovery

import android.content.Context
import io.github.gamesbyian.chunks.TorrentLinkCheck
import java.net.URI
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * O098: Discover feeds, title filters and saved searches for another device. A feed address is often a credential, so a
 * feed is included only when its address is plainly public. Indexers need an API key and are never included.
 */
internal object PortableDiscovery {
    data class Feed(val name: String, val url: String) {
        val host: String get() = URI(url).host.lowercase()
        override fun toString() = "PortableDiscovery.Feed(private)"
    }

    data class Contents(val feeds: List<Feed>, val filters: List<String>, val searches: List<String>) {
        val empty get() = feeds.isEmpty() && filters.isEmpty() && searches.isEmpty()
        override fun toString() = "PortableDiscovery.Contents(private)"
    }

    /** [left] feeds or indexers have or might have private access; [unreadable] lists could not be opened. */
    data class Saved(val contents: Contents, val left: Int, val unreadable: Int)

    data class Added(val feeds: Int, val filters: Int, val searches: Int, val problem: Boolean)

    /** Query names that only choose what a public feed lists. Any other name keeps the feed out of the file. */
    private val PLAIN_QUERY = setOf("page", "c", "cat", "cats", "category", "f", "filter", "q", "query", "search", "term", "s",
        "sort", "order", "limit", "lang", "language", "format", "type")

    /** A run of ten or more letters and digits that mixes both, or a very long run, could be a passkey. */
    private fun tokenLike(text: String) = Regex("[A-Za-z0-9]+").findAll(text).any { match ->
        val run = match.value
        run.length >= 24 || run.length >= 10 && run.any(Char::isDigit) && run.any(Char::isLetter) ||
            run.length >= 12 && run.all(Char::isDigit)
    }

    fun publicAddress(url: String): Boolean = try {
        val uri = URI(url)
        TorrentLinkCheck.inspect(url) is TorrentLinkCheck.Fetchable && url == url.trim() && uri.rawUserInfo == null && uri.rawFragment == null &&
            !tokenLike(uri.host) && !tokenLike(URLDecoder.decode(uri.rawPath.orEmpty(), "UTF-8")) &&
            (uri.rawQuery ?: "").split('&', ';').filter { it.isNotEmpty() }.all { pair ->
                val name = pair.substringBefore('=').lowercase()
                name in PLAIN_QUERY && !tokenLike(URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8"))
            }
    } catch (_: Exception) { false }

    fun portable(feed: FeedSubscription) = feed.kind == FeedSubscription.Kind.FEED && !feed.requiresSignIn && feed.signIn == null &&
        feed.apiKey == null && publicAddress(feed.url)

    fun read(context: Context, feeds: FeedSubscriptionStore = DiscoveryRuntime.sources(context),
             filters: DiscoverySavedFilterStore = DiscoveryRuntime.filters(context),
             searches: DiscoverySavedFilterStore = DiscoveryRuntime.searches(context)): Saved {
        val (all, feedsIntact) = feeds.savedSubscriptions()
        val (filterWords, filtersIntact) = filters.savedWords()
        val (searchWords, searchesIntact) = searches.savedWords()
        val kept = all.filter(::portable).map { Feed(it.label.trim(), it.url) }
        return Saved(Contents(kept, filterWords, searchWords), all.size - kept.size,
            listOf(feedsIntact, filtersIntact, searchesIntact).count { !it })
    }

    fun encode(contents: Contents): JSONObject? = if (contents.empty) null else JSONObject().apply {
        if (contents.feeds.isNotEmpty()) put("feeds", JSONArray().also { rows ->
            contents.feeds.forEach { rows.put(JSONObject().put("name", it.name).put("address", it.url)) }
        })
        if (contents.filters.isNotEmpty()) put("filters", JSONArray(contents.filters))
        if (contents.searches.isNotEmpty()) put("searches", JSONArray(contents.searches))
    }

    /** Throws for anything this format never writes, including an address that could hold a passkey. */
    fun decode(part: JSONObject): Contents {
        val names = part.keys().asSequence().toSet()
        require(names.isNotEmpty() && setOf("feeds", "filters", "searches").containsAll(names))
        fun words(name: String): List<String> = part.optJSONArray(name).let { rows ->
            require(rows != null || name !in names)
            if (rows == null) return emptyList()
            require(rows.length() <= DiscoverySavedFilterStore.MAX)
            List(rows.length()) { at -> (rows.get(at) as String).also { require(DiscoverySavedFilterStore.normalize(it) == it) } }
                .also { require(it.distinct().size == it.size) }
        }
        val feeds = if ("feeds" !in names) emptyList() else part.getJSONArray("feeds").let { rows ->
            require(rows.length() in 1..FeedSubscriptionStore.MAX)
            List(rows.length()) { at ->
                val row = rows.getJSONObject(at)
                require(row.keys().asSequence().toSet() == setOf("name", "address"))
                val name = row.get("name") as String
                require(name.length in 1..80 && name.none { it.isISOControl() } && name == name.trim())
                Feed(name, (row.get("address") as String).also { require(publicAddress(it)) })
            }.also { all -> require(all.map { it.url }.distinct().size == all.size) }
        }
        return Contents(feeds, words("filters"), words("searches")).also { require(!it.empty) }
    }

    /** Adds only what is not saved yet. A list that cannot be opened or saved is left exactly as it is. */
    fun add(context: Context, contents: Contents, feeds: FeedSubscriptionStore = DiscoveryRuntime.sources(context),
            filters: DiscoverySavedFilterStore = DiscoveryRuntime.filters(context),
            searches: DiscoverySavedFilterStore = DiscoveryRuntime.searches(context)): Added {
        var problem = false
        var added = 0
        val saved = feeds.list().map { it.url }.toSet()
        val fresh = contents.feeds.filter { it.url !in saved }
        if (fresh.isNotEmpty() && !feeds.intact()) problem = true
        else for (feed in fresh) {
            if (feeds.add(feed.name, feed.url) is FeedSubscriptionStore.Saved.Persisted) added++ else { problem = true; break }
        }
        fun words(store: DiscoverySavedFilterStore, rows: List<String>): Int {
            if (rows.isEmpty()) return 0
            val saved = store.addAll(rows)
            if (saved == null || saved.left > 0) problem = true
            return saved?.added ?: 0
        }
        return Added(added, words(filters, contents.filters), words(searches, contents.searches), problem)
    }
}
