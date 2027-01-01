package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.RecoveryRanking
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import io.github.gamesbyian.chunks.storage.SftpReadTree
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The disposable daemon exposes an authenticated exact ruTorrent Source route and a pinned SFTP account. */
class RemoteMovedFileRecoveryInteropTest {
    private fun env(key: String) = System.getenv("CHUNKS_RECOVERY_FIXTURE_$key").orEmpty()

    @Test fun findsMovedFolderRefusesSameSizedDecoyAndVerifiesBeforeResuming() = recoverAndObserve(start = true)

    @Test fun restoresAndVerifiesWithoutStartingWhenRequested() = recoverAndObserve(start = false)

    @Test fun copiesRenamedMemberAndPreservesIntactSiblings() = recoverAndObserve(start = false, renamed = true)

    @Test fun copiesScatteredMembersAndResumesSeeding() = recoverAndObserve(start = true, renamed = true, scattered = true)

    /** Same names and sizes but other bytes, far more often than whole combinations could be tried. */
    @Test fun findsScatteredMembersAmongManySameSizedDecoys() =
        recoverAndObserve(start = false, renamed = true, scattered = true, decoys = true)

    @Test fun ambiguousVerifiedCopiesAreNotRestored() = recoverAndObserve(start = false, renamed = true, ambiguous = true)

    @Test fun partialRecoveryVerifiesSurvivingPiecesWithoutStarting() = recoverAndObserve(start = false, renamed = true, partial = true)

    @Test fun modifiedPartialCopyDoesNotChangeRegistration() =
        recoverAndObserve(start = false, renamed = true, partial = true, corruptCopy = true)

    @Test fun refusesACompetingNoncanonicalEnclosingDirectory() = recoverAndObserve(start = false, competing = true)

    @Test fun revocationAfterRebindPreventsRecheckAndStart() = recoverAndObserve(start = true, revokeAtRecheck = true)

