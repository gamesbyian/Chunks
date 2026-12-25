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

    /** The private copies held open right now. */
    private val staged = mutableListOf<String>()

    private fun inner(outer: File, clock: () -> Long = { 0L }, damage: Boolean = false, sets: LocalZipInnerSets.Decoder? = null) =
        LocalZipTransferExtraction.Nested(outer.length(), { bytes, source ->
            val copy = folder.newFile().apply { writeBytes(source().use { it.readBytes() }) }
            assertEquals(bytes, copy.length())
            staged += copy.name
            LocalZipTransferExtraction.Held(copy, if (damage) "0".repeat(64) else sha(copy.readBytes())) { staged -= copy.name }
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
            return files(set, volumes).map { (name, data) -> LocalArchiveOutputManifest.Member(name, data.size.toLong(),
                MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }) }
        }
        private val joining = LocalZipTransferExtraction.InnerStage { _, source ->
            val copy = File.createTempFile("joined", ".zip").apply { writeBytes(source().use { it.readBytes() }) }
            LocalZipTransferExtraction.Held(copy, "") { copy.delete() }
        }
        private fun files(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>): List<Pair<String, ByteArray>> {
            val bytes = volumes.map { it.file.readBytes() }.reduce { a, b -> a + b }
            if (set.kind == LocalZipInnerSets.Kind.RAR)
                return bytes.decodeToString().lines().map { it.substringBefore('=') to it.substringAfter('=').toByteArray() }
            return org.apache.commons.compress.archivers.sevenz.SevenZFile.builder().setByteArray(bytes).get().use { archive ->
                archive.entries.map { it.name to archive.getInputStream(it).readBytes() }
            }
        }
        var extracted = 0
        override fun <T : Any> extract(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>, password: CharArray?, budget: Long,
                                       cancelled: () -> Boolean, consume: (LocalArchiveOutputManifest.Manifest, java.io.InputStream) -> T?): T? {
            extracted++
            if (set.kind == LocalZipInnerSets.Kind.ZIP) return LocalZipInnerSets.extractSplit(volumes, password, budget, joining, cancelled, consume)
            val members = review(set, volumes, password, budget, cancelled) ?: return null
            // The app's output stage reports any failure of its reader as null.
            return try {
                consume(LocalArchiveOutputManifest.Manifest(members, members.sumOf { it.size }),
                    files(set, volumes).map { it.second }.reduce { a, b -> a + b }.inputStream())
            } catch (_: Exception) { null }
        }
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

    @Test fun archivesInsideRarAndSevenZipSetsAreOpenedFromOneMoreDecode() {
        val text = "episode notes\n".repeat(40).toByteArray()
        val pack = sevenZip("Film.mkv" to text, "subs.part1.rar" to "en.srt=hello\n".toByteArray(),
            "extra.zip" to zip(listOf("a.txt" to text, "b.rar" to "c.txt=d".toByteArray())).readBytes(),
            "subs.part2.rar" to "fr.srt=salut".toByteArray(), "Folder/notes.txt" to text)
        val outer = zip(listOf("pack.7z" to pack, "readme.txt" to text), stored = true)
        val decoder = Sets()
        val members = all(outer, sets = decoder)
        assertEquals(listOf("pack.7z", "pack.7z › Film.mkv", "pack.7z › subs.part1.rar", "pack.7z › subs.part1.rar › en.srt",
            "pack.7z › subs.part1.rar › fr.srt", "pack.7z › extra.zip", "pack.7z › extra.zip › a.txt", "pack.7z › extra.zip › b.rar",
            "pack.7z › subs.part2.rar", "pack.7z › Folder/notes.txt", "readme.txt"), members.map { it.shownPath })
        fun member(shown: String) = members.single { it.shownPath == shown }
        assertEquals("the 7z and the RAR in it, once each", 2, decoder.extracted)
        assertEquals("no private copy outlives the review", emptyList<String>(), staged)
        assertEquals("hello".toByteArray().let(::sha), member("pack.7z › subs.part1.rar › en.srt").sha256)
        assertEquals("subs.part1.rar", member("pack.7z › subs.part2.rar").partOf)
        assertEquals(5, member("pack.7z").inner!!.files)
        assertTrue(member("pack.7z › extra.zip › b.rar").inner!!.problem!!.contains("too deeply"))
        fun chosen(rule: (LocalZipTransferExtraction.Member) -> Boolean) = LocalZipTransferExtraction.outputs(members, rule).map { it.shownPath }
        assertEquals(listOf("pack.7z › Film.mkv", "pack.7z › subs.part1.rar › en.srt", "pack.7z › subs.part1.rar › fr.srt",
            "pack.7z › extra.zip › a.txt", "pack.7z › extra.zip › b.rar", "pack.7z › Folder/notes.txt", "readme.txt"), chosen { true })
        // The 7z itself cannot be saved and one file in it does not qualify: the rest still comes out, at every level.
        assertEquals(listOf("pack.7z › Film.mkv", "pack.7z › subs.part1.rar › en.srt", "pack.7z › subs.part1.rar › fr.srt", "readme.txt"),
            chosen { it.path == it.name && it.path.substringAfterLast('.') in setOf("mkv", "srt", "txt") })
        // A set that cannot be decoded again keeps its files and only leaves what is inside them closed.
        val once = object : LocalZipInnerSets.Decoder by Sets() {
            override fun <T : Any> extract(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>, password: CharArray?, budget: Long,
                                           cancelled: () -> Boolean, consume: (LocalArchiveOutputManifest.Manifest, java.io.InputStream) -> T?): T? = null
        }
        val closed = all(outer, sets = once)
        assertEquals(listOf("pack.7z", "pack.7z › Film.mkv", "pack.7z › subs.part1.rar", "pack.7z › extra.zip", "pack.7z › subs.part2.rar",
            "pack.7z › Folder/notes.txt", "readme.txt"), closed.map { it.shownPath })
        assertTrue(closed.filter { it.path in setOf("subs.part1.rar", "extra.zip") }.all { "decoded again" in it.inner!!.problem!! })
        // A shortage met while copying is passed on: a review shows it, an automatic pass waits.
        val short = LocalZipTransferExtraction.InnerStage { bytes, source ->
            if (bytes < pack.size) throw LocalZipTransferExtraction.Refusal("Full.", temporary = true)
            folder.newFile().let { copy -> copy.writeBytes(source().use { it.readBytes() }); LocalZipTransferExtraction.Held(copy, sha(copy.readBytes())) {} }
        }
        fun with(strict: Boolean) = LocalZipTransferExtraction.decodeAll(outer, null,
            LocalZipTransferExtraction.Nested(outer.length(), short, Sets(), strict = strict)) { false }
        assertEquals("Not opened: Full.", with(false).single { it.path == "extra.zip" }.inner!!.problem)
        assertTrue(try { with(true); false } catch (refusal: LocalZipTransferExtraction.Refusal) { refusal.temporary })
        // Saving a file from an archive in the set needs the set decoded, its archives copied and that archive open.
        val extra = member("pack.7z › extra.zip").size
        val rars = member("pack.7z › subs.part1.rar").size + member("pack.7z › subs.part2.rar").size
        assertEquals(pack.size + 2L * text.size + 2 * (extra + rars) + extra,
            LocalZipTransferExtraction.innerStaging(members, listOf(member("pack.7z › extra.zip › a.txt"))))
    }

    private fun root(set: LocalZipInnerSets.Set, volumes: List<ByteArray>, decoder: LocalZipInnerSets.Decoder, zips: Boolean = true,
                     inside: Boolean = true, clock: () -> Long = { 0L }): List<LocalZipTransferExtraction.Member> {
        val files = volumes.map { bytes -> folder.newFile().apply { writeBytes(bytes) } }
        val stage = LocalZipTransferExtraction.InnerStage { _, source ->
            folder.newFile().let { copy -> copy.writeBytes(source().use { it.readBytes() }); staged += copy.name
                LocalZipTransferExtraction.Held(copy, sha(copy.readBytes())) { staged -= copy.name } }
        }
        return LocalZipTransferExtraction.decodeRoot(set, set.volumes.zip(files).associate { (path, file) ->
            path to LocalZipMemberSource.Entry(path, false, file.length(), file.length(), null, false,
                LocalZipInnerSets.Copy(file, file.length(), sha(file.readBytes()))) { error("The transfer's own volumes are never copied") }
        }, null, LocalZipTransferExtraction.Nested(files.sumOf { it.length() }, stage, decoder, clock, zips = zips, inside = inside, rooted = true)) { false }
    }

    @Test fun aTransfersOwnRarOrSevenZipOpensTheArchivesInsideIt() {
        val rar = LocalZipInnerSets.Set(LocalZipInnerSets.Kind.RAR, listOf("Subs/subs.rar", "Subs/subs.r00"), true)
        val volumes = listOf("subs.rar=idx.txt=en".toByteArray(), "\nreadme.txt=hi".toByteArray())
        val decoder = Sets()
        val members = root(rar, volumes, decoder)
        assertEquals(listOf("Subs/subs.rar", "Subs/subs.rar › subs.rar", "Subs/subs.rar › subs.rar › idx.txt", "Subs/subs.rar › readme.txt",
            "Subs/subs.r00"), members.map { it.shownPath })
        assertEquals("one decode for the set and one for the RAR in it", 2, decoder.extracted)
        assertTrue(staged.isEmpty())
        val all = LocalZipTransferExtraction.outputs(members) { true }
        assertEquals(listOf("subs.rar › idx.txt", "readme.txt"), all.map { (it.archives.drop(1) + it.path).joinToString(" › ") })
        // The transfer's own volumes are never offered, and what qualifies comes out without them.
        assertEquals(listOf("readme.txt"), LocalZipTransferExtraction.outputs(members) { !it.source && it.path == "readme.txt" }.map { it.path })
        assertTrue(members.filter { it.archives.isEmpty() }.none { it.supported })
        assertEquals("they need no private copy", 2L * members[1].size + members[3].size + members[1].size + members[2].size,
            LocalZipTransferExtraction.innerStaging(members, listOf(members[2])))
        // Each kind is opened only when that is on, and an unopened archive stays a file.
        for ((zips, inside) in listOf(true to false, false to true)) {
            val pack = sevenZip("a.zip" to zip(listOf("z.txt" to notes)).readBytes(), "b.rar" to "r.txt=1".toByteArray())
            val opened = root(LocalZipInnerSets.Set(LocalZipInnerSets.Kind.SEVEN_ZIP, listOf("p.7z")), listOf(pack), Sets(), zips, inside)
            assertEquals(if (zips) listOf("a.zip", "z.txt", "b.rar") else listOf("a.zip", "b.rar", "r.txt"), opened.drop(1).map { it.path })
        }
        // Two levels are opened below the archive itself, as below a ZIP. The time limit is for those levels only.
        val deep = sevenZip("1.7z" to sevenZip("2.7z" to sevenZip("3.7z" to sevenZip("end.txt" to notes))))
        val levels = root(LocalZipInnerSets.Set(LocalZipInnerSets.Kind.SEVEN_ZIP, listOf("0.7z")), listOf(deep), Sets())
        assertEquals(listOf("0.7z", "1.7z", "2.7z", "3.7z"), levels.map { it.path })
        assertTrue(levels.last().inner!!.problem!!.contains("too deeply"))
        var time = 0L
        val late = root(rar, volumes, Sets(), clock = { time.also { time += 11L * 60 * 1_000_000_000 } })
        assertEquals(listOf("Subs/subs.rar", "subs.rar", "readme.txt", "Subs/subs.r00"), late.map { it.path })
        assertTrue(late[1].inner!!.problem!!.contains("limit"))
        // Unlike an archive inside, one that does not open refuses the review.
        assertTrue(try { root(rar, volumes, Sets(refuse = true)); false } catch (refusal: LocalZipTransferExtraction.Refusal) {
            refusal.reason.startsWith("It may need a password") })
        assertTrue(LocalZipInnerSets.holds(listOf("a.rar" to 9L)) && !LocalZipInnerSets.holds(listOf("a.rar" to 9L), sets = false) &&
            !LocalZipInnerSets.holds(listOf("a.r07" to 9L, "b.txt" to 9L)) && LocalZipInnerSets.holds(listOf("a.zip" to 99L), sets = false))
    }

    private fun pack(vararg zips: File, password: String? = null): List<LocalZipTransferExtraction.Member> {
        val stage = LocalZipTransferExtraction.InnerStage { _, source ->
            folder.newFile().let { copy -> copy.writeBytes(source().use { it.readBytes() }); staged += copy.name
                LocalZipTransferExtraction.Held(copy, sha(copy.readBytes())) { staged -= copy.name } }
        }
        return LocalZipPack.withVolumes(zips.toList(), password?.toCharArray(), stage, io.github.gamesbyian.chunks.model.ZipPreflightLimits(
            maxEntries = 100, maxDeclaredBytes = 1L shl 30), { false }) { set, volumes ->
            LocalZipTransferExtraction.decodeRoot(set, volumes, null,
                LocalZipTransferExtraction.Nested(zips.sumOf { it.length() }, stage, Sets(), { 0L }, rooted = true)) { false }
        }
    }

    /** [bytes] as ZIP tools split them, in volume order with the .zip last. */
    private fun split(vararg entries: Pair<String, ByteArray>, password: String? = null): List<ByteArray> {
        val place = folder.newFolder()
        val sources = entries.map { (name, data) -> File(place, "in/$name").apply { parentFile!!.mkdirs(); writeBytes(data) } }
        val target = File(place, "s.zip")
        net.lingala.zip4j.ZipFile(target, password?.toCharArray()).createSplitZipFile(sources, net.lingala.zip4j.model.ZipParameters().apply {
            compressionMethod = net.lingala.zip4j.model.enums.CompressionMethod.STORE
            if (password != null) { isEncryptFiles = true; encryptionMethod = net.lingala.zip4j.model.enums.EncryptionMethod.AES }
        }, true, 65536L)
        val parts = place.listFiles()!!.filter { it.name.matches(Regex("s\\.z[0-9]+")) }.sortedBy { it.name } + target
        assertTrue("$parts", parts.size > 2)
        return parts.map { it.readBytes() }
    }

    private fun splitSet(parts: List<ByteArray>, name: String = "s") = LocalZipInnerSets.Set(LocalZipInnerSets.Kind.ZIP,
        parts.dropLast(1).indices.map { "$name.z%02d".format(it + 1) } + "$name.zip")

    @Test fun aSplitZipIsJoinedAndReadAsOneZipAtEveryLevel() {
        val big = ByteArray(150_000) { (it * 31 % 251).toByte() }
        val inside = zip(listOf("deep.txt" to notes)).readBytes()
        val parts = split("film.mkv" to big, "extra.zip" to inside, "a.txt" to notes)
        val set = splitSet(parts)
        // The transfer's own volumes.
        val members = root(set, parts, Sets())
        val listed = members.filterNot { it.source }.associate { it.path to it.sha256 }
        assertEquals(mapOf("film.mkv" to sha(big), "extra.zip" to sha(inside), "deep.txt" to sha(notes), "a.txt" to sha(notes)), listed)
        assertEquals(set.volumes, members.filter { it.source }.map { it.path })
        // A plain cut of one ordinary ZIP, as 7-Zip makes it, wherever it falls.
        val whole = zip(listOf("film.mkv" to big, "a.txt" to notes)).readBytes()
        for (at in listOf(1, 40, whole.size - 60, whole.size - 10)) {
            val cut = listOf(whole.copyOf(at), whole.copyOfRange(at, whole.size))
            assertEquals(listOf("film.mkv", "a.txt"), root(LocalZipInnerSets.Set(LocalZipInnerSets.Kind.ZIP, listOf("s.zip.001", "s.zip.002")),
                cut, Sets()).filterNot { it.source }.map { it.path })
        }
        // Inside another ZIP, with an ordinary neighbour. The last volume is never opened by itself.
        val outer = zip(set.volumes.zip(parts) + ("other.zip" to inside), stored = true)
        val nested = all(outer, sets = Sets())
        assertEquals(set.lead, nested.single { it.path == "s.zip" }.partOf)
        assertEquals(LocalZipTransferExtraction.Inner(3, null, set = set), nested.single { it.path == set.lead }.inner)
        assertEquals(listOf("film.mkv", "deep.txt", "a.txt", "deep.txt"), LocalZipTransferExtraction.outputs(nested) { it.supported }.map { it.path })
        // One volume in each of several ZIPs.
        assertEquals(listOf("film.mkv", "extra.zip", "deep.txt", "a.txt"), pack(*set.volumes.zip(parts).map { zip(listOf(it, "note.nfo" to notes)) }
            .toTypedArray()).filterNot { it.source }.map { it.path })
        assertTrue(staged.isEmpty())
    }

    @Test fun aDamagedOrIncompleteSplitZipStaysClosedAndIsNeverHalfSaved() {
        val parts = split("film.mkv" to ByteArray(150_000) { (it % 97).toByte() }, "a.txt" to notes)
        fun refused(volumes: List<ByteArray>) = try { root(splitSet(volumes), volumes, Sets()); null } catch (e: LocalZipTransferExtraction.Refusal) { e.reason }
        assertTrue(refused(parts.drop(1))!!.contains("missing or out of order"))
        assertTrue(refused(listOf(parts[1], parts[0]) + parts.drop(2)) != null)
        assertTrue(refused(parts.dropLast(1) + byteArrayOf(1, 2, 3))!!.contains("last volume"))
        assertTrue(refused(parts.toMutableList().also { it[1] = it[1].copyOf().also { bytes -> bytes[500] = (bytes[500] + 1).toByte() } })!!.contains("CRC"))
        val bad = parts.toMutableList().also { it[0] = it[0].copyOf(100) }
        val outer = zip(splitSet(bad).volumes.zip(bad) + ("b.txt" to notes), stored = true)
        val listed = all(outer, sets = Sets())
        assertTrue(listed.first { it.path == "s.z01" }.inner!!.problem != null)
        assertEquals("the end of a closed split ZIP is no file to keep", listOf("b.txt"),
            LocalZipTransferExtraction.outputs(listed) { it.supported }.map { it.path })
        // A password is asked for, and then opens it.
        val locked = split("film.mkv" to ByteArray(150_000), password = "secret")
        val protected = zip(splitSet(locked).volumes.zip(locked), stored = true)
        assertTrue(all(protected, sets = Sets()).first { it.path == "s.z01" }.inner!!.password)
        assertTrue(all(protected, "secret", sets = Sets()).any { it.path == "film.mkv" && it.locked })
        assertTrue(staged.isEmpty())
        val sets = { names: List<String> -> io.github.gamesbyian.chunks.model.SplitZip.sets(names) }
        assertEquals(listOf(listOf("d/A.z01", "d/A.z02", "d/A.zip")), sets(listOf("d/A.zip", "d/A.z02", "b.zip", "d/A.z01", "A.z01")))
        assertEquals(listOf(listOf("A.ZIP.001", "A.ZIP.002")), sets(listOf("A.ZIP.002", "A.ZIP.001")))
        assertEquals(emptyList<List<String>>(), sets(listOf("A.z01", "A.z03", "A.zip", "b.zip.001", "C.z01", "c.zip")))
    }

    @Test fun volumesSpreadOverSeveralZipsAreOpenedAsOneArchive() {
        val note = "file_id.diz" to notes
        val first = zip(listOf(note, "app.rar" to "setup.txt=one\nin".toByteArray()))
        val second = zip(listOf(note, "app.r00" to "ner.rar=read.txt=two\n".toByteArray()))
        val third = zip(listOf(note, "app.r01" to "movie.mkv=film".toByteArray(), "app.nfo" to notes))
        // The order of the ZIPs says nothing about the order of the volumes.
        val members = pack(third, first, second)
        assertEquals(listOf("app.rar", "app.rar › setup.txt", "app.rar › inner.rar", "app.rar › inner.rar › read.txt", "app.rar › movie.mkv",
            "app.r00", "app.r01"), members.map { it.shownPath })
        assertEquals("film".toByteArray().let(::sha), members.single { it.path == "movie.mkv" }.sha256)
        assertTrue(members.filter { it.archives.isEmpty() }.all { it.source && !it.supported })
        assertTrue("no private copy is left", staged.isEmpty())
        val seven = sevenZip("Film.mkv" to notes)
        assertEquals(listOf("f.7z.001", "Film.mkv", "f.7z.002"), pack(zip(listOf("f.7z.001" to seven.copyOf(50))),
            zip(listOf("f.7z.002" to seven.copyOfRange(50, seven.size)))).map { it.path })
    }

    @Test fun zipsThatAreNotOneWholeArchiveAreRefusedTogether() {
        fun refused(vararg zips: File) = try { pack(*zips); null } catch (refusal: LocalZipTransferExtraction.Refusal) { refusal.reason }
        val first = zip(listOf("app.rar" to "a.txt=1".toByteArray()))
        val third = zip(listOf("app.r01" to notes))
        assertEquals("a volume is missing", LocalZipPack.NOT_ONE, refused(first, third))
        assertEquals("a ZIP holds none of it", LocalZipPack.NOT_ONE, refused(first, zip(listOf("app.r00" to notes)), zip(listOf("b.txt" to notes))))
        assertEquals("two archives", LocalZipPack.NOT_ONE, refused(first, zip(listOf("other.rar" to notes))))
        assertEquals("one volume twice", LocalZipPack.NOT_ONE, refused(first, zip(listOf("app.r00" to notes)), zip(listOf("app.r00" to notes))))
        assertTrue(refused(first, zip(listOf("../app.r00" to notes)))!!.isNotEmpty())
        assertTrue(staged.isEmpty())
        fun part(vararg names: String) = LocalZipPack.holdsOnlyAPart(names.map { it to 9L })
        // a.zip holds the last volume, whose name alone says nothing; b.zip gives the set away.
        fun opens(vararg held: String) = LocalZipPack.worthOpening(held.indices.map {
            io.github.gamesbyian.chunks.engine.LocalTransferFile(it, "${'a' + it}.zip", 9, 9, true) }) { part(held[it.index]) }
        assertTrue(opens("film.zip", "film.z01", "film.z02"))
        assertTrue(opens("film.z01", "film.zip"))
        assertFalse(opens("notes.txt", "film.zip", "film.z01"))
        assertTrue(part("app.r03", "file_id.diz") && part("app.rar") && part("f.7z.002") && part("a.part2.rar"))
        assertTrue(!part("a.txt") && !part("app.rar", "app.r00") && !part("one.rar", "two.rar"))
        fun file(path: String) = io.github.gamesbyian.chunks.engine.LocalTransferFile(path.hashCode() and 0xffff, path, 30, 30, true)
        val zips = listOf("Pack/b.zip", "a.zip", "Pack/a.zip", "Pack/Sub/c.zip").map(::file)
        assertEquals(listOf("Pack/a.zip", "Pack/b.zip"), LocalZipPack.folder(zips, zips[0])!!.map { it.path })
        assertEquals("one ZIP alone is no pack", null, LocalZipPack.folder(zips, zips[1]))
    }

    @Test fun aSetThatStaysClosedNeverHidesItsNeighbours() {
        val text = "x".repeat(50).toByteArray()
        val outer = zip(listOf("locked.rar" to text, "open.txt" to text), stored = true)
        for (typed in listOf(null, "secret")) {
            val decoder = Sets(refuse = true)
            val members = all(outer, typed, sets = decoder)
            assertEquals(listOf("locked.rar", "open.txt"), members.map { it.path })
            assertTrue(members[0].inner!!.password)
            assertTrue(zipInsideText(members[0].inner!!).startsWith("A RAR archive inside this one. Not opened: "))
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
            override fun <T : Any> extract(set: LocalZipInnerSets.Set, volumes: List<LocalZipInnerSets.Copy>, password: CharArray?, budget: Long,
                                           cancelled: () -> Boolean, consume: (LocalArchiveOutputManifest.Manifest, java.io.InputStream) -> T?): T? =
                throw LocalZipTransferExtraction.Refusal("Busy.", temporary = true)
        }
        assertEquals("Not opened: Busy.", all(outer, sets = short)[0].inner!!.problem)
        val stage = LocalZipTransferExtraction.InnerStage { _, source ->
            folder.newFile().let { copy -> copy.writeBytes(source().use { it.readBytes() }); LocalZipTransferExtraction.Held(copy, sha(copy.readBytes())) {} }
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
