package io.github.gamesbyian.chunks.rpc

import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O070 qBittorrent wire: only keys the daemon reports, -1 is automatic, MiB in and out, one key per write. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiskCacheWireTest {
    private class Wire(var preferences: JSONObject) : QBittorrentReadOnlyRpc.Wire {
        val writes = ArrayList<String>()
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            val text = when (path) {
                "auth/login" -> return QBittorrentReadOnlyRpc.Response(200, "Ok.",
                    mapOf("Set-Cookie" to listOf("SID=fictional-session-000123")))
                "app/preferences" -> preferences.toString()
                "app/setPreferences" -> {
                    writes += URLDecoder.decode(request.body?.toString(Charsets.UTF_8).orEmpty(), "UTF-8"); ""
                }
                else -> error("Unexpected qBittorrent RPC $path")
            }
            return QBittorrentReadOnlyRpc.Response(200, text)
        }
    }

    private fun client(wire: Wire) = QBittorrentClient(RemoteCredentials("http://127.0.0.1/", "fixture", "disposable"), wire)

    @Test fun libtorrent12KeysReadAsReportedWithAutomaticCache(): Unit = runBlocking {
        val wire = Wire(JSONObject().put("disk_cache", -1).put("disk_cache_ttl", 60).put("async_io_threads", 10)
            .put("file_pool_size", 100).put("listen_port", 1))
        val disk = requireNotNull(client(wire).nativeDiskCache())
        assertEquals(mapOf(DiskCacheField.CACHE_SIZE to NativeDiskCache.AUTO, DiskCacheField.CACHE_EXPIRY to 60L,
            DiskCacheField.ASYNC_IO_THREADS to 10L, DiskCacheField.FILE_POOL to 100L), disk.values)
        assertEquals(true, disk.autoCacheExpressible)
    }

    @Test fun libtorrent2KeysConvertMiBAndAbsentKeysStayAbsent(): Unit = runBlocking {
        val wire = Wire(JSONObject().put("memory_working_set_limit", 512).put("hashing_threads", 2))
        val disk = requireNotNull(client(wire).nativeDiskCache())
        assertEquals(mapOf(DiskCacheField.MEMORY_LIMIT to 512 * 1024L, DiskCacheField.HASHING_THREADS to 2L), disk.values)
        assertNull("no disk keys reported", client(Wire(JSONObject().put("listen_port", 1))).nativeDiskCache())
        assertNull("not an exact integer", client(Wire(JSONObject().put("file_pool_size", 1.5))).nativeDiskCache())
        assertNull("negative", client(Wire(JSONObject().put("file_pool_size", -3))).nativeDiskCache())
    }

    @Test fun eachWriteSendsOnlyThatKeyInNativeUnits(): Unit = runBlocking {
        val wire = Wire(JSONObject().put("disk_cache", 64).put("memory_working_set_limit", 512))
        val c = client(wire)
        val disk = requireNotNull(c.nativeDiskCache())
        c.setNativeDiskCache(disk, DiskCacheField.MEMORY_LIMIT, DiskCacheTarget.Value(1024 * 1024L))
        c.setNativeDiskCache(disk, DiskCacheField.CACHE_SIZE, DiskCacheTarget.Auto)
        assertEquals(listOf("json={\"memory_working_set_limit\":1024}", "json={\"disk_cache\":-1}"), wire.writes)
    }
}
