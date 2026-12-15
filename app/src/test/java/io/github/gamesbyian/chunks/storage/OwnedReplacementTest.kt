package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.OwnedReplacement.Item
import io.github.gamesbyian.chunks.storage.OwnedReplacement.Result
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OwnedReplacementTest {
    @get:Rule val temp = TemporaryFolder()
    private val before = ByteArray(77_023) { it.toByte() }
    private val after = ByteArray(before.size) { (it + 31).toByte() }
    private val source = Item("a".repeat(32), "next.bin", "application/octet-stream", after.size.toLong(),
        OwnedReplacement.hash(after), 8, 5, 80, 42)
    private val target = Item("b".repeat(32), "copy.bin", source.mime, source.size,
        OwnedReplacement.hash(before), 9, 5, 90, 42)
    private val pair = OwnedReplacement.Review(source, target)
    private val root get() = File(temp.root, "replace").toPath()
    private val file by lazy { temp.newFile("copy.bin").apply { writeBytes(before) } }
    private var opens = 0
    private var writes = 0

    private fun replace(stopAfter: Int = Int.MAX_VALUE, permission: () -> Boolean = { true },
                        readback: Boolean = true, stage: ByteArray = after,
                        swap: Boolean = false, review: OwnedReplacement.Review = pair): Result =
        OwnedReplacement.execute(root, review, { stage }, {
            opens++
            val original = file
            val fd = RandomAccessFile(original, "rw")
            object : OwnedReplacement.Pinned {
                override fun unchanged(): Boolean {
                    if (swap && !OwnedReplacement.unused(root, target.operation)) {
                        check(original.renameTo(File(temp.root, "moved")))
                        original.writeText("foreign")
                    }
                    return original.readBytes().contentEquals(before)
                }
                override fun write(offset: Int, bytes: ByteArray, count: Int): Int {
                    assertFalse(OwnedReplacement.unused(root, target.operation))
                    if (writes >= stopAfter) throw java.io.IOException("lost")
                    writes++
                    fd.seek(offset.toLong())
                    val amount = minOf(count, 12_345)
                    fd.write(bytes, offset, amount)
                    return amount
                }
                override fun sync() = fd.fd.sync()
                override fun close() = fd.close()
            }
        }, permission, { readback && file.readBytes().contentEquals(after) })

    private fun checkCold() = OwnedReplacement.inspect(root, target.operation) { intent ->
        assertTrue(intent.finalSize >= intent.size)
        assertEquals(listOf(target.row, target.size, target.device, target.inode), listOf(intent.row, intent.size, intent.device, intent.inode))
        file.length() to OwnedReplacement.hash(file.readBytes())
    }

    @Test fun exactShortWritesAndIndependentReadbackNeverReplay() {
        assertEquals(Result.VERIFIED, replace())
        assertArrayEquals(after, file.readBytes())
        assertTrue(writes > 3)
        assertEquals(Result.MATCH, checkCold())
        assertEquals(Result.BLOCKED, replace())
        assertEquals(1, opens)
    }

    @Test fun staleScopeOrUntrustedStagingDoesNotWrite() {
        assertEquals(Result.BLOCKED, replace(stage = before))
        assertEquals(0, opens)
        var calls = 0
        assertEquals(Result.BLOCKED, replace(permission = { ++calls < 3 }))
        assertEquals(0, writes)
        assertEquals(Result.ORIGINAL, checkCold())
    }

    @Test fun substitutionAfterIntentLeavesBothObjectsAlone() {
        assertEquals(Result.BLOCKED, replace(swap = true))
        assertEquals("foreign", file.readText())
        assertArrayEquals(before, File(temp.root, "moved").readBytes())
        assertEquals(Result.UNKNOWN, checkCold())
        assertEquals(0, writes)
    }

    @Test fun partialFailureAndColdReadRemainUncertain() {
        assertEquals(Result.UNKNOWN, replace(stopAfter = 1))
        assertArrayEquals(after.copyOf(12_345) + before.copyOfRange(12_345, before.size), file.readBytes())
        assertEquals(Result.UNKNOWN, checkCold())
        assertEquals(Result.BLOCKED, replace())
        assertEquals(1, writes)
    }

    @Test fun lostAcknowledgementRequiresFreshBytes() {
        assertEquals(Result.UNKNOWN, replace(readback = false))
        assertEquals(Result.MATCH, checkCold())
        file.writeBytes(before)
        assertEquals(Result.ORIGINAL, checkCold())
        file.writeText("foreign")
        assertEquals(Result.UNKNOWN, checkCold())
    }

    private val longer = ByteArray(118_007) { (it + 33).toByte() }
    private val growth = pair.copy(grow = true, source = source.copy(size = longer.size.toLong(),
        sha = OwnedReplacement.hash(longer)))

    @Test fun growthNeedsExplicitScopeAndBothLengthsSurviveRestart() {
        assertFalse(growth.copy(grow = false).valid())
        assertFalse(pair.copy(grow = true).valid())
        assertFalse(growth.copy(target = target.copy(size = longer.size + 1L)).valid())
        assertEquals(Result.UNKNOWN, replace(stage = longer, review = growth, readback = false))
        assertArrayEquals(longer, file.readBytes())
        assertEquals(Result.MATCH, checkCold())
        assertEquals(Result.BLOCKED, replace(stage = longer, review = growth))
        assertEquals(1, opens)
        file.writeBytes(before)
        assertEquals(Result.ORIGINAL, checkCold())
        assertEquals(Result.UNKNOWN, OwnedReplacement.inspect(root, target.operation) { intent ->
            intent.size to growth.source.sha
        })
    }

    @Test fun interruptionAfterGrowthCannotAuthorizeAnotherWrite() {
        assertEquals(Result.UNKNOWN, replace(stage = longer, review = growth, stopAfter = 7))
        assertTrue(file.length() > before.size && file.length() < longer.size)
        assertArrayEquals(longer.copyOf(file.length().toInt()), file.readBytes())
        assertEquals(Result.UNKNOWN, checkCold())
        assertEquals(Result.BLOCKED, replace(stage = longer, review = growth))
        assertEquals(1, opens)
    }

    @Test fun partialGrowthNeedsBothFullSourceAndStablePrefixOnTheReviewedTarget() {
        assertEquals(Result.UNKNOWN, replace(stage = longer, review = growth, stopAfter = 7))
        val partial = file.readBytes()
        fun inspect(staged: ByteArray, changed: Boolean = false): Result? {
            var reads = 0
            return OwnedReplacement.inspect(root, target.operation, source = { intent ->
                assertEquals(source.operation, intent.sourceOperation)
                assertEquals(source.inode, intent.sourceInode)
                staged
            }) {
                val bytes = if (++reads > 1 && changed) longer else file.readBytes()
                bytes.size.toLong() to OwnedReplacement.hash(bytes)
            }
        }
        assertEquals(Result.PREFIX, inspect(longer))
        assertEquals(Result.UNKNOWN, inspect(longer, changed = true))
        assertEquals(Result.UNKNOWN, inspect(longer.copyOf().apply { this[lastIndex] = 0 }))
        file.writeBytes(partial.copyOf().apply { this[0] = 11 })
        assertEquals(Result.UNKNOWN, inspect(longer))
        file.writeBytes(partial)
        val journal = root.resolve("${target.operation}.log").toFile()
        journal.writeText(journal.readText().replace(source.operation, "c".repeat(32)))
        assertEquals(Result.UNKNOWN, OwnedReplacement.inspect(root, target.operation) { throw AssertionError("damaged intent reached provider") })
        assertEquals(Result.BLOCKED, replace(stage = longer, review = growth))
        assertArrayEquals(partial, file.readBytes())
        assertEquals(1, opens)
    }

    @Test fun legacyGrowthAndEqualLengthRemainReadOnly() {
        for ((version, value) in listOf("REPLACE1" to pair, "REPLACE2" to growth)) {
            val location = temp.newFolder(version).toPath()
            val parts = value.intent().split(' ')
            val legacy = listOf(version) + parts.subList(1, if (version == "REPLACE1") 10 else 11)
            location.resolve("${target.operation}.log").toFile().writeText(legacy.joinToString(" ") + "\n")
            assertEquals(Result.MATCH, OwnedReplacement.inspect(location, target.operation) {
                value.source.size to value.source.sha
            })
            assertEquals(Result.ORIGINAL, OwnedReplacement.inspect(location, target.operation) { target.size to target.sha })
            assertFalse(OwnedReplacement.unused(location, target.operation))
        }
    }

    @Test fun ambiguousOrUnsupportedPairsAreRejected() {
        for (bad in listOf(target.copy(inode = source.inode), target.copy(row = source.row),
            target.copy(size = source.size + 1), target.copy(mime = "text/plain"),
            target.copy(sha = source.sha), target.copy(operation = source.operation),
            target.copy(name = "changed.txt"), target.copy(size = 0))) {
            assertFalse(pair.copy(target = bad).valid())
        }
        assertFalse(pair.copy(target = target.copy(size = 9_000_000), source = source.copy(size = 9_000_000)).valid())
    }
}
