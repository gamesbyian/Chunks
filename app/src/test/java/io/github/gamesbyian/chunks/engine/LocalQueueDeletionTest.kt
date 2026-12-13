package io.github.gamesbyian.chunks.engine

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalQueueDeletionTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun fileSetIncludesSizesAndBackingIdentityWithoutPrintingPaths() {
        val first = root.newFile("private-name").apply { writeBytes(ByteArray(127)) }
        val second = root.newFile("second").apply { writeBytes(ByteArray(17)) }
        val files = listOf(first, second)
        val scope = LocalQueueDeletion.capture(files) as LocalQueueDeletion.Scope
        assertEquals(144L, scope.bytes)
        assertEquals(listOf(127L, 17L), scope.files.map { it.bytes })
        assertEquals(scope, LocalQueueDeletion.capture(files))
        assertFalse("private-name" in scope.files.toString() + scope)
        second.appendBytes(byteArrayOf(1))
        assertNotEquals(scope, LocalQueueDeletion.capture(files))
        val changed = LocalQueueDeletion.capture(files)
        Files.move(first.toPath(), root.root.resolve("prior").toPath())
        first.writeBytes(ByteArray(127))
        assertNotEquals(changed, LocalQueueDeletion.capture(files))
    }

    @Test fun refuseUnsafeDisplayMissingAndRepeatedBacking() {
        val file = root.newFile("file")
        val link = Files.createSymbolicLink(root.root.resolve("link").toPath(), file.toPath()).toFile()
        val alias = Files.createLink(root.root.resolve("alias").toPath(), file.toPath()).toFile()
        for (files in listOf(emptyList(), listOf(file, alias), listOf(file, file), listOf(link),
            listOf(root.root), listOf(root.root.resolve("absent")), listOf(root.newFile("look\u202ealike")))) {
            assertTrue(LocalQueueDeletion.capture(files) is LocalQueueDeletion.Blocked)
        }
    }
}
