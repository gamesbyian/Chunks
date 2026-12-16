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
        var engine = "1.2.19.0"
        val writes = ArrayList<String>()
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            val text = when (path) {
                "auth/login" -> return QBittorrentReadOnlyRpc.Response(200, "Ok.",
                    mapOf("Set-Cookie" to listOf("SID=fictional-session-000123")))
                "app/buildInfo" -> JSONObject().put("libtorrent", engine).toString()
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

    @Test fun checkingMemoryAndQueueUseDifferentWireUnitsWithoutRounding(): Unit = runBlocking {
        val wire = Wire(JSONObject().put("checking_memory_use", 32).put("disk_queue_size", 1048576))
        val c = client(wire)
        val disk = requireNotNull(c.nativeDiskCache())
        val memory = DiskCacheField.CHECKING_MEMORY
        val queue = DiskCacheField.DISK_QUEUE
        assertEquals(32768L, disk.values[memory])
        assertEquals(1024L, disk.values[queue])
        for ((field, value) in listOf(memory to 1536L, queue to 0L, queue to Long.MAX_VALUE)) {
            val refused = runCatching { c.setNativeDiskCache(disk, field, DiskCacheTarget.Value(value)) }
            assertEquals(true, refused.exceptionOrNull() is ClientRefusedException)
        }
        c.setNativeDiskCache(disk, memory, DiskCacheTarget.Value(48 * 1024L))
        c.setNativeDiskCache(disk, queue, DiskCacheTarget.Value(1536))
        assertEquals(listOf("json={\"checking_memory_use\":48}", "json={\"disk_queue_size\":1572864}"), wire.writes)
        wire.preferences.put("disk_queue_size", 1025)
        val odd = requireNotNull(c.nativeDiskCache())
        assertNull(odd.values[queue])
        assertEquals(32768L, odd.values[memory])
    }

    @Test fun engineGatesEchoedSettingsAndDriftPreventsDispatch(): Unit = runBlocking {
        val wire = Wire(JSONObject().put("disk_cache", -1).put("disk_cache_ttl", 60)
            .put("hashing_threads", 1).put("checking_memory_use", 32))
        val client = client(wire)
        val editor = ClientDiskCacheEditor(client, 1, 0)
        val hashing = DiskCacheField.HASHING_THREADS
        val cache = DiskCacheField.CACHE_SIZE
        val legacy = requireNotNull(client.nativeDiskCache())
        assertEquals(true, ClientDiskCacheEditor.editable(legacy, cache))
        assertEquals(false, ClientDiskCacheEditor.editable(legacy, hashing))
        wire.engine = "2.0.11.0"
        val modern = requireNotNull(client.nativeDiskCache())
        assertEquals(true, ClientDiskCacheEditor.editable(modern, hashing))
        assertEquals(false, ClientDiskCacheEditor.editable(modern, DiskCacheField.CACHE_EXPIRY))
        val size = DiskCacheTarget.Value(65536)
        assertEquals(true, editor.apply(legacy, cache, size) is SettingEditOutcome.ChangedSinceReview)
        assertEquals(true, editor.apply(modern, cache, size) is SettingEditOutcome.Refused)
        for (version in listOf("2", "2.0.11x", "3.0.0", "")) {
            wire.engine = version
            val unknown = requireNotNull(client.nativeDiskCache())
            assertEquals(false, ClientDiskCacheEditor.editable(unknown, hashing))
            assertEquals(false, ClientDiskCacheEditor.editable(unknown, cache))
            assertEquals(true, ClientDiskCacheEditor.editable(unknown, DiskCacheField.CHECKING_MEMORY))
        }
        assertEquals(0, wire.writes.size)
    }

    @Test fun eachWriteSendsOnlyThatKeyInNativeUnits(): Unit = runBlocking {
        val wire = Wire(JSONObject().put("disk_cache", 64).put("memory_working_set_limit", 512))
        val c = client(wire)
        val disk = requireNotNull(c.nativeDiskCache())
        assertEquals(false, ClientDiskCacheEditor.editable(disk, DiskCacheField.MEMORY_LIMIT))
        wire.preferences.remove("disk_cache")
        wire.engine = "2.0.11.0"
        val modern = requireNotNull(c.nativeDiskCache())
        c.setNativeDiskCache(modern, DiskCacheField.MEMORY_LIMIT, DiskCacheTarget.Value(1024 * 1024L))
        wire.engine = "1.2.19.0"
        wire.preferences.put("disk_cache", 64)
        c.setNativeDiskCache(disk, DiskCacheField.CACHE_SIZE, DiskCacheTarget.Auto)
        assertEquals(listOf("json={\"memory_working_set_limit\":1024}", "json={\"disk_cache\":-1}"), wire.writes)
    }
}
