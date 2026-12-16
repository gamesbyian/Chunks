package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O070 disk/cache edit rules; native wire shapes and exact restore are covered by real-daemon interop. */
class ClientDiskCacheEditorTest {
    private val qbittorrent = NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to NativeDiskCache.AUTO,
        DiskCacheField.ASYNC_IO_THREADS to 10, DiskCacheField.FILE_POOL to 100), sizeStepKiB = 1024, autoCacheExpressible = true)
    private val transmission = NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 4 * 1024L), sizeStepKiB = 1024)
    private val delugeOnLibtorrent2 = NativeDiskCache(mapOf(DiskCacheField.CACHE_SIZE to 512 * 16L,
        DiskCacheField.CACHE_EXPIRY to 60), sizeStepKiB = 16, cacheIgnoredReason = "Deluge runs libtorrent 2.0.11.0, which ignores these cache settings")

    private class Daemon(var value: NativeDiskCache) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val writes = mutableListOf<Pair<DiskCacheField, DiskCacheTarget>>()
        var sideEffect: ((NativeDiskCache) -> NativeDiskCache)? = null
        override suspend fun nativeDiskCache() = value
        override suspend fun setNativeDiskCache(reviewed: NativeDiskCache, field: DiskCacheField, target: DiskCacheTarget) {
            writes += field to target
            value = (sideEffect ?: { it })(value.copy(values = value.values + (field to ClientDiskCacheEditor.wire(target))))
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    @Test fun onlyReportedFieldsInNativeStepsAndBoundsAreRepresentable() {
        assertNull(ClientDiskCacheEditor.representable(qbittorrent, DiskCacheField.CACHE_SIZE, DiskCacheTarget.Value(256 * 1024L)))
        assertNotNull("not reported by this client",
            ClientDiskCacheEditor.representable(transmission, DiskCacheField.FILE_POOL, DiskCacheTarget.Value(10)))
        assertNotNull("not a whole MiB", ClientDiskCacheEditor.representable(transmission, DiskCacheField.CACHE_SIZE,
            DiskCacheTarget.Value(1536)))
        assertNotNull(ClientDiskCacheEditor.representable(qbittorrent, DiskCacheField.ASYNC_IO_THREADS, DiskCacheTarget.Value(0)))
        assertNotNull(ClientDiskCacheEditor.representable(qbittorrent, DiskCacheField.FILE_POOL, DiskCacheTarget.Value(1_000_001)))
    }

    @Test fun automaticCacheOnlyWhereTheClientCanExpressIt() {
        assertNull(ClientDiskCacheEditor.representable(qbittorrent, DiskCacheField.CACHE_SIZE, DiskCacheTarget.Auto))
        assertNotNull(ClientDiskCacheEditor.representable(transmission, DiskCacheField.CACHE_SIZE, DiskCacheTarget.Auto))
        assertNotNull(ClientDiskCacheEditor.representable(qbittorrent, DiskCacheField.FILE_POOL, DiskCacheTarget.Auto))
    }

    @Test fun cacheSettingsTheEngineIgnoresAreShownButNeverWritten() = runBlocking {
        val daemon = Daemon(delugeOnLibtorrent2)
        val outcome = ClientDiskCacheEditor(daemon).apply(delugeOnLibtorrent2, DiskCacheField.CACHE_SIZE,
            DiskCacheTarget.Value(1024))
        assertTrue(outcome is SettingEditOutcome.Refused)
        assertTrue(daemon.writes.isEmpty())
        assertTrue(!ClientDiskCacheEditor.editable(delugeOnLibtorrent2, DiskCacheField.CACHE_EXPIRY))
    }

    @Test fun oneReviewedWriteIsVerifiedByFreshReadback() = runBlocking {
        val daemon = Daemon(qbittorrent)
        val outcome = ClientDiskCacheEditor(daemon, readbackDelayMillis = 1).apply(qbittorrent,
            DiskCacheField.FILE_POOL, DiskCacheTarget.Value(250))
        assertTrue("$outcome", outcome is SettingEditOutcome.Verified)
        assertEquals(listOf(DiskCacheField.FILE_POOL to DiskCacheTarget.Value(250)), daemon.writes)
    }

    @Test fun aStaleReviewSendsNothing() = runBlocking {
        val daemon = Daemon(qbittorrent.copy(values = qbittorrent.values + (DiskCacheField.FILE_POOL to 500L)))
        val outcome = ClientDiskCacheEditor(daemon).apply(qbittorrent, DiskCacheField.ASYNC_IO_THREADS, DiskCacheTarget.Value(4))
        assertTrue(outcome is SettingEditOutcome.ChangedSinceReview)
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun aChangeToAnotherFieldIsNotVerifiedAndNotResent() = runBlocking {
        val daemon = Daemon(qbittorrent).apply {
            sideEffect = { it.copy(values = it.values + (DiskCacheField.ASYNC_IO_THREADS to 2L)) }
        }
        val outcome = ClientDiskCacheEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 1).apply(qbittorrent,
            DiskCacheField.FILE_POOL, DiskCacheTarget.Value(250))
        assertTrue("$outcome", outcome is SettingEditOutcome.Pending)
        assertEquals(1, daemon.writes.size)
    }

    @Test fun aReportedFieldTheClientDoesNotApplyIsShownOnlyAndRefusedUnsent() {
        // Real rTorrent 0.16.29 acknowledged network.max_open_files.set and kept 4096; 0.9.8 applied it.
        assertNull(openFileLimitReadOnlyReason("0.9.8"))
        assertNotNull(openFileLimitReadOnlyReason("0.16.29"))
        assertNotNull(openFileLimitReadOnlyReason("0.10.0"))
        assertNotNull(openFileLimitReadOnlyReason(null))
        assertNotNull(openFileLimitReadOnlyReason("unknown"))
        val reason = requireNotNull(openFileLimitReadOnlyReason("0.16.29"))
        val rtorrent = NativeDiskCache(mapOf(DiskCacheField.PIECE_MEMORY_BYTES to 3_435_973_836L, DiskCacheField.FILE_POOL to 4096L),
            sizeStepKiB = 1, readOnlyReasons = mapOf(DiskCacheField.FILE_POOL to reason))
        assertTrue(ClientDiskCacheEditor.editable(rtorrent, DiskCacheField.PIECE_MEMORY_BYTES))
        assertTrue(!ClientDiskCacheEditor.editable(rtorrent, DiskCacheField.FILE_POOL))
        assertEquals(reason, ClientDiskCacheEditor.representable(rtorrent, DiskCacheField.FILE_POOL, DiskCacheTarget.Value(4093)))
    }
}
