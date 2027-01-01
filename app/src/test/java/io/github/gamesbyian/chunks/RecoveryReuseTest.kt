package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder.Entry
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.RecoveryRanking
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Batch 12 item 2, measured against item 1's own order on the same folders. */
class RecoveryReuseTest {
    @get:Rule val temp = TemporaryFolder()

    private fun write(root: File, path: String, size: Int) = File(root, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size)) }

    private class Counted(private val files: FileMappedTree) : MappedTree by files {
        val read = mutableListOf<String>()
        override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
            checkActive()
            read += folder.id
            return files.children(folder, rowLimit, checkActive)
        }
        override fun open(file: MappedTree.Node, offset: Long, length: Long) = error("Order must not read files")
    }

    private fun ranking(hints: RecoveryHints, root: File, old: String, layout: List<Pair<List<String>, Long>>) =
        RecoveryRanking(hints.copy(original = "${root.path}/$old", files = layout.map { (parts, size) -> parts.joinToString("/") to size }))

    /** Transfers with names that say nothing. Everything under downloads/done was moved into was-complete/stuff. */
    private fun displaced(): File = temp.newFolder("displaced").apply {
        for (kind in listOf("aa", "bb", "cc", "dd")) for (at in 1..40) write(this, "$kind/$at/file.bin", 3)
        for (at in 1..30) write(this, "was-complete/stuff/other-$at/file.bin", 3)
        for (at in 1..30) write(this, "was-complete/stuff/a1/8f2$at/file.bin", 3)
        write(this, "was-complete/stuff/a1/8f21x/one.bin", 11)
        write(this, "was-complete/stuff/z9/77c0/two.bin", 13)
    }

    @Test fun aFolderThatMovedOnceLeadsToTheTransfersThatWereNearIt() = runBlocking {
        val root = displaced()
        val stuff = "${root.path}/was-complete/stuff"
        // downloads/done/a1/8f21x was found and checked first. downloads/done/z9/77c0 went the same way.
        val first = RecoveryHints(names = listOf("77c0"), earlier = listOf("$stuff/a1"))
        val both = first.copy(moved = listOf("${root.path}/downloads/done" to stuff))
        val layout = listOf(listOf("two.bin") to 13L)
        suspend fun remote(hints: RecoveryHints): Int {
            val tree = Counted(FileMappedTree(root))
            val scan = RecoveryDirectoryScan(tree, root.path, { true }, ranking(hints, root, "downloads/done/z9/77c0", layout))
            assertEquals(listOf("$stuff/z9/77c0"),
                scan.candidates(RecoveryRegistration("${root.path}/downloads/done/z9/77c0", true, "r"), "77c0", layout))
            return tree.read.indexOf("$stuff/z9/77c0")
        }
        fun local(hints: RecoveryHints): Int {
            val visited = mutableListOf<String>()
            val found = LocalMovedFolderFinder.find(File(root, "downloads/done/z9"), listOf(Entry("77c0/two.bin", 13)), listOf(root), 50_000,
                hints, visiting = { visited += it.path }) as LocalMovedFolderFinder.Result.Found
            assertEquals("$stuff/z9", found.candidates.single().saveFolder.path)
            return visited.indexOf("$stuff/z9")
        }
        val plain = RecoveryHints()
        println("REUSE displaced remote none=${remote(plain)} item1=${remote(first)} now=${remote(both)} " +
            "local none=${local(plain)} item1=${local(first)} now=${local(both)}")
        assertTrue(remote(both) <= 6 && remote(first) > 20 && local(both) <= 5 && local(first) > 20)
        // A stale or wrong one costs order, never the find.
        val stale = plain.copy(moved = listOf("${root.path}/downloads" to "${root.path}/aa", "${root.path}/downloads/done" to "${root.path}/gone"))
        assertTrue(remote(stale) > 0 && local(stale) > 0)
    }

    @Test fun aMoveSaysNothingAboutTransfersThatWereElsewhere() {
        val hints = RecoveryHints(moved = listOf("/r/done" to "/r/new"))
        fun score(original: String, folder: String) = RecoveryRanking(hints.copy(original = original)).folder(folder)
        fun plain(original: String, folder: String) = RecoveryRanking(RecoveryHints(original = original)).folder(folder)
        assertTrue(score("/r/done/a", "/r/new/a") > plain("/r/done/a", "/r/new/a"))
        for (elsewhere in listOf("/r/done2/a", "/r/other/done/a", "/r/Done/a"))
            assertEquals(elsewhere, plain(elsewhere, "/r/new/a"), score(elsewhere, "/r/new/a"))
    }

    private val set = (1..4).map { listOf("0$it.flac") to 1_000L + it } + (1..4).map { listOf("Bonus", "0$it.flac") to 2_000L + it }

    @Test fun aRenamedFolderOfTheRightLengthsBringsItsOwnFoldersForward() = runBlocking {
        val root = temp.newFolder("lengths")
        for (at in 1..60) write(root, "a$at/keep/file.bin", 3)
        // The same number of files and the same total, in other lengths.
        for ((at, change) in listOf(-2, -1, 1, 2).withIndex()) write(root, "b/$at.dat", 1_000 + listOf(1, 2, 3, 4)[at] + change * 50)
        for ((parts, size) in set) write(root, if (parts.size > 1) "q/zz/$size.dat" else "q/$size.dat", size.toInt())
        suspend fun reached(ranking: RecoveryRanking): Int {
            val tree = Counted(FileMappedTree(root))
            val nodes = RecoveryDirectoryScan(tree, root.path, { true }, ranking).members()
            assertTrue(set.all { (_, size) -> nodes.any { it.size == size } })
            assertEquals("everything is still listed", 124, tree.read.size)
            return tree.read.indexOf("${root.path}/q/zz")
        }
        val before = reached(RecoveryRanking(RecoveryHints()))
        val after = reached(ranking(RecoveryHints(), root, "gone", set))
        println("REUSE lengths item1=$before now=$after")
        assertTrue("$before before, $after after", after < before / 1.5)
    }

    @Test fun exactLengthsCountAsOftenAsTheyAreExpected() {
        val files = listOf("a/1" to 50L, "a/2" to 50L, "a/3" to 70L, "b/1" to 9L, "b/2" to 8L)
        val ranking = RecoveryRanking(RecoveryHints(files = files))
        assertEquals("one equal length is chance", 0, ranking.cluster(listOf<Long>(50, 1, 2)))
        assertEquals(0, ranking.cluster(listOf<Long>(51, 51, 68)))
        assertTrue(ranking.cluster(listOf<Long>(50, 50, 70)) > ranking.cluster(listOf<Long>(50, 70, 70)))
        assertEquals("extra files take nothing away", ranking.cluster(listOf<Long>(50, 50, 70)), ranking.cluster(listOf<Long>(50, 50, 70) + List(50) { 4L }))
        // Same count and same total size, but another set of lengths.
        fun set(folder: String, lengths: List<Long>) = lengths.mapIndexed { at, it -> RecoveryRanking.File("/r/$folder/$at", "$at", it, null) }
        val right = set("z", listOf<Long>(50, 50, 70))
        val decoy = set("a", listOf<Long>(50, 69, 51))
        val scored = ranking.Files(right + decoy)
        assertTrue(scored.score("a/3", right[2]) > scored.score("a/3", decoy[1].copy(length = 70)))
    }

    private fun node(path: String, size: Long) = MappedTree.Node(path, path.substringAfterLast('/'), false, size, path, null, null)

    @Test fun wrongFilesAreReadOnceInsteadOfInEveryCombination() = runBlocking {
        val layout = (1..6).map { listOf("$it.bin") to 100L + it } + (listOf("note.txt") to 5L)
        // The right files are scattered, so no folder gives them away.
        val right = layout.mapIndexed { at, (_, size) -> node("/r/q$at/z", size) }
        val decoys = (1..3).flatMap { set -> layout.mapIndexed { at, (_, size) -> node("/r/b$set$at/a", size) } }
        val wanted = right.map { it.id }.toSet()
        suspend fun combinations(choices: RecoveryMemberChoices): Pair<Int, RecoveryMemberChoices.Search> {
            var tried = 0
            return choices.search { members -> tried++; members.map { it.source.id }.toSet() == wanted }.let { tried to it }
        }
        val ranking = RecoveryRanking(RecoveryHints(files = layout.map { (parts, size) -> parts[0] to size }))
        val (before, old) = combinations(RecoveryMemberChoices(layout, decoys + right, ranking))
        assertTrue("item 1 gives up", old.exhausted && old.matches.isEmpty())
        val choices = RecoveryMemberChoices(layout, decoys + right, ranking)
        var read = 0
        // The note shares its only piece with its neighbours, so it cannot be told apart by itself.
        choices.screen { member -> read++; if (member.source.size == 5L) null else member.source.id in wanted }
        val (after, found) = combinations(choices)
        println("REUSE combinations item1=$before now=$after single=$read")
        assertEquals(wanted, found.matches.single().map { it.source.id }.toSet())
        assertFalse(found.exhausted)
        assertTrue("$read single files, $after combinations", read <= 25 && after <= 4)
    }

    @Test fun screeningKeepsAmbiguityAndNeverProvesACompanion() = runBlocking {
        val layout = listOf(listOf("big") to 100L, listOf("small") to 5L)
        val nodes = listOf(node("/r/a/x", 100), node("/r/b/x", 100), node("/r/a/s", 5), node("/r/c/s", 5))
        val choices = RecoveryMemberChoices(layout, nodes)
        choices.screen { if (it.source.size == 100L) true else null }
        val seen = mutableListOf<Set<String>>()
        val both = choices.search { members -> seen += members.map { it.source.id }.toSet(); members.any { it.source.id == "/r/c/s" } }
        assertEquals("both whole copies are still possible", 2, both.matches.size)
        assertEquals("a proven file's neighbour is read first, and refused like any other", setOf("/r/a/x", "/r/a/s"), seen.first())
        // A file that cannot be right leaves nothing to combine.
        val none = RecoveryMemberChoices(layout, nodes).apply { screen { if (it.source.size == 100L) false else null } }
        assertTrue(none.search { true }.matches.isEmpty())
        // Nothing to tell apart: nothing extra is read.
        RecoveryMemberChoices(layout, nodes.take(1) + nodes.takeLast(1)).screen { error("No choice to make") }
    }

    private fun season(name: String): File = temp.newFolder(name).apply {
        for (at in 1..40) write(this, "lib/$at/file.bin", 3)
        for (at in 1..3) write(this, "moved/job$at/e.bin", 10 + at)
    }

    private suspend fun search(tree: MappedTree, root: File, at: Int, view: RecoveryListings.View?, allowed: () -> Boolean = { true }): List<String> {
        val layout = listOf(listOf("e.bin") to 10L + at)
        val scan = RecoveryDirectoryScan(tree, root.path, allowed, ranking(RecoveryHints(names = listOf("job$at")), root, "old/job$at", layout), view)
        assertEquals(1, scan.missingOriginalCount("${root.path}/old/job$at", layout))
        return scan.candidates(RecoveryRegistration("${root.path}/old/job$at", true, "r"), "job$at", layout)
    }

    @Test fun chosenTransfersShareListingsAndGetTheSameAnswers() = runBlocking {
        val root = season("batch")
        val apart = Counted(FileMappedTree(root))
        val alone = (1..3).map { search(apart, root, it, null) }
        val shared = Counted(FileMappedTree(root))
        val listings = RecoveryListings()
        val together = (1..3).map { search(shared, root, it, listings.view("scope", "$it") { true }) }
        assertEquals(alone, together)
        println("REUSE listings item1=${apart.read.size} now=${shared.read.size}")
        assertTrue("${apart.read.size} and ${shared.read.size}", shared.read.size * 2 < apart.read.size)
        // What the last-used folder holds is always asked again.
        assertEquals(3, shared.read.count { it == root.path })
        // The same transfer again means: look again.
        val before = shared.read.size
        search(shared, root, 3, listings.view("scope", "3") { true })
        assertEquals(apart.read.size / 3, shared.read.size - before)
    }

    @Test fun anotherScopeSignInOrAgeStartsEmpty() = runBlocking {
        var time = 0L
        var signedIn = true
        val page = MappedTree.Listing(listOf(node("/r/a", 1)), 1, false)
        val listings = RecoveryListings { time }
        val one = listings.view("a", "1") { signedIn }
        one.put("/r", page)
        assertEquals(page, listings.view("a", "2") { signedIn }.get("/r"))
        val other = listings.view("b", "3") { true }
        assertNull("another account or folder", other.get("/r"))
        assertNull("and the first one's use has ended", one.get("/r"))
        one.put("/late", page)
        assertNull("so nothing it still reads gets in", other.get("/late"))

        val again = listings.view("a", "4") { signedIn }
        again.put("/r", page)
        signedIn = false
        assertNull("signed out", again.get("/r"))
        signedIn = true
        time += RecoveryListings.MAX_AGE_MILLIS + 1
        assertNull("too old", again.get("/r"))
        again.put("/r", page)
        listings.clear()
        assertNull("cleared before a write", again.get("/r"))

        val small = listings.view("a", "5") { true }
        small.put("/cut", page.copy(truncated = true))
        assertNull(small.get("/cut"))
        repeat(RecoveryListings.MAX_FOLDERS + 5) { small.put("/f$it", page) }
        assertNull("bounded, oldest first", small.get("/f0"))
        assertNotNull(small.get("/f${RecoveryListings.MAX_FOLDERS + 4}"))
        small.put("/big", MappedTree.Listing(emptyList(), RecoveryListings.MAX_ROWS, false))
        assertNull(small.get("/f${RecoveryListings.MAX_FOLDERS + 4}"))
        assertNotNull(small.get("/big"))
    }

    @Test fun oneCancelledSearchTakesNothingFromTheNext() = runBlocking {
        val root = season("cancelled")
        val listings = RecoveryListings()
        var calls = 0
        val stopping = object : MappedTree by FileMappedTree(root) {
            override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing {
                if (++calls > 5) throw CancellationException("stopped")
                return FileMappedTree(root).children(folder, rowLimit, checkActive)
            }
        }
        assertTrue(runCatching { search(stopping, root, 1, listings.view("s", "1") { true }) }.exceptionOrNull() is CancellationException)
        val next = Counted(FileMappedTree(root))
        assertEquals(listOf("${root.path}/moved/job2"), search(next, root, 2, listings.view("s", "2") { true }))
        // A search whose own permission ended gets no listing at all, kept or not.
        val denied = Counted(FileMappedTree(root))
        assertTrue(runCatching { search(denied, root, 3, listings.view("s", "3") { true }) { false } }.exceptionOrNull() is IOException)
        assertEquals(emptyList<String>(), denied.read)
    }
}
