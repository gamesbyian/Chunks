package io.github.gamesbyian.chunks.rpc

import java.io.File
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

class RTorrentDisposableRealPhpSourceTest {
    @Test fun challengedSourceReturnsTheExactStoppedDefinitionWithoutChangingTheSession() = runBlocking {
        val endpoint = System.getenv("CHUNKS_DISPOSABLE_CHALLENGED_SOURCE_URL").orEmpty()
        assumeTrue("Only run inside the authenticated disposable Source fixture", endpoint.isNotBlank())
        require(endpoint == "http://127.0.0.1:18086/rutorrent1/plugins/httprpc/action.php")
        val original = File(requireNotNull(System.getenv("CHUNKS_DISPOSABLE_PHP_TORRENT")))
        require(original.name == "chunks-erasedata-adapter-positive.torrent")
        val bytes = original.readBytes()
        val hash = TorrentMetainfoReader.preview(bytes).infoHashV1
        val credentials = RemoteCredentials(endpoint, "chunks-source", "chunks-source-fixture")
        val remote = RTorrentRemote(credentials)
        assertNull("A reused address alone does not authorize the Source request", remote.readOriginalMetainfo(hash))
        val before = remote.listTransfers("main").singleOrNull { it.hash.equals(hash, ignoreCase = true) }
        assertNotNull("The staged definition belongs to the challenged exact client", before)
        assertEquals(false, before?.started)

        assertArrayEquals(bytes, remote.readOriginalMetainfo(hash))
        assertNull(RuTorrentSourceMetainfo.read(URI(endpoint), credentials.copy(password = "wrong-fixture-pass"), hash))
        val after = remote.listTransfers("main").singleOrNull { it.hash.equals(hash, ignoreCase = true) }
        assertEquals(before?.hash, after?.hash)
        assertEquals(before?.name, after?.name)
        assertEquals(before?.directory, after?.directory)
        assertEquals(false, after?.started)
        assertArrayEquals(bytes, original.readBytes())
    }
}
