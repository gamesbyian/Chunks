package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumManifest.Status
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O056: a transfer's own checksum files, against files on this device and on a mapped server. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class ChecksumSidecarTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val compose = createComposeRule()
    private val film = ByteArray(2_500_000) { (it * 31 + it / 977).toByte() }
    private val subs = ByteArray(9_000) { (it * 7).toByte() }
    private fun crc(bytes: ByteArray) = "%08X".format(CRC32().apply { update(bytes) }.value)
    private fun hex(kind: String, bytes: ByteArray) =
        MessageDigest.getInstance(kind).digest(bytes).joinToString("") { "%02x".format(it) }
    private class Bytes(private val bytes: ByteArray) : MediaByteSource {
        override val size = bytes.size.toLong()
        override fun read(offset: Long, length: Int) = bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
    }
    private fun rows(path: String, text: String) =
        (ChecksumSidecar.rows(path, text.toByteArray()) as ChecksumSidecar.Parsed.Rows).rows.map { it.path }

    @Test fun onlyNamesOfChecksumFilesAreRecognised() {
        mapOf("Show/a.sfv" to Algorithm.CRC32, "SHA256SUMS" to Algorithm.SHA256, "x.iso.sha256" to Algorithm.SHA256,
            "sha256sum.txt" to Algorithm.SHA256, "MD5SUMS" to Algorithm.MD5, "a/b.md5" to Algorithm.MD5, "all.sha1" to Algorithm.SHA1,
            "md5.mkv" to null, "sha256.nfo" to null, "notes.txt" to null, "my.md5.zip" to null)
            .forEach { (path, kind) -> assertEquals(path, kind, ChecksumSidecar.algorithm(path)) }
    }

    @Test fun namesAreRelativeToTheFileThatListsThem() {
        assertEquals(listOf("Show/film.mkv", "Show/Subs/en.srt"), rows("Show/a.sfv",
            "; made by a tool\u0001 \r\nfilm.mkv   ${crc(film)}\r\nSubs\\en.srt ${crc(subs)}  \r\n\r\n"))
        assertEquals(listOf("d/film one.mkv", "d/b"), rows("d/MD5SUMS",
            "# note\n${hex("MD5", film)}  ./film one.mkv\n${hex("MD5", subs)} *b\n"))
        assertEquals(listOf("only"), rows("SHA256SUMS", "${hex("SHA-256", film)}  only"))
        // An old code page in a comment does not spoil the file.
        val old = byteArrayOf(';'.code.toByte(), 0xDB.toByte(), 0x9F.toByte(), '\n'.code.toByte()) + "a ${crc(film)}".toByteArray()
        assertTrue(ChecksumSidecar.rows("x.sfv", old) is ChecksumSidecar.Parsed.Rows)
        for (bad in listOf("../film.mkv ${crc(film)}", "/etc/passwd ${crc(film)}", "C:\\x ${crc(film)}", "a b", "",
            "a ${crc(film)}\na ${crc(film)}"))
            assertTrue(bad, ChecksumSidecar.rows("Show/a.sfv", bad.toByteArray()) is ChecksumSidecar.Parsed.Refused)
    }

    @Test fun everyNamedFileGetsItsOwnResultAndAStopIsNeverAResult() {
        val parsed = ChecksumSidecar.rows("SHA1SUMS", listOf(hex("SHA-1", film) to "film", hex("SHA-1", film) to "subs",
            hex("SHA-1", film) to "gone", hex("SHA-1", film) to "broken", hex("SHA-1", ByteArray(0)) to "empty")
            .joinToString("\n") { "${it.first}  ${it.second}" }.toByteArray()) as ChecksumSidecar.Parsed.Rows
        val sizes = mapOf("film" to film.size.toLong(), "subs" to subs.size.toLong(), "broken" to 5L, "empty" to 0L)
        fun open(path: String): MediaByteSource? = when (path) {
            "film" -> Bytes(film)
            "subs" -> Bytes(subs)
            "broken" -> object : MediaByteSource {
                override val size = 5L
                override fun read(offset: Long, length: Int): ByteArray = throw IOException("changed piece")
            }
            else -> Bytes(ByteArray(0))
        }
        val result = ChecksumSidecar.compare(parsed, sizes, ::open, { true }) {}
        assertEquals(listOf(Status.MATCH, Status.DIFFERENT, Status.UNLISTED, Status.UNREADABLE, Status.MATCH), result.map { it.status })
        assertEquals("2 of 5 match · 1 differ · 1 not found here · 1 could not be read", ChecksumSidecar.summary(result))
        var left = 2
        assertTrue(runCatching { ChecksumSidecar.compare(parsed, sizes, ::open, { left-- > 0 }) {} }.exceptionOrNull() is IOException)
    }

    @Test fun aMappedTransferIsCheckedThroughItsPieceCheckedBytes() {
        val content = mapOf("Show/a.sfv" to "film.mkv ${crc(film)}\nen.srt ${crc(film)}\n".toByteArray(),
            "Show/film.mkv" to film, "Show/en.srt" to subs)
        fun found(path: String) = MappingCheck.Found(path,
            MappedTree.Node(path, path.substringAfterLast('/'), false, content.getValue(path).size.toLong(), "content://t/$path", null),
            checkedBytes = { _, _ -> error("opened by the panel") })
        val files = content.keys.map(::found)
        compose.setContent { Column { MappedSidecarChecks(files, { true }) { file, _ -> Bytes(content.getValue(file.path)) } } }
        compose.onNodeWithText("Check files with Show/a.sfv").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("$SIDECAR_TAG.report").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("$SIDECAR_TAG.report").assertTextContains("1 of 2 match · 1 differ", substring = true)
        compose.onNodeWithText("Differs from supplied checksum · Show/en.srt").assertExists()
    }

    @Test fun aTransferOnThisDeviceIsCheckedWithItsOwnFile() {
        DesktopLibtorrent.ensureLoaded()
        val sfv = "film.mkv ${crc(film)}\nSubs\\en.srt ${crc(film)}\ngone.nfo ${crc(film)}\n".toByteArray()
        val save = temp.newFolder("save")
        File(save, "Show/Subs").mkdirs()
        File(save, "Show/a.sfv").writeBytes(sfv)
        File(save, "Show/film.mkv").writeBytes(film)
        File(save, "Show/Subs/en.srt").writeBytes(subs)
        fun entry(path: List<String>, bytes: ByteArray) = TorrentMetainfoBuilder.Entry(path, bytes.size.toLong()) { bytes.inputStream() }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", listOf(entry(listOf("Subs", "en.srt"), subs),
            entry(listOf("a.sfv"), sfv), entry(listOf("film.mkv"), film)), pieceLength = 16384)).torrent
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val row = (engine.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            val review = requireNotNull(LocalFileInspection.review(engine, row.infoHash))
            val sidecar = review.files.single { it.path == "Show/a.sfv" }
            val ready = LocalFileInspection.sidecar(engine, review, sidecar) { false } as LocalChecksumManifest.ReviewResult.Ready
            assertEquals(2, ready.plan.eligibleCount)
            val compared = LocalFileInspection.inspectManifest(engine, review, ready.plan, { false }, {}) as LocalChecksumManifest.Outcome.Compared
            assertEquals(listOf("Show/film.mkv" to Status.MATCH, "Show/Subs/en.srt" to Status.DIFFERENT, "Show/gone.nfo" to Status.UNLISTED),
                compared.rows.map { it.path to it.status })
            assertTrue(LocalFileInspection.sidecar(engine, review, review.files.first { it.path.endsWith(".mkv") }) { false }
                is LocalChecksumManifest.ReviewResult.Refused)
        }
        assertNull(ChecksumSidecar.algorithm("Show/film.mkv"))
    }
}
