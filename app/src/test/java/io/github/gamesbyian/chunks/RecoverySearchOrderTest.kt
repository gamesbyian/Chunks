package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder.Entry
import io.github.gamesbyian.chunks.media.MediaAttribution
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.RecoveryCategory
import io.github.gamesbyian.chunks.model.RecoveryFrontier
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.RecoveryName
import io.github.gamesbyian.chunks.model.RecoveryRanking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Batch 12: what is looked at first, measured on real folders against the order used before (no clues, which is
 * plain breadth-first by name). The same trees are searched both ways, so only the order can differ.
 */
class RecoverySearchOrderTest {
    @get:Rule val temp = TemporaryFolder()

    private val season = "The.Good.Doctor.S04.1080p.WEB-DL.x264-GRP"
    private val doctor = RecoveryHints(names = listOf(season), category = RecoveryCategory.TV, year = 2017, season = 4)

    private fun write(root: File, path: String, size: Int) =
        File(root, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size)) }

    /** Many folders that come first by depth and by name, then the one that was moved. */
    private fun library(name: String, target: String): File = temp.newFolder(name).apply {
        for (kind in listOf("Archive", "Backups", "Movies", "Music", "Photos")) for (at in 1..40) write(this, "$kind/Unrelated $at/file.bin", 3)
        for (at in 1..20) write(this, "TV/Another Show $at (2017)/Season 4/episode.mkv", 3)
        write(this, "$target/e1.mkv", 11)
        write(this, "$target/e2.mkv", 13)
    }

    /** Folders read before the wanted one, and everything the tree was asked for. */
    private class Counted(private val files: FileMappedTree) : MappedTree by files {
        val read = mutableListOf<String>()
        var opened = 0
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
            read += folder.id
            return files.children(folder, rowLimit, checkActive)
        }
        override fun exact(folder: MappedTree.Node, name: String, leaf: Boolean) = error("A search must not ask about single files")
        override fun open(file: MappedTree.Node, offset: Long, length: Long): java.io.InputStream { opened++; return files.open(file, offset, length) }
        fun before(path: String) = read.indexOfFirst { it == path }.also { assertTrue("$path was never read", it >= 0) }
    }

    private fun local(root: File, hints: RecoveryHints, entries: List<Entry>, wanted: String): Pair<Int, LocalMovedFolderFinder.Result> {
        val visited = mutableListOf<String>()
        val result = LocalMovedFolderFinder.find(File(root, "gone"), entries, listOf(root), 50_000, hints,
            visiting = { visited += it.path })
        return visited.indexOf(File(root, wanted).path) to result
    }

    private fun scan(tree: MappedTree, root: File, hints: RecoveryHints, layout: List<Pair<List<String>, Long>>) =
        RecoveryDirectoryScan(tree, root.path, { true }, RecoveryRanking(hints.copy(original = root.path + "/gone",
            files = layout.map { (parts, size) -> parts.joinToString("/") to size })))

    private fun registration(root: File) = RecoveryRegistration(root.path + "/gone", true, "review")

    @Test fun theMovedSeasonIsReachedFarSoonerInBothSearches() = runBlocking {
        val target = "TV/The Good Doctor (2017)/Season 4/$season"
        val root = library("media", target)
        val holder = "TV/The Good Doctor (2017)/Season 4"
        val entries = listOf(Entry("$season/e1.mkv", 11), Entry("$season/e2.mkv", 13))
        val (plain, plainResult) = local(root, RecoveryHints(), entries, holder)
        val (ranked, rankedResult) = local(root, doctor, entries, holder)
        for (result in listOf(plainResult, rankedResult)) {
            val found = (result as LocalMovedFolderFinder.Result.Found).candidates.single()
            assertEquals(File(root, holder).path, found.saveFolder.path)
            assertEquals(2, found.complete)
        }
        println("ORDER local before=$plain after=$ranked")
        assertTrue("folders read first: $plain before, $ranked after", ranked <= 6 && plain > 200)

        val layout = listOf(listOf("e1.mkv") to 11L, listOf("e2.mkv") to 13L)
        suspend fun remote(hints: RecoveryHints): Counted = Counted(FileMappedTree(root)).also { tree ->
            assertEquals(listOf(File(root, target).path), scan(tree, root, hints, layout).candidates(registration(root), season, layout))
            assertEquals("ranking reads no file", 0, tree.opened)
            assertEquals("no folder is listed twice", tree.read.size, tree.read.toSet().size)
        }
        val before = remote(RecoveryHints())
        val after = remote(doctor)
        val first = before.before(File(root, target).path)
        val now = after.before(File(root, target).path)
        println("ORDER remote before=$first after=$now lists=${before.read.size}/${after.read.size}")
        assertTrue("folders read first: $first before, $now after", now <= 8 && first > 200)
        assertEquals("the whole bounded tree is still covered", before.read.toSet(), after.read.toSet())
    }

    @Test fun aTransferThatIsNotMediaIsFoundByItsNameAndItsOldNeighbourhood() {
        val root = library("plain", "work/2024/survey-data-v3/run")
        val entries = listOf(Entry("run/e1.mkv", 11), Entry("run/e2.mkv", 13))
        val (plain, _) = local(root, RecoveryHints(), entries, "work/2024/survey-data-v3")
        val (ranked, result) = local(root, RecoveryHints(names = listOf("Survey_Data.v3")), entries, "work/2024/survey-data-v3")
        assertTrue(result is LocalMovedFolderFinder.Result.Found)
        assertTrue("$plain before, $ranked after", ranked < plain)
        // Nothing but the folder it was in: the neighbours of that folder come before the rest.
        val ranking = RecoveryRanking(RecoveryHints(original = "/data/complete/linux/job"))
        val way = ranking.folder("/data")
        val complete = ranking.folder("/data/complete", way)
        val linux = ranking.folder("/data/complete/linux", complete)
        assertTrue(complete > ranking.folder("/data/archive", way))
        assertTrue(ranking.folder("/data/complete/linux/job-moved", linux) > ranking.folder("/data/archive", way))
    }

    @Test fun anUnexpectedFolderIsStillReachedAndClueslessSearchKeepsItsOldOrder() {
        val root = library("odd", "zz/nobody/would/look")
        val (ranked, result) = local(root, doctor, listOf(Entry("look/e1.mkv", 11), Entry("look/e2.mkv", 13)), "zz/nobody/would")
        assertTrue(ranked > 0 && result is LocalMovedFolderFinder.Result.Found)
        val promising = RecoveryFrontier<String>()
        promising.add("unrelated", 0)
        repeat(100) { promising.add("likely $it", 50) }
        // A wrong guess delays the folder that has waited longest by three turns, not by a hundred.
        assertEquals(listOf("likely 0", "likely 1", "likely 2", "unrelated"), List(4) { promising.next() })
        val even = RecoveryFrontier<Int>()
        repeat(9) { even.add(it, 0) }
        assertEquals((0..8).toList(), List(9) { even.next() })
    }

    @Test fun aFullFrontierGivesUpTheLeastPromisingFolderAndSaysSo() {
        val frontier = RecoveryFrontier<String>(2)
        assertTrue(frontier.add("plain", 0))
        assertTrue(frontier.add("plain later", 0))
        assertFalse(frontier.add("match", 90))
        assertFalse(frontier.add("other", 0))
        assertEquals(listOf("match", "plain"), List(2) { frontier.next() })
        assertFalse(frontier.isNotEmpty())
    }

    @Test fun namesAreComparedWithoutTheirPunctuationArticlesAndReleaseTags() {
        for (name in listOf("The Good Doctor (2017)", "the.good.doctor.2017", "Good Doctor, The [2017]", "THE_GOOD_DOCTOR", "The Góod Doctor")) {
            assertEquals(name, setOf("good", "doctor"), RecoveryName.of(name).title)
        }
        for (name in listOf("Season 4", "S04", "season_04", "Series 4", "Staffel 4", "Show 4x07", "Show.S04E07.720p.mkv")) {
            assertEquals(name, 4, RecoveryName.of(name).season)
        }
        assertEquals(7, RecoveryName.of("Show.S04E07.720p.mkv").episode)
        assertEquals(setOf("1917"), RecoveryName.of("1917 (2019)").title)
        assertEquals(2019, RecoveryName.of("1917 (2019)").year)
        assertEquals("a title of common words still counts", setOf("the", "show"), RecoveryName.of("The Show").title)
        assertEquals(setOf("進撃の巨人"), RecoveryName.of("進撃の巨人 S01").title)
        assertEquals(emptySet<String>(), RecoveryName.of("Season 4").title)
    }

    @Test fun aTellingTitleOutweighsCommonWordsYearsAndSeasons() {
        val ranking = RecoveryRanking(doctor.copy(names = doctor.names + "Good Doctor Kdrama"))
        val right = ranking.folder("/m/The Good Doctor (2017)")
        for (other in listOf("Doctor Who (2017)", "Good Omens", "Another Show (2017)", "Season 4", "2017", "TV Shows", "The"))
            assertTrue(other, right > ranking.folder("/m/$other"))
        val inside = ranking.folder("/m/The Good Doctor (2017)/Season 4", right)
        assertTrue(inside > ranking.folder("/m/The Good Doctor (2017)/Season 1", right))
        assertTrue(inside > ranking.folder("/m/Another Show (2017)/Season 4", ranking.folder("/m/Another Show (2017)")))
        assertTrue("an alternative title counts", ranking.folder("/m/Good.Doctor.Kdrama") > ranking.folder("/m/Good Omens"))
        assertTrue(ranking.folder("/m/TV") > ranking.folder("/m/Movies"))
    }

    @Test fun savedMediaGivesCluesAndAWrongOneHidesNothing() {
        val match = MediaCandidate(MediaMetadataCacheKey("tvmaze", "show", "1"), MediaKind.TV_SEASON, "Entirely Different", 1999,
            originalTitle = "Anders", season = 2, attribution = MediaAttribution("x", "x", null), aliases = listOf("Autre"))
        val hints = RecoveryClues.with(match, listOf(season))
        assertEquals(listOf(season, "Entirely Different", "Anders", "Autre"), hints.names)
        assertEquals(RecoveryCategory.TV, hints.category)
        assertEquals(RecoveryHints(names = listOf(season)), RecoveryClues.with(null, listOf(season)))
        val holder = "TV/The Good Doctor (2017)/Season 4"
        val root = library("wrong", "$holder/$season")
        val (at, result) = local(root, hints, listOf(Entry("$season/e1.mkv", 11), Entry("$season/e2.mkv", 13)), holder)
        assertTrue("still sooner than without clues: $at", at in 1..40 && result is LocalMovedFolderFinder.Result.Found)
    }

    private val renamed = listOf(listOf("Disc 1", "one.flac") to 101L, listOf("Disc 1", "two.flac") to 103L, listOf("cover.jpg") to 7L)

    private fun node(path: String, size: Long, modified: Long?) =
        MappedTree.Node(path, path.substringAfterLast('/'), false, size, path, null, modified)

    private suspend fun attempts(nodes: List<MappedTree.Node>, ranking: RecoveryRanking, right: Set<String>): Int {
        var tried = 0
        val result = RecoveryMemberChoices(renamed, nodes, ranking).search { members ->
            tried++
            if (members.map { it.source.id }.toSet() == right) null else false
        }
        assertTrue(result.matches.isEmpty())
        return tried
    }

    @Test fun aFullyRenamedSetIsScreenedBeforeScatteredFilesOfTheSameSizes() = runBlocking {
        val when1 = 1_700_000_000_000
        val right = listOf(node("/r/z/x1", 101, when1), node("/r/z/x2", 103, when1 + 2_000), node("/r/z/x3", 7, when1 + 4_000))
        val decoys = (1..3).flatMap { at -> listOf(101L, 103L, 7L).map { node("/r/a$at/$it/file", it, when1 - at * 90_000_000L - it * 3_000_000L) } }
        val wanted = right.map { it.id }.toSet()
        val files = renamed.map { (parts, size) -> parts.joinToString("/") to size }
        val ranking = RecoveryRanking(RecoveryHints(files = files))
        val ranked = attempts(decoys + right, ranking, wanted)
        assertEquals("the set that stands together is the first combination read", 1, ranked)
        // Written together, but each now in its own folder.
        val scattered = right.mapIndexed { at, it -> node("/r/z$at/x", requireNotNull(it.size), it.modified) }
        val apart = attempts(decoys + scattered, ranking, scattered.map { it.id }.toSet())
        assertEquals(1, apart)
        // Without dates the order falls back to names and folders, and nothing is lost.
        val undated = (decoys + scattered).map { it.copy(modified = null) }
        val blind = attempts(undated, ranking, scattered.map { it.id }.toSet())
        assertTrue("$blind", blind in 2..64)
    }

    @Test fun datesNeverExcludeAndAreForgivingOfClocks() {
        val finished = 1_700_000_000_000
        val ranking = RecoveryRanking(RecoveryHints(dates = listOf(finished)))
        val plain = ranking.folder("/r/x")
        assertTrue(ranking.folder("/r/x", modified = finished + 11 * 3_600_000) > plain)
        assertTrue(ranking.folder("/r/x", modified = 5, born = finished) > plain)
        for (odd in listOf(0L, -1L, Long.MAX_VALUE, finished * 2)) assertEquals(plain, ranking.folder("/r/x", modified = odd))
    }

    @Test fun aRealRenameKeepsItsIdentityAndAReusedIdentityProvesNothing() {
        val root = temp.newFolder("same-volume")
        val old = write(root, "old/job/e1.mkv", 11)
        val known = requireNotNull(LocalBackingIdentity.of(old.toPath()))
        val time = old.lastModified()
        write(root, "a copy/job/e1.mkv", 11)
        assertTrue(File(root, "old").renameTo(File(root, "renamed")))
        val moved = File(root, "renamed/job/e1.mkv")
        assertEquals(known, LocalBackingIdentity.of(moved.toPath()))
        assertEquals(time, moved.lastModified())
        fun names(ids: List<LocalBackingIdentity>) = (LocalMovedFolderFinder.find(File(root, "old"), listOf(Entry("job/e1.mkv", 11)),
            listOf(root), known = ids) as LocalMovedFolderFinder.Result.Found).candidates.map { it.saveFolder.name }
        assertEquals("a copy", names(emptyList()).first())
        assertEquals(listOf("renamed", "a copy"), names(listOf(known)))
        // An id that now belongs to a wrong-sized file never makes it a candidate.
        moved.writeBytes(ByteArray(12))
        assertEquals(listOf("a copy"), names(listOf(requireNotNull(LocalBackingIdentity.of(moved.toPath())))))
        // A more complete folder still comes before a recognized one.
        write(root, "renamed/job/e1.mkv", 5)
        assertEquals("a copy", names(listOf(requireNotNull(LocalBackingIdentity.of(moved.toPath())))).first())
    }

    @Test fun whatWasFoundBeforeALimitIsKeptAndTheSearchSaysItIsIncomplete() = runBlocking {
        val root = library("limited", "TV/The Good Doctor (2017)/Season 4/$season")
        val layout = listOf(listOf("e1.mkv") to 11L, listOf("e2.mkv") to 13L)
        val files = FileMappedTree(root)
        fun capped() = object : MappedTree by files {
            var reads = 0
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
                if (++reads > 30) throw MappedTree.Limit("too many")
                return files.children(folder, rowLimit, checkActive)
            }
        }
        val blind = scan(capped(), root, RecoveryHints(), layout)
        assertEquals(emptyList<String>(), blind.candidates(registration(root), season, layout))
        assertTrue(blind.limitReached)
        val ranked = scan(capped(), root, doctor, layout)
        assertEquals(1, ranked.candidates(registration(root), season, layout).size)
        assertTrue(ranked.limitReached)
        // A connection that fails is not a limit.
        val broken = object : MappedTree by files {
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = throw IOException("gone")
        }
        assertNotNull(runCatching { runBlocking { scan(broken, root, doctor, layout).candidates(registration(root), season, layout) } }.exceptionOrNull())
    }

    @Test fun aPromisingLinkOrHiddenFolderIsNotFollowed() = runBlocking {
        val outside = temp.newFolder("outside")
        write(outside, "$season/e1.mkv", 11)
        write(outside, "$season/e2.mkv", 13)
        val root = temp.newFolder("inside")
        Files.createSymbolicLink(File(root, "The Good Doctor (2017)").toPath(), outside.toPath())
        write(root, ".The Good Doctor/$season/e1.mkv", 11)
        write(root, ".The Good Doctor/$season/e2.mkv", 13)
        val entries = listOf(Entry("$season/e1.mkv", 11), Entry("$season/e2.mkv", 13))
        val found = local(root, doctor, entries, "x").second
        assertTrue(found is LocalMovedFolderFinder.Result.NoneFound ||
            (found as LocalMovedFolderFinder.Result.Found).candidates.none { it.saveFolder.name == "The Good Doctor (2017)" })
        val layout = listOf(listOf("e1.mkv") to 11L, listOf("e2.mkv") to 13L)
        val hidden = scan(FileMappedTree(root), root, doctor, layout).candidates(registration(root), season, layout)
        assertTrue(hidden.none { "/." in it })
    }
}
