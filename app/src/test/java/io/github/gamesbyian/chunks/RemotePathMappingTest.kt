package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A plain directory as a [MappedTree], counting what was opened. */
internal class FileMappedTree(private val root: File?) : MappedTree {
    val opened = ArrayList<String>()
    var listings = 0
    override fun root() = root?.takeIf { it.isDirectory }?.let(::node)
    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
        listings++
        val files = File(folder.id).listFiles() ?: throw java.io.IOException("unlisted")
        val nodes = files.take(rowLimit).map { checkActive(); node(it) }
        return MappedTree.Listing(nodes, nodes.size, truncated = files.size > rowLimit)
    }
    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
        opened += file.name
        return File(file.id).inputStream().apply { channel.position(offset) }
    }
    private fun node(f: File) = MappedTree.Node(f.path, f.name, f.isDirectory, if (f.isDirectory) null else f.length(),
        f.toURI().toString(), null)
}

class RemotePathMappingTest {
    @get:Rule val temp = TemporaryFolder()

    private val random = Random(24)
    private fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)

    /** Two files whose pieces cross the file boundary, built by the production torrent writer. */
    private fun fixture(name: String = "Album"): Pair<TorrentMetainfoBuilder.Result, Map<String, ByteArray>> {
        val files = linkedMapOf("disc 1/one.flac" to bytes(40_000), "two.flac" to bytes(33_333))
        val result = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (path, b) -> TorrentMetainfoBuilder.Entry(path.split('/'), b.size.toLong()) { b.inputStream() } },
            pieceLength = 16 * 1024))
        return result to files
    }

    private fun write(dir: File, name: String, files: Map<String, ByteArray>) =
        files.forEach { (path, b) -> File(dir, "$name/$path").apply { parentFile!!.mkdirs() }.writeBytes(b) }

    @Test fun recoveryRanksOnlyDistinctAssignmentsAndPrefersExactPaths() = runBlocking {
        fun node(id: String, name: String, size: Long) = MappedTree.Node(id, name, false, size, id, null)
        val layout = listOf(listOf("disc", "track") to 53L, listOf("companion") to 71L)
        val candidates = listOf(
            node("/root/a-other", "renamed", 53),
            node("/root/other/track", "track", 53),
            node("/root/z/disc/track", "track", 53),
            node("/root/a/disc/track", "alias", 53),
            node("/root/unique", "companion", 71),
            node("/root/other/track", "duplicate", 53)
        )
        val choices = RecoveryMemberChoices(layout, candidates)
        assertEquals(listOf("/root/unique"), choices.unambiguousMembers().map { it.source.id })
        val attempts = mutableListOf<List<String>>()
        val result = choices.search { members ->
            attempts += members.map { it.source.id }
            false
        }
        assertEquals(listOf(
            "/root/z/disc/track", "/root/a/disc/track", "/root/other/track", "/root/a-other"
        ).map { listOf("/root/unique", it) }, attempts)
        assertTrue(result.matches.isEmpty() && !result.exhausted)
    }

    @Test fun recoveryKeepsReviewBudgetAndUniqueSourcesForALargeEqualSizeRoster() = runBlocking {
        val layout = (0 until 512).map { listOf("disc", "track-$it") to 53L }
        val candidates = layout.map { (path, size) ->
            val id = "/root/" + path.joinToString("/")
            MappedTree.Node(id, "reported alias", false, size, id, null)
        } + (0 until 2_000).map {
            val id = "/root/other/file-$it"
            MappedTree.Node(id, "file-$it", false, 53L, id, null)
        }
        var attempts = 0
        val result = RecoveryMemberChoices(layout, candidates.reversed()).search { members ->
            assertEquals(layout.size, members.map { it.source.id }.toSet().size)
            if (++attempts == 1) {
                assertEquals(layout.map { (path, _) -> "/root/" + path.joinToString("/") },
                    members.map { it.source.id })
            }
            false
        }
        assertEquals(64, attempts)
        assertTrue(result.matches.isEmpty() && result.exhausted)
    }

    private fun torrent(hash: String, total: Long, dir: String?, done: Long = total, state: ClientRunState = ClientRunState.SEEDING) =
        ClientTorrent(hash, "Album", state, total, done, 0, 0, dir)

    @Test fun aReviewedDefinitionDoesNotReuseAnyPreviousFileObservation() = runBlocking {
        val (built, files) = fixture()
        val root = temp.newFolder("candidate")
        write(root, "Album", files)
        val tree = FileMappedTree(root)
        val row = torrent(built.infoHashV1, built.totalBytes, "/downloads")
        val definition = requireNotNull(MappedPieces.V1Review.read(built.torrent, row.hash))
        suspend fun verify(hash: String) = RemotePathMapper.checkRecovery(
            "/downloads", tree, row.copy(hash = hash), definition, allPieces = true, current = { true }
        )
        assertTrue(verify(row.hash) is MappingCheck.Verified)
        val opened = tree.opened.size
        assertEquals(MappingCheck.Reason.METAINFO_MISMATCH, (verify("d".repeat(40)) as MappingCheck.Refused).reason)
        assertEquals(opened, tree.opened.size)
        File(root, "Album/two.flac").writeBytes(ByteArray(files.getValue("two.flac").size))
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, (verify(row.hash) as MappingCheck.Refused).reason)
        assertTrue(tree.opened.size > opened)
    }

    @Test fun recoveryReusesItsListingRootAndIndependentlyChecksEveryCandidate() = runBlocking {
        val root = temp.newFolder("recovery-share")
        val original = File(root, "original").apply { mkdir() }
        val decoy = File(root, "a-decoy").apply { mkdir() }
        val match = File(root, "b-match").apply { mkdir() }
        val name = "episode.bin"
        val payload = bytes(35_000)
        File(decoy, name).writeBytes(ByteArray(payload.size))
        File(match, name).writeBytes(payload)
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), payload.size.toLong()) { payload.inputStream() }),
            pieceLength = 16 * 1024))
        val roots = AtomicInteger()
        val backing = FileMappedTree(root)
        val tree = object : MappedTree by backing {
            override fun root(): MappedTree.Node? {
                roots.incrementAndGet()
                return backing.root()
            }
        }
        val binding = object : RemoteRecoveryBinding {
            override val engineName = "fixture"
            override val definition: suspend () -> ByteArray = { built.torrent }
            override suspend fun stopped(multiFile: Boolean, name: String) = RecoveryRegistration(original.path, false, "review")
            override suspend fun restore(old: RecoveryRegistration, folder: String, pieces: Int, missing: List<String>,
                                         start: Boolean, authorized: () -> Boolean, progress: (String) -> Unit):
                RemoteMovedFileRecovery.RestoreResult = error("Read-only search cannot restore a transfer")
        }
        val result = RemoteMovedFileRecovery(binding, built.infoHashV1, name, built.totalBytes, root.path, tree) { true }.search()
        assertEquals(match.path, result.plans.single().folder)
        assertEquals(3, result.plans.single().pieces)
        assertEquals("one discovery read plus the decoy screen, match screen and full byte proof", 4, roots.get())
        assertTrue(original.list().orEmpty().isEmpty())
    }

    @Test fun rootsMatchWholeSegmentsAndRefuseEscapes() {
        assertEquals("/downloads", RemotePaths.normalRoot("/downloads/"))
        assertNull("too wide", RemotePaths.normalRoot("/"))
        listOf("downloads", "/a/../b", "/a/./b", "/a//b", "/a\\b", "/a\u0000b", "").forEach {
            assertNull(it, RemotePaths.normalRoot(it))
        }
        assertEquals(listOf("tv", "show"), RemotePaths.below("/data", "/data/tv/show"))
        assertEquals(emptyList<String>(), RemotePaths.below("/data", "/data"))
        assertNull("a prefix of a name is not a parent", RemotePaths.below("/data", "/database/x"))
        assertNull("an escape below the root is refused", RemotePaths.below("/data", "/data/../etc"))
        assertTrue(RemotePaths.contains("/data", "/data"))
        assertFalse(RemotePaths.containsDescendant("/data", "/data"))
        assertTrue(RemotePaths.containsDescendant("/data", "/data/folder"))
        for (path in listOf("/data//bad", "/data/./bad", "/data/..", "/data/", "/data/a\\b",
            "/data/" + "x".repeat(256), "/data/" + List(RemotePaths.MAX_SEGMENTS) { "x" }.joinToString("/"))) {
            assertFalse(path, RemotePaths.contains("/data", path))
            assertNull(path, RemotePaths.below("/data", path))
        }
        assertTrue(RemotePaths.overlaps("/data", "/data/tv"))
        assertTrue(!RemotePaths.overlaps("/data", "/database"))
    }

    @Test fun aMatchingFolderInAnotherNamespaceIsVerifiedByItsPieces() = runBlocking {
        val (fx, files) = fixture()
        // The client sees /downloads/music; this device reaches the same bytes under another name.
        val device = temp.newFolder("share")
        write(File(device, "music"), "Album", files)
        val tree = FileMappedTree(device)
        val check = RemotePathMapper.check("/downloads", tree, torrent(fx.infoHashV1, fx.totalBytes, "/downloads/music"), fx.torrent)
        check as MappingCheck.Verified
        assertEquals("first, last and each file's middle piece", 4, check.pieces)
        assertEquals(listOf("Album/disc 1/one.flac", "Album/two.flac"), check.files.map { it.path })
        assertEquals("the middle piece spans both files", setOf("one.flac", "two.flac"), tree.opened.toSet())
    }

    @Test fun selectedMemberHashesOnlyItsOwnBytesButRejectsBadSharedPiecesAndReplacements() = runBlocking {
        val (fx, files) = fixture()
        val device = temp.newFolder("member")
        write(device, "Album", files)
        val tree = FileMappedTree(device)
        val row = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        val sample = RemotePathMapper.check("/downloads", tree, row, fx.torrent) as MappingCheck.Verified
        suspend fun verify(file: MappingCheck.Found, active: Boolean = true) =
            RemotePathMapper.check("/downloads", tree, row, fx.torrent, selected = file, current = { active })
        for ((i, file) in sample.files.withIndex()) {
            val result = verify(file) as MappingCheck.Verified
            assertEquals(3, result.pieces)
            assertEquals(file.copy(payloadSha256 = io.github.gamesbyian.chunks.storage.sha256(files.values.elementAt(i))),
                result.files.single().copy(checkedBytes = file.checkedBytes))
        }
        val first = sample.files.first()
        tree.opened.clear()
        assertTrue(verify(first.copy(node = first.node.copy(id = "new"))) is MappingCheck.Refused)
        assertTrue(verify(first, false) is MappingCheck.Refused)
        assertTrue(tree.opened.isEmpty())
        val sibling = files.getValue("two.flac").clone()
        sibling[0] = (sibling[0].toInt() xor 1).toByte()
        File(device, "Album/two.flac").writeBytes(sibling)
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, (verify(first) as MappingCheck.Refused).reason)
    }

    @Test fun largeMediaReadsOnlyRequestedWholePiecesAndNeverReturnsSharedEdges() = runBlocking {
        val device = temp.newFolder("large-video")
        val folder = File(device, "Set").also { check(it.mkdir()) }
        val lead = File(folder, "a.txt").also { it.writeText("first") }
        val width = 1024 * 1024
        val large = File(folder, "b.mp4")
        java.io.RandomAccessFile(large, "rw").use {
            it.setLength(RemotePathMapper.MAX_SAMPLE_BYTES + 321)
            it.write(byteArrayOf(10, 11))
            it.seek(width - lead.length() - 1)
            it.write(byteArrayOf(12, 13))
            it.seek(it.length() - 1)
            it.write(14)
        }
        val tail = File(folder, "c.txt").also { it.writeText("last") }
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Set",
            listOf(lead, large, tail).map { file ->
                TorrentMetainfoBuilder.Entry(listOf(file.name), file.length()) { file.inputStream() }
            }, pieceLength = width))
        val base = FileMappedTree(device)
        val row = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        val sample = RemotePathMapper.check("/downloads", base, row, fx.torrent) as MappingCheck.Verified
        val media = sample.files.single { it.node.name == "b.mp4" }
        assertNull(media.payloadSha256)
        val rule = RemotePathRule("/downloads", "content://fixture", RemotePathRule.Proof(fx.infoHashV1, 1, 3, 0))
        var active = true
        var requested = 0L
        val tree = object : MappedTree by base {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
                requested += length
                return base.open(file, offset, length)
            }
        }
        suspend fun open() = requireNotNull(RemotePathMapper.inspectionRanges(rule, "/downloads", tree, media) { active })
        val source = open()
        assertEquals(0L, requested)
        assertEquals(large.length(), source.size)
        assertTrue(source.read(0, 2).contentEquals(byteArrayOf(10, 11)))
        assertTrue(source.read(width - lead.length() - 1, 2).contentEquals(byteArrayOf(12, 13)))
        assertEquals(2L * width, requested)
        assertTrue(source.read(source.size - 1, 20).contentEquals(byteArrayOf(14)))
        assertEquals(2L * width + lead.length() + 321 + tail.length(), requested)
        tail.writeText("lost")
        assertTrue(runCatching { open().read(source.size - 1, 20) }.exceptionOrNull() is java.io.IOException)
        java.io.RandomAccessFile(large, "rw").use { it.seek(10L * width); it.write(1) }
        assertTrue(runCatching { source.read(10L * width + 1, 1) }.exceptionOrNull() is java.io.IOException)
        active = false
        assertTrue(runCatching { source.read(0, 2) }.exceptionOrNull() is java.io.IOException)
    }

    private fun typed(files: Map<String, ByteArray>, v2Only: Boolean, piece: Int = 16 * 1024): Pair<ByteArray, io.github.gamesbyian.chunks.model.TorrentIdentity> {
        val made = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("Album",
            files.map { (path, b) -> TorrentMetainfoBuilder.Entry(path.split('/'), b.size.toLong()) { b.inputStream() } },
            pieceLength = piece, hybrid = !v2Only), v2Only)
        return made.torrent to io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(made.torrent).identity
    }

    @Test fun v2AndHybridJobsAreProvenFileByFileAndReadBackExactly() = runBlocking {
        for (v2Only in listOf(true, false)) {
            val files = linkedMapOf("disc 1/one.flac" to bytes(40_000), "empty.txt" to ByteArray(0),
                "three.flac" to bytes(16 * 1024), "two.flac" to bytes(2_100_001))
            val (metainfo, id) = typed(files, v2Only)
            val device = temp.newFolder("typed-$v2Only")
            write(device, "Album", files)
            val tree = FileMappedTree(device)
            val row = torrent(requireNotNull(id.v2).take(40), files.values.sumOf { it.size.toLong() }, "/downloads")
            suspend fun check(all: Boolean = false, selected: MappingCheck.Found? = null, identity: io.github.gamesbyian.chunks.model.TorrentIdentity? = id) =
                RemotePathMapper.check("/downloads", tree, row, metainfo, allPieces = all, selected = selected, registered = identity)
            val sample = check() as MappingCheck.Verified
            assertEquals(files.keys.map { "Album/$it" }.toSet(), sample.files.map { it.path }.toSet())
            // The client's shortened name for the job is never enough.
            assertEquals(MappingCheck.Reason.METAINFO_MISMATCH, (check(identity = null) as MappingCheck.Refused).reason)
            assertEquals(MappingCheck.Reason.METAINFO_MISMATCH,
                (check(identity = id.copy(v2 = id.v2!!.take(40) + "0".repeat(24))) as MappingCheck.Refused).reason)
            val full = check(all = true) as MappingCheck.Verified
            assertEquals(3 + 1 + 129, full.pieces)
            for (file in full.files) {
                val expected = files.getValue(file.path.removePrefix("Album/"))
                assertEquals(MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }, file.payloadSha256)
                val source = requireNotNull(file.checkedBytes)(tree) { true }
                val read = java.io.ByteArrayOutputStream()
                while (read.size() < expected.size) read.write(source.read(read.size().toLong(), 700_001))
                assertTrue(file.path, read.toByteArray().contentEquals(expected))
            }
            val two = sample.files.single { it.path == "Album/two.flac" }
            assertEquals(129, (check(selected = two) as MappingCheck.Verified).pieces)
            // One changed byte outside every sampled piece fails its own file, and only its own file.
            java.io.RandomAccessFile(File(device, "Album/two.flac"), "rw").use { it.seek(500_000); val b = it.read(); it.seek(500_000); it.write(b xor 1) }
            assertEquals(MappingCheck.Reason.HASH_DIFFERS, (check(all = true) as MappingCheck.Refused).reason)
            assertEquals(MappingCheck.Reason.HASH_DIFFERS, (check(selected = two) as MappingCheck.Refused).reason)
            val one = sample.files.single { it.path == "Album/disc 1/one.flac" }
            assertTrue(check(selected = one) is MappingCheck.Verified)
            assertTrue(runCatching { two.checkedBytes!!(tree) { true }.read(499_990, 100) }.exceptionOrNull() is java.io.IOException)
        }
    }

    private fun listed(files: Map<String, ByteArray>, done: Set<String>, name: (String) -> String = { "Album/$it" }) =
        files.entries.mapIndexed { index, (path, b) -> io.github.gamesbyian.chunks.rpc.ClientFile(index, name(path), b.size.toLong(),
            if (path in done) b.size.toLong() else 5L, io.github.gamesbyian.chunks.rpc.ClientFilePriority.NORMAL) }

    @Test fun oneFinishedFileOfAPackIsFoundAndItsSharedEndsAreDisclosed() = runBlocking {
        val files = linkedMapOf("e1.mkv" to bytes(50_000), "e2.mkv" to bytes(100_000), "e3.mkv" to bytes(50_000), "note.txt" to bytes(40))
        val row = { hash: String -> torrent(hash, files.values.sumOf { it.size.toLong() }, "/data", done = 100_020, state = ClientRunState.DOWNLOADING) }
        val v1 = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Album",
            files.map { (path, b) -> TorrentMetainfoBuilder.Entry(listOf(path), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024))
        val dir = temp.newFolder("pack")
        write(dir, "Album", mapOf("e2.mkv" to files.getValue("e2.mkv"), "note.txt" to files.getValue("note.txt")))
        val tree = FileMappedTree(dir)
        val only = setOf("e2.mkv", "note.txt")
        suspend fun check(list: List<io.github.gamesbyian.chunks.rpc.ClientFile>?, all: Boolean = false, selected: MappingCheck.Found? = null) =
            RemotePathMapper.check("/data", tree, row(v1.infoHashV1), v1.torrent, allPieces = all, selected = selected, files = list)
        val found = check(listed(files, only)) as MappingCheck.Verified
        // The note shares its only piece with a missing file, so nothing here can prove it.
        assertEquals(listOf("Album/e2.mkv"), found.files.map { it.path })
        assertEquals(3, found.others)
        val file = found.files.single()
        // 50,000 is 848 bytes into piece 3, and 150,000 ends 2,544 bytes into piece 9.
        assertEquals((4 * 16_384 - 50_000L) + (150_000L - 9 * 16_384), file.unproven)
        val expected = files.getValue("e2.mkv")
        fun read() = requireNotNull(file.checkedBytes)(tree) { true }.read(0, expected.size)
        assertTrue(read().contentEquals(expected))
        // The middle is always checked; only the disclosed ends pass unchecked.
        val onDisk = File(dir, "Album/e2.mkv")
        onDisk.writeBytes(expected.copyOf().also { it[60_000]++ })
        assertTrue(runCatching { read() }.isFailure)
        onDisk.writeBytes(expected)
        fun reason(check: MappingCheck) = (check as MappingCheck.Refused).reason
        assertEquals(MappingCheck.Reason.SOME_FILES, reason(check(listed(files, only), all = true)))
        assertEquals(MappingCheck.Reason.SOME_FILES, reason(check(listed(files, only), selected = file)))
        assertEquals(MappingCheck.Reason.NOT_COMPLETE, reason(check(listed(files, emptySet()))))
        assertEquals(MappingCheck.Reason.NOT_COMPLETE, reason(check(null)))
        assertEquals(MappingCheck.Reason.SOME_FILES, reason(check(listed(files, setOf("note.txt")))))
        // The client says it is finished, but it is not here.
        assertEquals(MappingCheck.Reason.MISSING, reason(check(listed(files, only + "e1.mkv"))))
        onDisk.writeBytes(ByteArray(expected.size))
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, reason(check(listed(files, only))))
        onDisk.writeBytes(expected)
        // Two finished neighbours prove the piece they share.
        write(dir, "Album", mapOf("e1.mkv" to files.getValue("e1.mkv")))
        val two = check(listed(files, setOf("e1.mkv", "e2.mkv"))) as MappingCheck.Verified
        assertEquals(listOf(0L, 150_000L - 9 * 16_384), two.files.map { it.unproven })
        assertTrue(check(listed(files, setOf("e1.mkv", "e2.mkv")), selected = two.files.first()) is MappingCheck.Verified)

        // v2 files never share a piece, so even the small one is proven.
        val (typed, id) = typed(files, v2Only = true)
        val v2 = RemotePathMapper.check("/data", tree, row(requireNotNull(id.v2).take(40)), typed, registered = id, files = listed(files, only))
        assertEquals(listOf("Album/e2.mkv" to 0L, "Album/note.txt" to 0L), (v2 as MappingCheck.Verified).files.map { it.path to it.unproven })
    }

    @Test fun filesRenamedOnTheClientAreFoundUnderTheirPresentNames() = runBlocking {
        val (fx, files) = fixture()
        val row = torrent(fx.infoHashV1, fx.totalBytes, "/data")
        suspend fun check(dir: File, list: List<io.github.gamesbyian.chunks.rpc.ClientFile>) =
            RemotePathMapper.check("/data", FileMappedTree(dir), row, fx.torrent, allPieces = true, files = list)
        val renamed = temp.newFolder("renamed")
        files.forEach { (path, b) -> File(renamed, "Record/new ${path.substringAfterLast('/')}").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        val present = listed(files, files.keys) { "Record/new ${it.substringAfterLast('/')}" }
        assertEquals(listOf("Record/new one.flac", "Record/new two.flac"), (check(renamed, present) as MappingCheck.Verified).files.map { it.path })
        // Names that a client reports whole, or without the torrent's own folder, are the same files.
        val plain = temp.newFolder("plain")
        write(plain, "Album", files)
        for (name in listOf<(String) -> String>({ it }, { "/data/Album/$it" }))
            assertEquals(files.keys.map { "Album/$it" }, (check(plain, listed(files, files.keys, name)) as MappingCheck.Verified).files.map { it.path })
        assertEquals(MappingCheck.Reason.METAINFO_MISMATCH,
            (check(plain, listed(files, files.keys) { "../$it" }) as MappingCheck.Refused).reason)
    }

    @Test fun aPieceTooLargeToHoldIsProvenOnceThenEveryBlockIsCheckedAgain() = runBlocking {
        val width = 32 * 1024 * 1024
        val lead = bytes(5)
        val big = ByteArray(width + 1_500_000).also(random::nextBytes)
        val sha = MessageDigest.getInstance("SHA-1")
        val whole = lead + big
        val hashes = sha.digest(whole.copyOf(width)) + sha.digest(whole.copyOfRange(width, whole.size))
        val metainfo = "d4:infod5:filesld6:lengthi5e4:pathl5:a.txteed6:lengthi${big.size}e4:pathl5:b.mp4eee4:name5:Album12:piece lengthi${width}e6:pieces40:".toByteArray() + hashes + "ee".toByteArray()
        val device = temp.newFolder("huge-pieces")
        write(device, "Album", mapOf("a.txt" to lead, "b.mp4" to big))
        val hash = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(metainfo).infoHashV1
        val base = FileMappedTree(device)
        var requested = 0L
        val tree = object : MappedTree by base {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
                requested += length
                return base.open(file, offset, length)
            }
        }
        val check = RemotePathMapper.check("/downloads", tree, torrent(hash, whole.size.toLong(), "/downloads"), metainfo) as MappingCheck.Verified
        val source = requireNotNull(check.files.single { it.path == "Album/b.mp4" }.checkedBytes)(tree) { true }
        requested = 0
        assertTrue(source.read(0, 900_000).contentEquals(big.copyOf(900_000)))
        assertEquals("the whole piece once, then one block", width + 1024L * 1024, requested)
        assertTrue(source.read(10_000_000, 1_500_000).contentEquals(big.copyOfRange(10_000_000, 11_500_000)))
        assertTrue("the piece is not read again", requested < width + 4L * 1024 * 1024)
        assertTrue(source.read(width - 100L, 200).contentEquals(big.copyOfRange(width - 100, width + 100)))
        assertTrue(source.read(source.size - 10, 50).contentEquals(big.copyOfRange(big.size - 10, big.size)))
        java.io.RandomAccessFile(File(device, "Album/b.mp4"), "rw").use { it.seek(20_000_000); val b = it.read(); it.seek(20_000_000); it.write(b xor 1) }
        assertTrue("changed after the pass", runCatching { source.read(20_000_000, 10) }.exceptionOrNull() is java.io.IOException)
        val again = requireNotNull(check.files.single { it.path == "Album/b.mp4" }.checkedBytes)(tree) { true }
        assertTrue("a bad piece supplies nothing", runCatching { again.read(0, 10) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun smallMemberOfLargeTorrentReadsOnlyItsCoveringPiece() = runBlocking {
        val device = temp.newFolder("large")
        val folder = File(device, "Set").also { check(it.mkdir()) }
        val large = File(folder, "a.bin")
        java.io.RandomAccessFile(large, "rw").use { it.setLength(RemotePathMapper.MAX_SAMPLE_BYTES + 321) }
        val tail = File(folder, "b.txt").also { it.writeText("verified") }
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Set",
            listOf(large, tail).map { file ->
                TorrentMetainfoBuilder.Entry(listOf(file.name), file.length()) { file.inputStream() }
            }, pieceLength = 1024 * 1024))
        val base = FileMappedTree(device)
        val row = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        val full = RemotePathMapper.check("/downloads", base, row, fx.torrent, allPieces = true)
        assertEquals(MappingCheck.Reason.READ_LIMIT, (full as MappingCheck.Refused).reason)
        val sample = RemotePathMapper.check("/downloads", base, row, fx.torrent) as MappingCheck.Verified
        var requested = 0L
        val tree = object : MappedTree by base {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
                requested += length
                return base.open(file, offset, length)
            }
        }
        val small = sample.files.single { it.node.name == "b.txt" }
        val result = RemotePathMapper.check("/downloads", tree, row, fx.torrent, selected = small) as MappingCheck.Verified
        assertEquals(1, result.pieces)
        assertEquals(321L + tail.length(), requested)
        assertEquals(io.github.gamesbyian.chunks.storage.sha256(tail.readBytes()), result.files.single().payloadSha256)
    }

    @Test fun fullCheckReadsEachDocumentOnceAndFindsDamageOutsideTheSample() = runBlocking {
        val (fx, files) = fixture()
        val device = temp.newFolder("checked")
        write(device, "Album", files)
        val tree = FileMappedTree(device)
        val row = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        suspend fun checkAll() = RemotePathMapper.check("/downloads", tree, row, fx.torrent, allPieces = true)
        val full = checkAll() as MappingCheck.Verified
        assertEquals(5, full.pieces)
        assertEquals(files.values.map { io.github.gamesbyian.chunks.storage.sha256(it) }, full.files.map { it.payloadSha256 })
        assertEquals(listOf("one.flac", "two.flac"), tree.opened)
        // Piece 2 crosses the file boundary. The sample covers only 0, 1, 3 and 4.
        val changed = files.getValue("two.flac").clone()
        changed[0] = (changed[0].toInt() xor 1).toByte()
        File(device, "Album/two.flac").writeBytes(changed)
        val sample = RemotePathMapper.check("/downloads", tree, row, fx.torrent) as MappingCheck.Verified
        assertTrue(sample.files.all { it.payloadSha256 == null })
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, (checkAll() as MappingCheck.Refused).reason)
    }

    @Test fun theSameNamesWithOtherBytesAreNeverTheSameFolder() = runBlocking {
        val (fx, files) = fixture()
        val decoy = temp.newFolder("decoy")
        write(decoy, "Album", files.mapValues { (_, b) -> b.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } })
        val check = RemotePathMapper.check("/downloads", FileMappedTree(decoy), torrent(fx.infoHashV1, fx.totalBytes, "/downloads"), fx.torrent)
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, (check as MappingCheck.Refused).reason)
        // Only the second file differs, everywhere but the pieces it shares with the first.
        val half = temp.newFolder("half")
        write(half, "Album", files + ("two.flac" to bytes(33_333)))
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, (RemotePathMapper.check("/downloads", FileMappedTree(half),
            torrent(fx.infoHashV1, fx.totalBytes, "/downloads"), fx.torrent) as MappingCheck.Refused).reason)
    }

    @Test fun incompleteProviderInventoryCannotProveAFolderEvenWhenTheMatchingNamesAreVisible() = runBlocking {
        val (fx, files) = fixture()
        val device = temp.newFolder("large listing")
        write(device, "Album", files)
        val base = FileMappedTree(device)
        val budgets = mutableListOf<Int>()
        val provider = object : MappedTree by base {
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
                budgets += rowLimit
                val listing = base.children(folder, rowLimit, checkActive)
                return if (folder.id == device.path)
                    listing.copy(rows = RemotePathMapper.MAX_PROVIDER_ROWS - 1)
                else listing
            }
        }
        val result = RemotePathMapper.check("/downloads", provider,
            torrent(fx.infoHashV1, fx.totalBytes, "/downloads"), fx.torrent) as MappingCheck.Refused
        assertEquals(MappingCheck.Reason.READ_LIMIT, result.reason)
        assertEquals(listOf(RemotePathMapper.MAX_PROVIDER_ROWS, 1), budgets)
        assertTrue(base.opened.isEmpty())
    }

    @Test fun timeoutAndCancellationKeepHeldProviderDirectoriesFromAdmittingMoreCallsOrPublishing() = runBlocking {
        val (fx, files) = fixture()
        val device = temp.newFolder("held provider")
        write(device, "Album", files)
        val job = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        val started = CountDownLatch(2)
        val released = CountDownLatch(1)
        val finished = CountDownLatch(2)
        val payloadOpens = AtomicInteger(0)
        fun held(blocksRoot: Boolean): MappedTree {
            val filesOnDisk = FileMappedTree(device)
            fun waitForRelease() {
                started.countDown()
                check(released.await(8, TimeUnit.SECONDS))
                finished.countDown()
            }
            return object : MappedTree by filesOnDisk {
                override fun root(): MappedTree.Node? {
                    if (blocksRoot) waitForRelease()
                    return filesOnDisk.root()
                }
                override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
                    if (!blocksRoot && folder.id == device.path) waitForRelease()
                    return filesOnDisk.children(folder, rowLimit, checkActive)
                }
                override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
                    payloadOpens.incrementAndGet()
                    return filesOnDisk.open(file, offset, length)
                }
            }
        }
        val root = async(Dispatchers.Default) {
            RemotePathMapper.check("/downloads", held(blocksRoot = true), job, fx.torrent)
        }
        val listing = async(Dispatchers.Default) {
            RemotePathMapper.check("/downloads", held(blocksRoot = false), job, fx.torrent, directoryBudgetMillis = 2_000)
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            root.cancelAndJoin()
            assertEquals(MappingCheck.Refused(MappingCheck.Reason.DIRECTORY_TIMEOUT), withTimeout(4_000) { listing.await() })
            val next = RemotePathMapper.check("/downloads", FileMappedTree(device), job, fx.torrent)
            assertEquals(MappingCheck.Refused(MappingCheck.Reason.DIRECTORY_BUSY), next)
        } finally {
            released.countDown()
        }
        assertTrue(finished.await(3, TimeUnit.SECONDS))
        withTimeout(3_000) {
            var fresh = RemotePathMapper.check("/downloads", FileMappedTree(device), job, fx.torrent)
            while (fresh == MappingCheck.Refused(MappingCheck.Reason.DIRECTORY_BUSY)) {
                delay(10)
                fresh = RemotePathMapper.check("/downloads", FileMappedTree(device), job, fx.torrent)
            }
            assertTrue(fresh is MappingCheck.Verified)
        }
        assertEquals(0, payloadOpens.get())
    }

    @Test fun seekableRangesStillVerifyWhenAStreamingProviderWouldExceedItsDiscardBudget() = runBlocking {
        val device = temp.newFolder("streams")
        val file = File(device, "large.bin")
        file.outputStream().use { output ->
            val chunk = bytes(1024 * 1024)
            repeat(20) {
                chunk[0] = it.toByte()
                output.write(chunk)
            }
            output.write(42)
        }
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("large.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("large.bin"), file.length()) { file.inputStream() }),
            pieceLength = 1024 * 1024))
        val t = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        val base = FileMappedTree(device)
        val direct = RemotePathMapper.check("/downloads", base, t, fx.torrent) as MappingCheck.Verified
        assertEquals(3, direct.pieces)
        base.opened.clear()
        val streaming = object : MappedTree by base {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
                if (offset != 0L) throw MappedTree.NonSeekable()
                return base.open(file, offset, length)
            }
        }
        val refused = RemotePathMapper.check("/downloads", streaming, t, fx.torrent) as MappingCheck.Refused
        assertEquals(MappingCheck.Reason.READ_LIMIT, refused.reason)
        assertEquals(listOf("large.bin", "large.bin"), base.opened)
    }

    @Test fun eachRefusalNamesWhatToCheckAndReadsNothingItNeedNot() = runBlocking {
        val (fx, files) = fixture()
        val ok = temp.newFolder("ok"); write(ok, "Album", files)
        fun reason(c: MappingCheck) = (c as MappingCheck.Refused).reason
        val t = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")

        val untouched = FileMappedTree(ok)
        assertEquals(MappingCheck.Reason.NOT_UNDER_ROOT,
            reason(RemotePathMapper.check("/downloads", untouched, torrent(fx.infoHashV1, fx.totalBytes, "/downloadsX"), fx.torrent)))
        assertEquals(MappingCheck.Reason.NOT_COMPLETE,
            reason(RemotePathMapper.check("/downloads", untouched, torrent(fx.infoHashV1, fx.totalBytes, "/downloads", done = 1), fx.torrent)))
        assertEquals(MappingCheck.Reason.NOT_COMPLETE, reason(RemotePathMapper.check("/downloads", untouched,
            torrent(fx.infoHashV1, fx.totalBytes, "/downloads", state = ClientRunState.CHECKING), fx.torrent)))
        assertEquals(MappingCheck.Reason.NO_METAINFO, reason(RemotePathMapper.check("/downloads", untouched, t, null)))
        val other = fixture("Other").first
        assertEquals("another torrent's metainfo is not this transfer's", MappingCheck.Reason.METAINFO_MISMATCH,
            reason(RemotePathMapper.check("/downloads", untouched, t, other.torrent)))
        assertEquals(MappingCheck.Reason.BAD_ROOT, reason(RemotePathMapper.check("/", untouched, t, fx.torrent)))
        assertEquals(MappingCheck.Reason.FOLDER_UNAVAILABLE,
            reason(RemotePathMapper.check("/downloads", FileMappedTree(null), t, fx.torrent)))
        assertEquals("nothing was listed or opened before the cheap checks passed", 0, untouched.listings)
        assertTrue(untouched.opened.isEmpty())

        val cased = temp.newFolder("cased"); write(cased, "album", files)
        val casedCheck = RemotePathMapper.check("/downloads", FileMappedTree(cased), t, fx.torrent) as MappingCheck.Refused
        assertEquals(MappingCheck.Reason.ONLY_DIFFERENT_CASE, casedCheck.reason)
        assertEquals("Album", casedCheck.detail)

        val short = temp.newFolder("short"); write(short, "Album", files)
        File(short, "Album/two.flac").writeBytes(files.getValue("two.flac").copyOf(100))
        val shortTree = FileMappedTree(short)
        assertEquals(MappingCheck.Reason.SIZE_DIFFERS, reason(RemotePathMapper.check("/downloads", shortTree, t, fx.torrent)))
        assertTrue("a size mismatch is found before any byte is read", shortTree.opened.isEmpty())

        val missing = temp.newFolder("missing"); write(missing, "Album", files); File(missing, "Album/disc 1/one.flac").delete()
        val gone = RemotePathMapper.check("/downloads", FileMappedTree(missing), t, fx.torrent) as MappingCheck.Refused
        assertEquals(MappingCheck.Reason.MISSING, gone.reason); assertEquals("Album/disc 1/one.flac", gone.detail)

        val wrongKind = temp.newFolder("kind"); write(wrongKind, "Album", files)
        File(wrongKind, "Album/two.flac").delete(); File(wrongKind, "Album/two.flac").mkdirs()
        assertEquals("a folder where a file belongs is not the file", MappingCheck.Reason.MISSING,
            reason(RemotePathMapper.check("/downloads", FileMappedTree(wrongKind), t, fx.torrent)))
    }

    @Test fun paddingFilesAreZerosAndAreNeverLookedFor() = runBlocking {
        val a = bytes(10_000); val b = bytes(9_000)
        val pieceLength = 16 * 1024
        val pad = pieceLength - a.size
        val stream = a + ByteArray(pad) + b
        val pieces = ByteArrayOutputStream()
        var at = 0
        while (at < stream.size) {
            pieces.write(MessageDigest.getInstance("SHA-1").digest(stream.copyOfRange(at, minOf(stream.size, at + pieceLength))))
            at += pieceLength
        }
        fun s(v: String) = "${v.toByteArray().size}:$v".toByteArray()
        val info = ByteArrayOutputStream().apply {
            write("d5:filesl".toByteArray())
            write("d6:lengthi${a.size}e4:pathl".toByteArray()); write(s("a.bin")); write("ee".toByteArray())
            write("d4:attr1:p6:lengthi${pad}e4:pathl".toByteArray()); write(s(".pad")); write(s("$pad")); write("ee".toByteArray())
            write("d6:lengthi${b.size}e4:pathl".toByteArray()); write(s("b.bin")); write("ee".toByteArray())
            write("e4:name".toByteArray()); write(s("Padded"))
            write("12:piece lengthi${pieceLength}e6:pieces${pieces.size()}:".toByteArray()); write(pieces.toByteArray())
            write("e".toByteArray())
        }.toByteArray()
        val metainfo = "d4:info".toByteArray() + info + "e".toByteArray()
        val hash = MessageDigest.getInstance("SHA-1").digest(info).joinToString("") { "%02x".format(it.toInt() and 255) }
        val dir = temp.newFolder("padded")
        File(dir, "Padded").mkdirs(); File(dir, "Padded/a.bin").writeBytes(a); File(dir, "Padded/b.bin").writeBytes(b)
        val tree = FileMappedTree(dir)
        val check = RemotePathMapper.check("/srv", tree, torrent(hash, stream.size.toLong(), "/srv"), metainfo)
        check as MappingCheck.Verified
        assertEquals(listOf("Padded/a.bin", "Padded/b.bin"), check.files.map { it.path })
        val full = RemotePathMapper.check("/srv", tree, torrent(hash, stream.size.toLong(), "/srv"), metainfo,
            allPieces = true) as MappingCheck.Verified
        assertEquals(listOf(a, b).map { io.github.gamesbyian.chunks.storage.sha256(it) }, full.files.map { it.payloadSha256 })
        assertTrue(".pad" !in tree.opened)
    }

    @Test fun verifiedMediaSeeksAcrossBlocksAndRejectsChangedShortOrRevokedReads() = runBlocking {
        val dir = temp.newFolder("ranges")
        val data = bytes(RemotePathMapper.SNAPSHOT_BYTES + 123)
        val layout = mapOf("one.txt" to bytes(93), "two.mp4" to data)
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Album",
            layout.map { (path, b) -> TorrentMetainfoBuilder.Entry(listOf(path), b.size.toLong()) { b.inputStream() } },
            pieceLength = 16384))
        write(dir, "Album", layout)
        val tree = FileMappedTree(dir)
        val row = torrent(fx.infoHashV1, fx.totalBytes, "/downloads")
        val rule = RemotePathRule("/downloads", "content://fixture", RemotePathRule.Proof(fx.infoHashV1, 1, 2, 0))
        val sample = RemotePathMapper.check("/downloads", tree, row, fx.torrent) as MappingCheck.Verified
        val selected = sample.files.single { it.path.endsWith("two.mp4") }
        assertNull(RemotePathMapper.inspectionRanges(rule, "/downloads", tree, selected) { true })
        val full = RemotePathMapper.check("/downloads", tree, row, fx.torrent, selected = selected) as MappingCheck.Verified
        var active = true
        tree.opened.clear()
        val media = requireNotNull(RemotePathMapper.inspectionRanges(rule, "/downloads", tree, full.files.single()) { active })
        assertTrue(tree.opened.isEmpty())
        val middle = 4 * 1024 * 1024 - 8
        val expected = data.copyOfRange(middle, middle + 16)
        assertTrue(media.read(middle.toLong(), 16).contentEquals(expected))
        assertTrue(media.read(middle.toLong(), 16).contentEquals(expected))
        assertEquals(2, tree.opened.size)
        assertTrue(media.read(media.size - 5, 10).contentEquals(data.takeLast(5).toByteArray()))
        assertTrue(media.read(media.size, 1).isEmpty())
        val path = File(dir, "Album/two.mp4")
        data[0] = data[0].inc()
        path.writeBytes(data)
        assertTrue(runCatching { media.read(1, 1) }.exceptionOrNull() is java.io.IOException)
        path.writeBytes(byteArrayOf())
        assertTrue(runCatching { media.read(300000, 1) }.exceptionOrNull() is java.io.IOException)
        active = false
        assertTrue(runCatching { media.read(middle.toLong(), 1) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun aCheckedPictureIsReadWholeAndOnlyWhileItStillMatches() = runBlocking {
        val dir = temp.newFolder("pictures")
        val file = File(dir, "cover.jpg")
        val data = ByteArray(PicturePreview.MAX_BYTES).also { java.util.Random(4).nextBytes(it) }
        file.writeBytes(data)
        val rule = RemotePathRule("/data", "content://x", RemotePathRule.Proof("a".repeat(40), 3, 1, 0))
        val tree = FileMappedTree(dir)
        val node = requireNotNull(RemotePathMapper.locate(rule, tree, "/data/cover.jpg"))
        val found = MappingCheck.Found("cover.jpg", node, io.github.gamesbyian.chunks.storage.sha256(data))
        suspend fun read() = RemotePathMapper.inspectionSnapshot(rule, "/data", tree, found) { true }
        assertTrue(data.contentEquals(requireNotNull(read()).read(0, data.size)))
        file.writeBytes(data.also { it[5_000_000]++ })
        assertNull(read())
    }

    @Test fun largeInspectionMatchesMiddleBytesAndParsesAnAbsoluteTailWithoutSplicing() = runBlocking {
        val dir = temp.newFolder("windows")
        val file = File(dir, "video.mp4")
        val length = RemotePathMapper.SNAPSHOT_BYTES + 31337
        val data = java.nio.ByteBuffer.allocate(length).apply {
            putInt(length - 36).put("mdat".toByteArray())
            position(length - 36)
            putInt(36).put("moov".toByteArray()).putInt(28).put("mvhd".toByteArray())
            put(ByteArray(12)).putInt(1000).putInt(12345)
        }.array()
        file.writeBytes(data)
        val rule = RemotePathRule("/data", "content://x", RemotePathRule.Proof("a".repeat(40), 3, 1, 0))
        val tree = FileMappedTree(dir)
        val node = requireNotNull(RemotePathMapper.locate(rule, tree, "/data/video.mp4"))
        val found = MappingCheck.Found("video.mp4", node, io.github.gamesbyian.chunks.storage.sha256(data))
        suspend fun read() = RemotePathMapper.inspectionSnapshot(rule, "/data", tree, found) { true }
        val snapshot = requireNotNull(read())
        assertEquals(length.toLong(), snapshot.size)
        assertEquals(12345L, io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector.inspect(snapshot)?.durationMs)
        assertTrue(runCatching { snapshot.read(4194303L, 2) }.exceptionOrNull() is java.io.IOException)
        assertEquals(1, tree.opened.size)
        data[length / 2] = 1
        file.writeBytes(data)
        assertNull(read())
        assertNull(RemotePathMapper.inspectionSnapshot(rule, "/data", tree, found.copy(payloadSha256 = null)) { true })
        assertEquals(2, tree.opened.size)
    }

    @Test fun locateUsesExactNamesUnderTheRuleOnly() {
        val dir = temp.newFolder("loc"); File(dir, "tv/Show").mkdirs(); File(dir, "tv/Show/e1.mkv").writeText("x")
        val rule = RemotePathRule("/data", "content://x", RemotePathRule.Proof("a".repeat(40), 3, 1, 0))
        val tree = FileMappedTree(dir)
        assertEquals("e1.mkv", RemotePathMapper.locate(rule, tree, "/data/tv/Show/e1.mkv")?.name)
        assertNull(RemotePathMapper.locate(rule, tree, "/data/tv/show/e1.mkv"))
        assertNull(RemotePathMapper.locate(rule, tree, "/database/tv/Show/e1.mkv"))
        assertNull(RemotePathMapper.locate(rule, tree, "/data/tv/../tv/Show/e1.mkv"))
    }
}
