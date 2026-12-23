package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/** Folder listing for the Add destination: exact direct children only, and only where the client offers it. */
class ClientFolderListingTest {
    private val endpoint = "https://example.invalid/"

    @Test fun onlyExactDirectChildrenAreKept() {
        assertEquals(listOf("/srv/a b", "/srv/c"), childFolders("/srv/", listOf(
            "/srv/c/", "/srv/a b", "/srv/c", "/srv", "/srv/c/deeper", "/other/x", "/srv/..", "/srv/bad\nname", null)))
        assertEquals(listOf("/srv"), childFolders("/", listOf("/srv", "/", "relative")))
    }

    private fun qbittorrent(api: String, paths: MutableList<String>) = QBittorrentClient(
        RemoteCredentials(endpoint, "alice", "test"), QBittorrentReadOnlyRpc.Wire { call ->
            fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
            paths += call.url.toString().substringAfter("/api/v2/")
            assertEquals(if (paths.last() == "auth/login") "POST" else "GET", call.method)
            when (call.url.path.substringAfter("/api/v2/")) {
                "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                    mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                "app/version" -> ok("v5.1.0")
                "app/webapiVersion" -> ok(api)
                "app/defaultSavePath" -> ok("/srv")
                "app/getDirectoryContent" -> ok("""["/srv/media files/tv","/srv/media files/a+b","/etc/other"]""")
                else -> error("unexpected ${call.url.path}")
            }
        })

    @Test fun qBittorrentListsOneExactFolderFromVersionFive() = runBlocking {
        val calls = mutableListOf<String>()
        val client = qbittorrent("2.11.4", calls)
        assertTrue(client.session().browsesDirectories)
        assertEquals(listOf("/srv/media files/a+b", "/srv/media files/tv"),
            client.childDirectories("/srv/media files/"))
        assertEquals("app/getDirectoryContent?mode=dirs&dirPath=%2Fsrv%2Fmedia%20files", calls.last())
        assertFalse(qbittorrent("2.9.3", mutableListOf()).session().browsesDirectories)
    }

    @Test fun qBittorrentRefusesADefaultFolderChangeThatWouldTouchAutomaticTransfers() = runBlocking {
        var writes = 0
        fun client(automatic: Boolean) = QBittorrentClient(RemoteCredentials(endpoint, "alice", "test"),
            QBittorrentReadOnlyRpc.Wire { call ->
                fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
                when (call.url.path.substringAfter("/api/v2/")) {
                    "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.",
                        mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                    "torrents/info" -> ok("""[{"auto_tmm":false},{"auto_tmm":$automatic}]""")
                    "app/setPreferences" -> { writes++; ok("") }
                    else -> error("unexpected ${call.url.path}")
                }
            })
        val reviewed = NativeDownloads("/srv", null, false, false, false)
        assertThrows(ClientRefusedException::class.java) {
            runBlocking { client(automatic = true).setNativeDefaultDirectory(reviewed, "/srv/new") }
        }
        assertEquals(0, writes)
        client(automatic = false).setNativeDefaultDirectory(reviewed, "/srv/new")
        assertEquals(1, writes)
    }

    private fun deluge(methods: String, sent: MutableList<String>) = DelugeClient(
        RemoteCredentials("https://seedbox.example/account/deluge/json", "", "fixture"), "host-01", DelugeReadOnlyRpc.Wire { request ->
            val call = JSONObject(request.body.decodeToString())
            val id = call.getInt("id")
            fun result(value: String) = DelugeReadOnlyRpc.Response(200, """{"id":$id,"error":null,"result":$value}""")
            when (val method = call.getString("method")) {
                "auth.login" -> DelugeReadOnlyRpc.Response(200, """{"id":$id,"error":null,"result":true}""",
                    mapOf("Set-Cookie" to listOf("_session_id=serverSessionIdentifier1234567890; Path=/json; HttpOnly")))
                "web.get_hosts" -> result("""[["host-01","127.0.0.1",58846,"fixture"]]""")
                "web.get_host_status" -> result("""["host-01","Connected","2.1"]""")
                "web.connected" -> result("true")
                "daemon.get_method_list" -> result(methods)
                "core.get_config_value" -> result("\"/srv\"")
                "core.get_completion_paths" -> {
                    sent += call.getJSONArray("params").getJSONObject(0).getString("completion_text")
                    result("""{"completion_text":"/srv/","show_hidden_files":false,"paths":["/srv/tv/","/srv/films/"]}""")
                }
                else -> error("unexpected $method")
            }
        })

    @Test fun delugeAsksForTheFoldersSubfoldersAndRefusesWithoutTheMethod() = runBlocking {
        val sent = mutableListOf<String>()
        val client = deluge("""["core.get_completion_paths"]""", sent)
        assertTrue(client.session().browsesDirectories)
        assertEquals(listOf("/srv/films", "/srv/tv"), client.childDirectories("/srv"))
        assertEquals(listOf("/srv/"), sent)
        val without = deluge("""["core.get_torrents_status"]""", mutableListOf())
        assertFalse(without.session().browsesDirectories)
        assertThrows(ClientRefusedException::class.java) { runBlocking { without.childDirectories("/srv") } }
        Unit
    }
}
