package io.github.gamesbyian.chunks

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The worker's own member pass, over real archives. Isolation and transport are proved on a device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LocalSevenZipMembersTest {
    /** Made with 7-Zip 23.01, one solid block each, because Commons Compress does not write the CRCs that the worker requires. */
    private fun fixture(name: String) = requireNotNull(javaClass.getResourceAsStream("/sevenzip/$name.7z")).use { it.readBytes() }

    private fun decode(bytes: ByteArray, password: String = "", budget: Long = 1L shl 20,
                       selection: LocalSevenZipWorkerService.MemberSelection? = null, output: ByteArrayOutputStream? = null) =
        LocalSevenZipWorkerService().verifyMembers(SeekableInMemoryByteChannel(bytes), bytes.size.toLong(), password.toCharArray(),
            selection, output, budget)

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    @Test fun manyOrdinaryNamesFoldersAndEmptyFilesDecodeInOnePass() {
        val files = mapOf("Album [Live]/Don't Stop.flac" to ByteArray(5000) { it.toByte() }, "Album [Live]/empty.nfo" to ByteArray(0),
            "caf\u00e9 \u65e5\u672c \uD842\uDFB7.txt" to "x".toByteArray()) +
            (1..300).associate { "part/file & $it.bin" to ByteArray(it) { n -> (n * it).toByte() } }
        val bytes = fixture("many")
        val written = ByteArrayOutputStream()
        val whole = requireNotNull(decode(bytes, output = written)).first
        val members = requireNotNull(LocalArchiveOutputManifest.parse(whole, 1L shl 20)).members
        assertEquals(files.mapValues { hash(it.value) }, members.associate { it.path to it.sha256 })
        assertEquals(files.size, members.size)
        assertArrayEquals(members.map { files.getValue(it.path) }.reduce { a, b -> a + b }, written.toByteArray())
        // A single save writes that file alone, checked within the whole list.
        for (name in listOf("Album [Live]/Don't Stop.flac", "Album [Live]/empty.nfo", members.last().path)) {
            val member = members.single { it.path == name }
            val one = ByteArrayOutputStream()
            val (all, row) = requireNotNull(decode(bytes, output = one, selection = LocalSevenZipWorkerService.MemberSelection(member.path, member.size)))
            assertEquals(whole, all)
            assertEquals(listOf(member), LocalArchiveOutputManifest.parse(requireNotNull(row), 1L shl 20)?.members)
            assertArrayEquals(files.getValue(name), one.toByteArray())
        }
        assertNull(decode(bytes, selection = LocalSevenZipWorkerService.MemberSelection("absent", 1)))
        assertNull(decode(bytes, budget = members.sumOf { it.size } - 1))
    }

    @Test fun aPasswordUnsafeNamesDamageAndTooManyFilesStillDecideTheWholeArchive() {
        val locked = requireNotNull(decode(fixture("locked"), "secret")).first
        assertEquals(setOf("a [1].txt", "b.txt"), LocalArchiveOutputManifest.parse(locked, 10)?.members?.map { it.path }?.toSet())
        for (wrong in listOf("", "other")) assertNull(wrong, runCatching { decode(fixture("locked"), wrong) }.getOrNull())
        for (refused in listOf("up", "case", "toomany")) assertNull(refused, decode(fixture(refused)))
        val damaged = fixture("many").also { it[60] = (it[60] + 1).toByte() }
        assertNull(runCatching { decode(damaged) }.getOrNull())
    }
}