    /** Batch 12: the same real OpenSSH listings searched with and without clues, after an ordinary rename on the server. */
    @Test fun aMovedSeasonIsListedSoonerOverRealSftp() = runBlocking {
        assumeTrue(env("ROOT").isNotBlank() && env("SSH_KEY").isNotBlank())
        val root = Files.createTempDirectory(File(env("ROOT")).toPath(), "order-").toFile()
        val place = requireNotNull(SftpReadPlace.of("127.0.0.1:${env("SSH_PORT")}", env("SSH_USER"), env("SSH_PIN"), root.path))
        val name = "The.Good.Doctor.S04.1080p.WEB-DL.x264-GRP"
        try {
            for (kind in listOf("Archive", "Movies", "Music")) for (at in 1..25)
                File(root, "$kind/Unrelated $at/file.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3)) }
            val old = File(root, "complete/$name").apply { mkdirs() }
            File(old, "e1.mkv").writeBytes(ByteArray(11)); File(old, "e2.mkv").writeBytes(ByteArray(13))
            val written = File(old, "e1.mkv").lastModified() / 1000 * 1000
            val season = File(root, "TV Shows/Good Doctor, The (2017)/Season 4").apply { mkdirs() }
            Files.move(old.toPath(), File(season, name).toPath())
            val layout = listOf(listOf("e1.mkv") to 11L, listOf("e2.mkv") to 13L)
            val job = RecoveryRegistration(old.path, true, "review")
            suspend fun search(hints: RecoveryHints, shared: RecoveryListings.View? = null): Pair<List<String>, List<MappedTree.Node>> {
                val listed = mutableListOf<String>()
                val seen = mutableListOf<MappedTree.Node>()
                SftpReadTree(place, SftpDelivery.Route { _, _, _ -> null }, { true },
                    SftpDelivery.Login { ssh, user -> ssh.authPublickey(user, env("SSH_KEY")) }, strict = true).use { sftp ->
                    val counted = object : MappedTree by sftp {
                        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit) =
                            sftp.children(folder, rowLimit, checkActive).also { listed += folder.id; seen += it.nodes }
                        override fun open(file: MappedTree.Node, offset: Long, length: Long) = error("Ranking must not read files")
                    }
                    val scan = RecoveryDirectoryScan(counted, root.path, { true }, RecoveryRanking(hints.copy(original = old.path,
                        files = layout.map { (parts, size) -> parts.joinToString("/") to size })), shared)
                    assertEquals(layout.size, scan.missingOriginalCount(old.path, layout))
                    assertEquals(listOf(File(season, name).path), scan.candidates(job, name, layout))
                }
                return listed to seen
            }
            val (before, _) = search(RecoveryHints())
            val (after, seen) = search(RecoveryHints(names = listOf(name), year = 2017))
            val target = File(season, name).path
            println("ORDER sftp before=${before.indexOf(target)} after=${after.indexOf(target)} lists=${before.size}/${after.size}")
            assertTrue(after.indexOf(target) in 0..8 && before.indexOf(target) > 40)
            assertEquals(before.toSet(), after.toSet())
            // Two transfers chosen in one review: the second asks the server only about the folder it last used.
            val listings = RecoveryListings()
            val (one, _) = search(RecoveryHints(names = listOf(name)), listings.view(place, "one") { true })
            val (two, _) = search(RecoveryHints(names = listOf(name)), listings.view(place, "two") { true })
            println("REUSE sftp first=${one.size} second=${two.size}")
            assertEquals(after.size, one.size)
            assertEquals(listOf(root.path, "${root.path}/complete"), two)
            assertEquals("the listing already said when it was written", written, seen.single { it.id == "$target/e1.mkv" }.modified)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun revocationDuringDirectoryPreflightPreventsCreation() {
        assumeTrue(env("ROOT").isNotBlank() && env("SSH_KEY").isNotBlank())
        val root = Files.createTempDirectory(File(env("ROOT")).toPath(), "revoked-directory-").toFile()
        val place = requireNotNull(SftpReadPlace.of("127.0.0.1:${env("SSH_PORT")}", env("SSH_USER"), env("SSH_PIN"), root.path))
        val target = File(root, "would-have-been-created")
        var checks = 0
        try {
            SftpReadTree(place, SftpDelivery.Route { _, _, _ -> null }, { true },
                SftpDelivery.Login { ssh, user -> ssh.authPublickey(user, env("SSH_KEY")) }, strict = true).use { tree ->
                val failure = runCatching { tree.createRecoveryDirectory(target.path) { ++checks == 1 } }.exceptionOrNull()
                assertEquals("Recovery authorization ended", failure?.message)
                assertEquals(2, checks)
                assertFalse(target.exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun recoverAndObserve(start: Boolean, renamed: Boolean = false, scattered: Boolean = false,
                                  ambiguous: Boolean = false, partial: Boolean = false, competing: Boolean = false,
                                  revokeAtRecheck: Boolean = false, corruptCopy: Boolean = false, decoys: Boolean = false) = runBlocking {
        assumeTrue(env("URL").startsWith("http://127.0.0.1:") && env("ROOT").isNotBlank() && env("SSH_KEY").isNotBlank())
        val root = Files.createTempDirectory(File(env("ROOT")).toPath(), "recovery-").toFile()
        val place = requireNotNull(SftpReadPlace.of("127.0.0.1:${env("SSH_PORT")}", env("SSH_USER"), env("SSH_PIN"), root.path))
        val tree = SftpReadTree(place, SftpDelivery.Route { _, _, _ -> null }, { true },
            SftpDelivery.Login { ssh, user -> ssh.authPublickey(user, env("SSH_KEY")) }, strict = true)
        val old = File(root, "old").apply { mkdir() }
        val new = File(root, "new").apply { mkdir() }
        val wrong = File(root, "wrong").apply { mkdir() }
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val client = RTorrentClientAdapter(remote)
        val name = "recovery-${System.nanoTime()}"
        val files = linkedMapOf("a.bin" to Random(1).nextBytes(if (partial) 32_768 else 37_001),
            "dir/b.bin" to Random(2).nextBytes(194_002))
        val metainfo = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (path, bytes) -> TorrentMetainfoBuilder.Entry(path.split('/'), bytes.size.toLong()) { bytes.inputStream() } },
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = metainfo.infoHashV1
        for ((path, bytes) in files) {
            File(old, "$name/$path").apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            if (!partial || path == "a.bin")
                File(wrong, "$name/$path").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes.size)) }
        }
        var current = true
        val allowed = { current }
        var competingHash: String? = null
        suspend fun job() = remote.listTransfers().single { it.hash.equals(hash, true) }
        try {
            withContext(RemoteWriteOwnerFence(allowed)) {
                client.add(ClientAddRequest(ClientAddSource.TorrentFile(metainfo.torrent), old.path, startNow = false))
                remote.requestHashRecheck(hash, name, job().directory)
            }
            repeat(60) { if (job().completedBytes != job().sizeBytes) delay(250) }
            val existing = job()
            assertEquals(existing.sizeBytes, existing.completedBytes)
            assertEquals(1L, remote.call("d.is_open", listOf(hash)))
            assertArrayEquals(metainfo.torrent, remote.readOriginalMetainfo(hash))
            assertTrue(RemoteMovedFileRecovery(remote, existing, root.path, tree, allowed).search().plans.isEmpty())
            val originalLocations = if (!renamed) {
                Files.move(File(old, name).toPath(), File(new, name).toPath())
                files.keys.associateWith { File(new, "$name/$it") }
            } else {
                val a = File(old, "$name/different-a")
                Files.move(File(old, "$name/a.bin").toPath(), a.toPath())
                val b = if (scattered) File(new, "different-b").also {
                    Files.move(File(old, "$name/dir/b.bin").toPath(), it.toPath())
                } else File(old, "$name/dir/b.bin")
                if (decoys) for (at in 1..12) for ((path, bytes) in files)
                    File(root, "decoy$at/${path.substringAfterLast('/')}").apply { parentFile!!.mkdirs(); writeBytes(Random(100 + at).nextBytes(bytes.size)) }
                if (ambiguous) File(new, "same-a").writeBytes(requireNotNull(files["a.bin"]))
                mapOf("a.bin" to a, "dir/b.bin" to b)
            }
            if (partial) {
                // No bytes of the second file are available. Use a unique size match for the surviving file.
                assertTrue(requireNotNull(originalLocations["dir/b.bin"]).delete())
                assertTrue(File(wrong, "$name/a.bin").delete())
            }
            Files.createSymbolicLink(File(root, "linked").toPath(), wrong.toPath())
            val recovery = RemoteMovedFileRecovery(remote, existing, root.path, tree, allowed)
            val search = recovery.search()
            if (ambiguous) {
                assertTrue(search.message.orEmpty(), search.message.orEmpty().contains("More than one complete layout"))
                assertTrue(search.plans.isEmpty())
                assertEquals(existing.directory, job().directory)
                assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".chunks-recovery-") })
                return@runBlocking
            }
            assertEquals(search.message.orEmpty(), 1, search.plans.size)
            val plan = search.plans.single()
            if (partial) {
                assertEquals(listOf("dir/b.bin"), plan.missingFiles)
                assertEquals(1, plan.copyPaths.size)
                val denied = withContext(RemoteWriteOwnerFence(allowed)) { recovery.restore(plan, start = true) }
                assertTrue(denied.message.contains("must stay stopped"))
                val restored = withContext(RemoteWriteOwnerFence(allowed)) {
                    recovery.restore(plan, start = false) { step ->
                        if (corruptCopy && step.startsWith("Verifying copied files"))
                            File(plan.folder, "a.bin").writeBytes(ByteArray(files.getValue("a.bin").size))
                    }
                }
                if (corruptCopy) {
                    assertTrue(restored.message, restored.message.contains("Could not verify"))
                    assertEquals(existing.directory, job().directory)
                    assertFalse(job().started)
                    assertArrayEquals(files.getValue("a.bin"), requireNotNull(originalLocations["a.bin"]).readBytes())
                    return@runBlocking
                }
                assertTrue(restored.message, restored.message.contains("rTorrent verified 2 pieces"))
                assertFalse(job().started)
                assertEquals(plan.folder, job().directory)
                assertArrayEquals(files["a.bin"], File(plan.folder, "a.bin").readBytes())
                assertArrayEquals(files["a.bin"], requireNotNull(originalLocations["a.bin"]).readBytes())
                return@runBlocking
            }
            if (renamed) assertEquals(2, plan.copyPaths.size)
            else assertEquals(File(new, name).path, plan.folder)
            assertEquals(2, plan.files)
            if (competing) {
                val otherName = "independent-name-$name"
                val other = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(otherName,
                    files.map { (path, bytes) -> TorrentMetainfoBuilder.Entry(listOf(name) + path.split('/'),
                        bytes.size.toLong()) { bytes.inputStream() } }, pieceLength = 16 * 1024))
                competingHash = other.infoHashV1
                client.add(ClientAddRequest(ClientAddSource.TorrentFile(other.torrent), old.path, startNow = false))
                remote.call("d.directory_base.set", listOf(other.infoHashV1, new.path))
                val otherRow = remote.listTransfers().single { it.hash.equals(other.infoHashV1, true) }
                assertEquals(new.path, otherRow.directory)
                assertTrue(requireNotNull(remote.transferFolder(otherRow)).multiFile)
            }
            val restored = runCatching {
                recovery.restore(plan, start) { step ->
                    if (revokeAtRecheck && step.startsWith("Waiting for rTorrent")) current = false
                }
            }
            if (competing) {
                assertEquals("Another transfer already uses ${plan.folder}.", restored.getOrThrow().message)
                assertEquals(existing.directory, job().directory)
                assertFalse(job().started)
                return@runBlocking
            }
            if (revokeAtRecheck) {
                assertFalse(current)
                assertTrue(restored.isFailure || !restored.getOrThrow().complete)
                assertEquals(plan.folder, job().directory)
                assertFalse(job().started)
                assertEquals(0L, remote.call("d.is_hash_checking", listOf(hash)))
                assertEquals(0L, remote.call("d.is_hash_checked", listOf(hash)))
                return@runBlocking
            }
            val message = if (start) "Files verified and transfer started." else "Files verified. Transfer kept stopped."
            assertEquals(RemoteMovedFileRecovery.RestoreResult(message, true), restored.getOrThrow())
            val active = job()
            assertEquals(start, active.started)
            assertEquals(active.sizeBytes, active.completedBytes)
            assertEquals(plan.folder, active.directory)
            for ((path, expected) in files) {
                assertArrayEquals(expected, File(plan.folder, path).readBytes())
                assertArrayEquals(expected, requireNotNull(originalLocations[path]).readBytes())
            }
            if (renamed) assertFalse(File(old, "$name/a.bin").exists()) else assertFalse(File(old, name).exists())
        } finally {
            tree.close()
            withContext(RemoteWriteOwnerFence { true }) {
                competingHash?.let { runCatching { client.remove(it, deleteData = false) } }
                runCatching { client.remove(hash, deleteData = false) }
            }
            root.deleteRecursively()
        }
    }
}
