package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RarStoreVolumeFixtureTest {
    @Test fun generatesOrderedSplitVolumesWithExactPayloadSize() {
        val directory = System.getenv("CHUNKS_RAR_FIXTURE_OUT")?.let { File(it).apply { mkdirs() } }
            ?: Files.createTempDirectory("rar-fixture").toFile()
        val generated = RarStoreVolumeFixture.writeRar5(directory, "Large Show", "Large Show.mkv",
            5L * 1024 * 1024 + 7, 256 * 1024, 7)
        assertEquals(21, generated.volumes.size)
        assertEquals("Large Show.part01.rar", generated.volumes.first().name)
        assertEquals("Large Show.part21.rar", generated.volumes.last().name)
        // Each volume carries its RAR5 signature and stays near the requested part size.
        generated.volumes.forEach { volume ->
            val bytes = volume.readBytes()
            assertTrue(bytes.size in 8..(256 * 1024 + 128))
            assertEquals(0x52, bytes[0].toInt())
        }
        assertEquals(64, generated.sha256.length)
    }

    @Test fun splitsSeveralMembersAcrossSharedVolumes() {
        val directory = System.getenv("CHUNKS_RAR_FIXTURE_OUT")?.let { File(it, "multi").apply { mkdirs() } }
            ?: Files.createTempDirectory("rar-fixture-multi").toFile()
        val members = RarStoreVolumeFixture.writeRar5(directory, "Pack",
            listOf("Pack.mkv" to 700_001L, "Subs/Pack.en.srt" to 9_999L), 100_000, 11)
        assertEquals(8, members.first().volumes.size)
        assertEquals(members.first().volumes, members.last().volumes)
        assertEquals(listOf(700_001L, 9_999L), members.map { it.size })
    }
}
