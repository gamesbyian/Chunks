package io.github.gamesbyian.chunks

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalZipTransferExtractionTest {
    @get:Rule val folder = TemporaryFolder()

    private fun zip(entries: List<Pair<String, ByteArray?>>, stored: Boolean = false): File =
        folder.newFile().also { target ->
            ZipOutputStream(target.outputStream()).use { out ->
                for ((name, bytes) in entries) {
                    out.putNextEntry(ZipEntry(name).apply {
                        if (stored && bytes != null) {
                            method = ZipEntry.STORED; size = bytes.size.toLong(); compressedSize = size
                            crc = CRC32().apply { update(bytes) }.value
                        }
                    })
                    bytes?.let(out::write)
                    out.closeEntry()
                }
            }
        }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun refused(file: File) = try {
        LocalZipTransferExtraction.decodeAll(file) { false }
        false
    } catch (_: LocalZipTransferExtraction.Refusal) { true }

    @Test fun decodesEveryMemberWithItsDigestAndSkipsDirectories() {
        val video = ByteArray(70_000) { (it * 31 % 251).toByte() }
        val text = "notes\n".repeat(500).toByteArray()
        val members = LocalZipTransferExtraction.decodeAll(
            zip(listOf("Season/" to null, "Season/Show.mkv" to video, "Notes, v1.txt" to text))) { false }
        assertEquals(listOf("Season/Show.mkv", "Notes, v1.txt"), members.map { it.path })
        assertEquals(listOf(sha(video), sha(text)), members.map { it.sha256 })
        assertEquals("Show.mkv", members[0].requestedName)
        assertEquals("Notes_ v1.txt", members[1].requestedName)
        assertTrue(members.all { it.supported })
        assertFalse(LocalZipTransferExtraction.Member("tool.exe", 1, "").supported)
    }

    @Test fun refusesCorruptionTraversalDuplicatesEmptyAndCancellation() {
        val bytes = ByteArray(10_000) { it.toByte() }
        val corrupt = zip(listOf("Clip.mkv" to bytes), stored = true)
        RandomAccessFile(corrupt, "rw").use { it.seek(500); val b = it.read(); it.seek(500); it.write(b xor 1) }
        assertTrue(refused(corrupt))
        assertTrue(refused(zip(listOf("../evil.txt" to bytes))))
        assertTrue(refused(zip(listOf("a/./b.txt" to bytes))))
        assertTrue(refused(zip(listOf("A.txt" to bytes, "a.txt" to bytes))))
        assertTrue(refused(zip(listOf("Only/" to null))))
        assertTrue(refused(folder.newFile().apply { writeBytes(ByteArray(64)) }))
        assertTrue(try { LocalZipTransferExtraction.decodeAll(zip(listOf("x.txt" to bytes))) { true }; false }
            catch (refusal: LocalZipTransferExtraction.Refusal) { refusal.reason == "Review was cancelled." })
    }

    private fun inner(outer: File, clock: () -> Long = { 0L }, damage: Boolean = false, sets: LocalZipInnerSets.Decoder? = null) =
        LocalZipTransferExtraction.Nested(outer.length(), { bytes, source, use ->
            val copy = folder.newFile().apply { writeBytes(source().use { it.readBytes() }) }
            assertEquals(bytes, copy.length())
            use(copy, if (damage) "0".repeat(64) else sha(copy.readBytes()))
        }, sets, clock)

    private fun all(outer: File, password: String? = null, clock: () -> Long = { 0L }, damage: Boolean = false,
                    sets: LocalZipInnerSets.Decoder? = null) =
        LocalZipTransferExtraction.decodeAll(outer, password?.toCharArray(), inner(outer, clock, damage, sets)) { false }

    /** Reads real 7z bytes in this process, where the app uses its isolated worker. RAR volumes hold lines of "name=text". */
    private class Sets(val refuse: Boolean = false) : LocalZipInnerSets.Decoder {
        val passwords = mutableListOf<String?>()
        override fun unavailable(kind: LocalZipInnerSets.Kind): String? = null
        override fun review(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>, password: CharArray?, budget: Long,
                            cancelled: () -> Boolean): List<LocalArchiveOutputManifest.Member>? {
            passwords += password?.concatToString()
            if (refuse) return null
            val bytes = volumes.map { it.file.readBytes() }.reduce { a, b -> a + b }
            fun member(name: String, data: ByteArray) = LocalArchiveOutputManifest.Member(name, data.size.toLong(),
                MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })
            if (set.kind == LocalZipInnerSets.Kind.RAR)
                return bytes.decodeToString().lines().map { member(it.substringBefore('='), it.substringAfter('=').toByteArray()) }
            return org.apache.commons.compress.archivers.sevenz.SevenZFile.builder().setByteArray(bytes).get().use { archive ->
                archive.entries.map { member(it.name, archive.getInputStream(it).readBytes()) }
            }
        }
        override fun <T : Any> extract(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>, password: CharArray?, budget: Long,
                                       cancelled: () -> Boolean, consume: (LocalArchiveOutputManifest.Manifest, java.io.InputStream) -> T?): T? =
            error("Review never extracts")
    }

    private fun sevenZip(vararg files: Pair<String, ByteArray>): ByteArray = folder.newFile().also { target ->
        org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(target).use { out ->
            files.forEach { (name, data) ->
                out.putArchiveEntry(out.createArchiveEntry(target, name).apply { size = data.size.toLong() })
                out.write(data)
                out.closeArchiveEntry()
            }
        }
    }.readBytes()

    @Test fun rarAndSevenZipSetsInsideTheZipAreOpenedWithTheirVolumes() {
        val text = "episode notes\n".repeat(40).toByteArray()
        val seven = sevenZip("Show.mkv" to text, "Subs/Show.srt" to text)
        val outer = zip(listOf("CD1/show.7z.002" to seven.copyOfRange(100, seven.size), "readme.txt" to text,
            "CD1/show.7z.001" to seven.copyOf(100), "old.r00" to "=b\nb.srt=c".toByteArray(), "old.rar" to "a.mkv".toByteArray(),
            "gap.part1.rar" to text, "gap.part3.rar" to text), stored = true)
        val decoder = Sets()
        val members = all(outer, sets = decoder)
        assertEquals(listOf("CD1/show.7z.002", "readme.txt", "CD1/show.7z.001", "CD1/show.7z.001 › Show.mkv",
            "CD1/show.7z.001 › Subs/Show.srt", "old.r00", "old.rar", "old.rar › a.mkv", "old.rar › b.srt",
            "gap.part1.rar", "gap.part3.rar"), members.map { it.shownPath })
        fun member(shown: String) = members.single { it.shownPath == shown }
        assertEquals("CD1/show.7z.001", member("CD1/show.7z.002").partOf)
        assertEquals(sha(text), member("CD1/show.7z.001 › Subs/Show.srt").sha256)
        assertEquals(LocalZipInnerSets.Set(LocalZipInnerSets.Kind.RAR, listOf("old.rar", "old.r00"), true), member("old.rar").inner!!.set)
        assertEquals("a set with a missing volume stays files", null, member("gap.part1.rar").inner)
        assertEquals(listOf<String?>(null, null), decoder.passwords)
        fun chosen(rule: (LocalZipTransferExtraction.Member) -> Boolean) = LocalZipTransferExtraction.outputs(members, rule).map { it.shownPath }
        val rest = listOf("gap.part1.rar", "gap.part3.rar")
        assertEquals(listOf("readme.txt", "CD1/show.7z.001 › Show.mkv", "CD1/show.7z.001 › Subs/Show.srt",
            "old.rar › a.mkv", "old.rar › b.srt") + rest, chosen { true })
        // Volumes that cannot all be saved never stand alone; what qualifies inside them does.
        assertEquals(listOf("readme.txt", "CD1/show.7z.001 › Show.mkv", "old.rar › a.mkv", "old.rar › b.srt"),
            chosen { it.path == it.name && it.path.substringAfterLast('.') in setOf("mkv", "srt", "txt", "rar") && it.path !in rest })
        // Volumes that can all be saved stay whole when something inside cannot.
        assertEquals(listOf("CD1/show.7z.002", "CD1/show.7z.001"), chosen { ".7z." in it.path })
        // Opening a set takes its volumes and everything it holds.
        assertEquals(seven.size + 2L * text.size,
            LocalZipTransferExtraction.innerStaging(members, listOf(member("CD1/show.7z.001 › Show.mkv"))))
    }

    @Test fun aSetThatStaysClosedNeverHidesItsNeighbours() {
        val text = "x".repeat(50).toByteArray()
        val outer = zip(listOf("locked.rar" to text, "open.txt" to text), stored = true)
        for (typed in listOf(null, "secret")) {
            val decoder = Sets(refuse = true)
            val members = all(outer, typed, sets = decoder)
            assertEquals(listOf("locked.rar", "open.txt"), members.map { it.path })
            assertTrue(members[0].inner!!.password)
            assertTrue(zipInsideText(members[0].inner!!).startsWith("A RAR archive inside this ZIP. Not opened: "))
            assertEquals(listOf(typed), decoder.passwords)
        }
        assertTrue("what a typed password opened needs it again to save",
            all(zip(listOf("a.rar" to "a.txt=b".toByteArray()), stored = true), "secret", sets = Sets()).last().locked)
        assertTrue(all(outer, damage = true, sets = Sets()).none { it.archives.isNotEmpty() })
        var time = 0L
        assertTrue(all(outer, clock = { time.also { time += 11L * 60 * 1_000_000_000 } }, sets = Sets())[0].inner!!.problem!!.contains("limit"))
        val deep = zip(listOf("1.zip" to zip(listOf("2.zip" to zip(listOf("a.rar" to text)).readBytes())).readBytes()), stored = true)
        assertTrue(all(deep, sets = Sets()).last().inner!!.problem!!.contains("too deeply"))
        // A passing shortage closes only the set in a review, but makes an automatic pass wait.
        val short = object : LocalZipInnerSets.Decoder by Sets() {
            override fun review(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>, password: CharArray?, budget: Long,
                                cancelled: () -> Boolean): List<LocalArchiveOutputManifest.Member>? =
                throw LocalZipTransferExtraction.Refusal("Busy.", temporary = true)
        }
        assertEquals("Not opened: Busy.", all(outer, sets = short)[0].inner!!.problem)
        val stage = LocalZipTransferExtraction.InnerStage { _, source, use ->
            folder.newFile().let { copy -> copy.writeBytes(source().use { it.readBytes() }); use(copy, sha(copy.readBytes())) }
        }
        fun automatic(file: File, zips: Boolean) = LocalZipTransferExtraction.decodeAll(file, null,
            LocalZipTransferExtraction.Nested(file.length(), stage, short, zips = zips, strict = true)) { false }
        val around = zip(listOf("in.zip" to outer.readBytes()), stored = true)
        for (file in listOf(outer, around)) assertTrue(try { automatic(file, true); false }
            catch (refusal: LocalZipTransferExtraction.Refusal) { refusal.temporary })
        assertEquals("a ZIP inside is opened only when that is on", null, automatic(around, false).single().inner)
        assertEquals("correct horse", LocalZipInnerSets.rarPassword("correct horse".toCharArray())!!.decodeToString())
        assertEquals(null, LocalZipInnerSets.rarPassword("pässword".toCharArray()))
    }

    @Test fun zipsInsideTheZipAreDecodedUnderOneBudgetAndNeverRefuseTheirNeighbours() {
        val text = "episode notes\n".repeat(40).toByteArray()
        val deep = zip(listOf("deep.txt" to text)).readBytes()
        val part = zip(listOf("a.mkv" to text, "Subs/a.srt" to text, "deep.zip" to deep)).readBytes()
        val outer = zip(listOf("part.zip" to part, "broken.zip" to ByteArray(500) { 7 },
            "Evil.zip" to zip(listOf("../evil.txt" to text)).readBytes(), "readme.txt" to text), stored = true)
        val members = all(outer)
        assertEquals(listOf("part.zip", "part.zip › a.mkv", "part.zip › Subs/a.srt", "part.zip › deep.zip", "part.zip › deep.zip › deep.txt",
            "broken.zip", "Evil.zip", "readme.txt"), members.map { it.shownPath })
        assertEquals(LocalZipTransferExtraction.Inner(3, null), members[0].inner)
        assertEquals(LocalZipTransferExtraction.Inner(1, null), members[3].inner)
        assertTrue(members[5].inner!!.problem != null && members[6].inner!!.problem != null)
        assertEquals(sha(text), members[4].sha256)
        assertEquals("every file has its own key", members.size, members.map { it.key }.toSet().size)
        assertEquals("the outer ZIP alone reads as before", listOf("part.zip", "broken.zip", "Evil.zip", "readme.txt"),
            LocalZipTransferExtraction.decodeAll(outer) { false }.map { it.path })

        // A depth past the limit, a stopped clock and a changed copy each close only the inner ZIP.
        val deeper = zip(listOf("one.zip" to zip(listOf("two.zip" to zip(listOf("three.zip" to deep)).readBytes())).readBytes()), stored = true)
        assertTrue(all(deeper).single { it.path == "three.zip" }.inner!!.problem!!.contains("too deeply"))
        var time = 0L
        val late = all(outer, clock = { time.also { time += 11L * 60 * 1_000_000_000 } })
        assertEquals(listOf("part.zip", "broken.zip", "Evil.zip", "readme.txt"), late.map { it.path })
        assertTrue(all(outer, damage = true).none { it.archives.isNotEmpty() })
        // The totals are shared: 600 files fit twice on their own but not together, and a smaller ZIP still does.
        fun many(count: Int) = zip((1..count).map { "$it.txt" to byteArrayOf(1) }).readBytes()
        val wide = all(zip(listOf("a.zip" to many(600), "b.zip" to many(600), "c.zip" to many(400)), stored = true))
        assertEquals(listOf(600, 0, 400), wide.mapNotNull { it.inner?.files })
        assertEquals(listOf(true, false, true), wide.mapNotNull { it.inner }.map { it.problem == null })
        // Cancelling anywhere refuses the whole review.
        var polls = 0
        assertTrue(try { LocalZipTransferExtraction.decodeAll(outer, null, inner(outer)) { polls++ > 12 }; false }
            catch (refusal: LocalZipTransferExtraction.Refusal) { refusal.reason == "Review was cancelled." })
    }

    @Test fun anInnerZipGivesWayToItsFilesOnlyWhenAllOfThemQualify() {
        val text = "x".repeat(50).toByteArray()
        val whole = zip(listOf("a.txt" to text, "b.srt" to text)).readBytes()
        val mixed = zip(listOf("c.txt" to text, "Folder/d.txt" to text)).readBytes()
        val members = all(zip(listOf("whole.zip" to whole, "mixed.zip" to mixed, "e.txt" to text), stored = true))
        fun chosen(rule: (LocalZipTransferExtraction.Member) -> Boolean) = LocalZipTransferExtraction.outputs(members, rule).map { it.shownPath }
        assertEquals(listOf("whole.zip › a.txt", "whole.zip › b.srt", "mixed.zip", "e.txt"), chosen { it.requestedName == it.path })
        assertEquals(listOf("whole.zip › a.txt", "whole.zip › b.srt", "mixed.zip › c.txt", "mixed.zip › Folder/d.txt", "e.txt"), chosen { true })
        assertEquals(listOf("whole.zip › a.txt", "whole.zip › b.srt", "e.txt"), chosen { !it.path.endsWith(".zip") && it.requestedName == it.path })
        assertEquals(whole.size.toLong(), LocalZipTransferExtraction.innerStaging(members, members.filter { it.path == "a.txt" }))
        assertEquals(0L, LocalZipTransferExtraction.innerStaging(members, members.filter { it.path == "e.txt" }))
    }

    @Test fun aProtectedInnerZipAsksForThePasswordWithoutHidingTheRest() {
        val outer = zip(listOf("locked.zip" to java.util.Base64.getDecoder().decode(AES_ZIP), "open.txt" to notes), stored = true)
        for (tried in listOf(null, "wrong horse")) {
            val members = all(outer, tried)
            assertEquals(listOf("locked.zip", "open.txt"), members.map { it.path })
            assertTrue(members[0].inner!!.password)
        }
        val open = all(outer, "correct horse")
        assertEquals(listOf(false, true, true, false), open.map { it.locked })
        assertEquals(sha(notes), open[1].sha256)
    }

    private fun saved(base64: String) = folder.newFile().apply { writeBytes(java.util.Base64.getDecoder().decode(base64)) }
    private val notes = (0 until 40).joinToString("") { "line $it\n" }.toByteArray()

    private fun outcome(file: File, password: String?): Pair<List<LocalZipTransferExtraction.Member>?, Boolean?> = try {
        LocalZipTransferExtraction.decodeAll(file, password?.toCharArray()) { false } to null
    } catch (refusal: LocalZipTransferExtraction.Refusal) { null to refusal.password }

    @Test fun passwordProtectedMembersFromOtherToolsNeedTheRightPassword() {
        // AES-256 written by pyzipper, and the older ZipCrypto written by Info-ZIP.
        for ((file, expected) in listOf(saved(AES_ZIP) to listOf("Docs/Notes.txt" to sha(notes), "tiny.txt" to sha("hi".toByteArray())),
            saved(ZIPCRYPTO_ZIP) to listOf("Notes.txt" to sha(notes)))) {
            assertEquals(null to false, outcome(file, null))
            assertEquals(null to false, outcome(file, ""))
            assertEquals(null to true, outcome(file, "wrong horse"))
            assertEquals(expected, outcome(file, "correct horse").first?.map { it.path to it.sha256 })
        }
    }

    @Test fun aProtectedZipIsReadThroughItsOpenDescriptorAfterItsNameIsGone() {
        val file = saved(AES_ZIP)
        RandomAccessFile(file, "r").use { held ->
            val number = File("/proc/self/fd").listFiles().orEmpty().single {
                runCatching { java.nio.file.Files.readSymbolicLink(it.toPath()).toString() == file.path }.getOrDefault(false) }
            assertTrue(held.length() > 0 && file.delete())
            assertEquals(listOf(sha(notes), sha("hi".toByteArray())), outcome(number, "correct horse").first?.map { it.sha256 })
        }
    }

    @Test fun aChangedProtectedMemberIsRefusedWithTheRightPassword() {
        // The AES members carry no CRC, so only their authentication code can catch this.
        val changed = saved(AES_ZIP)
        RandomAccessFile(changed, "rw").use { it.seek(90); val b = it.read(); it.seek(90); it.write(b xor 1) }
        assertEquals(null to true, outcome(changed, "correct horse"))
    }

    @Test fun zip64ArchivesAreReadAndTheirBrokenRecordsRefused() {
        val bytes = java.util.Base64.getDecoder().decode(ZIP64_ZIP)
        val expected = listOf("Docs/Notes.txt" to sha(notes))
        assertEquals(expected, outcome(saved(ZIP64_ZIP), null).first?.map { it.path to it.sha256 })
        // An archive past 4 GiB leaves its totals only in the ZIP64 record.
        for (at in bytes.size - 14 until bytes.size - 2) bytes[at] = 0xff.toByte()
        val large = folder.newFile().apply { writeBytes(bytes) }
        assertEquals(expected, outcome(large, null).first?.map { it.path to it.sha256 })
        val record = bytes.size - 22 - 20 - 56
        // The entry count, directory offset, record size and locator each contradict the archive.
        for (at in listOf(record + 24, record + 48, record + 4, record + 56 + 8, record + 56 + 16)) {
            val broken = folder.newFile().apply { writeBytes(bytes.copyOf().also { it[at] = (it[at] + 2).toByte() }) }
            assertTrue("byte $at", refused(broken))
        }
    }

    @Test fun forecastIncludesTemporaryCopiesOnlyForTheDiskStageAndKeepsUnknownSpaceUnknown() {
        val mib = 1L shl 20
        val room = 100 * mib to 400 * mib
        val zip = LocalZipTransferExtraction
        assertTrue(zip.forecast(10 * mib, 27 * mib, room).contains("Temporary storage could exceed"))
        assertTrue(zip.forecast(129 * mib, 27 * mib, room).contains("${9 * mib} bytes."))
        assertTrue(zip.forecast(128 * mib, 37 * mib, room).contains("may not fit"))
        assertTrue(zip.forecast(128 * mib, 37 * mib, null).contains("free space unknown"))
        assertFalse(zip.fits(1, Long.MIN_VALUE, 400 * mib))
        assertFalse(zip.fits(1, 100 * mib, 0))
    }

    @Test fun freeSpaceKeepsAPlatformLikeReserve() {
        val mib = 1L shl 20
        assertTrue(LocalZipTransferExtraction.fits(36 * mib, 100 * mib, 400 * mib))
        assertFalse(LocalZipTransferExtraction.fits(37 * mib, 100 * mib, 400 * mib))
        assertTrue(LocalZipTransferExtraction.fits(100 * mib, 600 * mib, 64L * 1024 * mib))
        assertFalse(LocalZipTransferExtraction.fits(101 * mib, 600 * mib, 64L * 1024 * mib))
        assertFalse(LocalZipTransferExtraction.fits(-1, 600 * mib, 64L * 1024 * mib))
    }

    @Test fun outcomeTextReportsEarlierAndStoppedSaves() {
        assertEquals("2 new file(s) saved and verified in Downloads/Chunks Exports. 1 earlier save(s) are unconfirmed and were not repeated; " +
            "review Downloads/Chunks Exports. Stopped before 1 file(s) because saving was cancelled or the ZIP changed. The ZIP was kept.",
            zipOutcomeText(LocalZipTransferExtraction.Outcome.Saved(2, 0, 1, 4)))
    }

    private companion object {
        const val AES_ZIP =
            "UEsDBBQAAQBjAGtdl10AAAAAeQAAADYBAAAOAAsARG9jcy9Ob3Rlcy50eHQBmQcAAgBBRQMIAN1FYxOKWkJhb0NtbtfW8/nFD4ko" +
            "2C6BeI7w35Yd/h53W3KIaY6eA9bFuH4j4eE6ApovxF1vE/slhmG2TZV6zZn703Skm9suuVLYPIJ7bRB/RjsMyEKCWE4XxEGbXida" +
            "38QA9cxfx29Q5lDkpy0+O6zQyvKYubKaXHRQSwMEFAABAGMAa12XXQAAAAAgAAAAAgAAAAgACwB0aW55LnR4dAGZBwACAEFFAwgA" +
            "INl+t0BVeU8Y82PG8XTWlNKzh3w9XOJTCQ+GIHD8qFJQSwECFAMUAAEAYwBrXZddAAAAAHkAAAA2AQAADgALAAAAAAAAAAAAgAEA" +
            "AAAARG9jcy9Ob3Rlcy50eHQBmQcAAgBBRQMIAFBLAQIUAxQAAQBjAGtdl10AAAAAIAAAAAIAAAAIAAsAAAAAAAAAAACAAbAAAAB0" +
            "aW55LnR4dAGZBwACAEFFAwgAUEsFBgAAAAACAAIAiAAAAAEBAAAAAA=="
        const val ZIPCRYPTO_ZIP =
            "UEsDBBQACQAIAGtdl12qsj+ZaQAAADYBAAAJAAAATm90ZXMudHh034rkC3aBwduDFi6hhJ8P2aMhvRxox3oU9kDtvLb5rXuq/J0k" +
            "N5qUVUW66lr/pbqazrtV6mjHsllKVJU3p2ogPdMzUT0Ywu8g6+7PIRebUxOrHBCL66K1HM7OaJgx3j8tcnqQXyj7f/YaUEsHCKqy" +
            "P5lpAAAANgEAAFBLAQIeAxQACQAIAGtdl12qsj+ZaQAAADYBAAAJAAAAAAAAAAEAAACkgQAAAABOb3Rlcy50eHRQSwUGAAAAAAEA" +
            "AQA3AAAAoAAAAAAA"
        const val ZIP64_ZIP =
            "UEsDBC0AAAAIAGtdl12qsj+Z//////////8OABQARG9jcy9Ob3Rlcy50eHQBABAANgEAAAAAAABdAAAAAAAAADXPuw2AQBAD0fyq" +
            "oARs87uCCJBO9B8itHPRRPvkHc97L2sbf1RxJZWtsleOylm5Kp3zyeAISEiCEpbAhCY44RnPcxee8YxnPOMZz3jGC17wMh/FC17w" +
            "ghe84KW3D1BLAQItAy0AAAAIAGtdl12qsj+Z//////////8OABQAAAAAAAAAAACAAQAAAABEb2NzL05vdGVzLnR4dAEAEAA2AQAA" +
            "AAAAAF0AAAAAAAAAUEsGBiwAAAAAAAAALQAtAAAAAAAAAAAAAQAAAAAAAAABAAAAAAAAAFAAAAAAAAAAnQAAAAAAAABQSwYHAAAA" +
            "AO0AAAAAAAAAAQAAAFBLBQYAAAAAAQABAFAAAACdAAAAAAA="
    }
}
