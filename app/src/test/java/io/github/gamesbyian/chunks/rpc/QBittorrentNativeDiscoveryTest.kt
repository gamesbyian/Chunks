package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QBittorrentNativeDiscoveryTest {
    private val login = RemoteCredentials("https://box.example/qbit/", "fixture", "test")
    private val plugins = """[{"name":"public","fullName":"Public fixtures","enabled":true},{"name":"off","fullName":"Inactive","enabled":false}]"""
    private val feeds = """{"Public":"https://example.org/feed?access=concealed","Folder":{"New":{"uid":"{44aa1072-9433-4bd1-bae8-734dfabe6376}","url":"https://example.org/new"}}}"""
    private val rules = """{"Review":{"enabled":false,"unknownNativeField":true}}"""
    private fun response(body: String = "", status: Int = 200) = QBittorrentReadOnlyRpc.Response(status, body)
    private val signedIn = QBittorrentReadOnlyRpc.Response(200, "Ok.",
        mapOf("Set-Cookie" to listOf("SID=fixture-session; Path=/; HttpOnly")))

    @Test fun readsOnlyNativePluginFeedAndRuleSettingsOnTheExistingExactMount() = runBlocking {
        val requests = mutableListOf<Pair<String, String>>()
        val client = QBittorrentClient(login) { request ->
            requests += request.method to request.url.rawPath
            assertEquals("box.example", request.url.host)
            when (request.url.rawPath.substringAfter("/api/v2/")) {
                "auth/login" -> signedIn
                "search/plugins" -> response(plugins)
                "rss/items" -> {
                    assertEquals("withData=false", request.url.rawQuery)
                    response(feeds)
                }
                "rss/rules" -> response(rules)
                else -> error("Unexpected request")
            }
        }
        val report = client.nativeDiscovery { true }
        assertEquals(listOf("POST", "GET", "GET", "GET"), requests.map { it.first })
        assertTrue(requests.all { it.second.startsWith("/qbit/api/v2/") })
        assertEquals(listOf("Folder / New", "Public"), report.feeds?.map { it.name })
        assertEquals(listOf(true, false), report.plugins?.map { it.enabled })
        assertEquals(listOf("Review"), report.rules?.map { it.name })
        assertFalse(report.toString().contains("Public"))
        assertEquals(listOf("Folder / uid", "Folder / url"), QBittorrentNativeDiscovery.parseFeeds(
            """{"Folder":{"uid":"https://example.org/feed1","url":"https://example.org/feed2"}}"""
        ).map { it.name })
    }

    @Test fun feedItemTitlesRequireExplicitRequestAndNeverRetainPrivateArticleLinks() = runBlocking {
        val titles = (1..6).map { "Fixture item $it" }
        val articles = titles.joinToString(",") { title ->
            """{"title":"$title","date":"02 Jan 2027","id":"fixture","torrentURL":"https://example.org/private?token=hidden"}"""
        }
        val body = """{"Folder":{"New":{"articles":[$articles],"hasError":false,"isLoading":true,"lastBuildDate":"02 Jan 2027","title":"Fixture","uid":"{44aa1072-9433-4bd1-bae8-734dfabe6376}","url":"https://example.org/private-feed"}}}"""
        val client = QBittorrentClient(login) { request ->
            when (request.url.rawPath.substringAfter("/api/v2/")) {
                "auth/login" -> signedIn
                "search/plugins" -> response(plugins)
                "rss/items" -> {
                    assertEquals("GET", request.method)
                    assertEquals("withData=true", request.url.rawQuery)
                    response(body)
                }
                "rss/rules" -> response(rules)
                else -> error("Unexpected request")
            }
        }
        val feed = requireNotNull(client.nativeDiscovery(includeFeedItems = true) { true }.feeds).single()
        assertEquals("Folder / New", feed.name)
        val items = requireNotNull(feed.items)
        assertEquals(titles.take(5), items.titles)
        assertTrue(items.more)
        assertTrue(items.updating)
        assertFalse(items.error)
        assertFalse(feed.toString().contains("private"))
        assertFalse(items.toString().contains("Fixture item"))
    }

    @Test fun revocationStopsBeforeTheNextSectionAndBadSignInIsAttemptedOnce() = runBlocking {
        var allowed = true
        val requested = mutableListOf<String>()
        val client = QBittorrentClient(login) { request ->
            val path = request.url.rawPath.substringAfter("/api/v2/")
            requested += path
            if (path == "auth/login") signedIn else {
                allowed = false
                response(plugins)
            }
        }
        assertTrue(runCatching { client.nativeDiscovery { allowed } }.exceptionOrNull() is RemoteWriteOwnerFence.OwnerChanged)
        assertEquals(listOf("auth/login", "search/plugins"), requested)
        var attempts = 0
        val denied = QBittorrentClient(login) { attempts++; response("Fails.") }
        assertTrue(runCatching { denied.nativeDiscovery { true } }.isFailure)
        assertEquals(1, attempts)
    }
}
