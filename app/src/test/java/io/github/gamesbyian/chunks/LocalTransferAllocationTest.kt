package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalTransferAllocationTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(index: Int, name: String) = LocalTransferFile(index, name, 8192, 8192, true)

    @Test fun sparseAndLinkedPathsCountOnceAndUnlistedFilesStayOutsideTheSurvey() {
        val first = temp.newFile("first").apply { writeBytes(ByteArray(8192)) }.toPath()
        Files.createLink(first.resolveSibling("second"), first)
        Files.createLink(first.resolveSibling("outside"), first)
        temp.newFile("unlisted")
        val files = listOf(file(0, "first"), file(1, "second"), file(2, "missing"))
        val report = inspectLocalAllocation(temp.root, files) { path, length, totals ->
            assertTrue(Files.isSameFile(path, first))
            totals.add(1, 7, length, 8, 3)
        }
        assertEquals(LocalFileDiskCheck.Allocation(8192L, 4096L, 1, true), report.allocation)
        assertEquals(1, report.count(LocalFileDiskCheck.Status.MISSING))
    }

    @Test fun unsafeOrUnstableEvidenceWithholdsTotalsWithoutLosingFileResults() {
        val first = temp.newFile("first").apply { writeBytes(ByteArray(8192)) }.toPath()
        Files.createSymbolicLink(first.resolveSibling("link"), first)
        val unsafe = inspectLocalAllocation(temp.root, listOf(file(0, "link"), file(1, "../outside"))) { _, _, _ ->
            fail("unexpected path")
            false
        }
        assertEquals(2, unsafe.count(LocalFileDiskCheck.Status.UNSAFE_PATH))
        assertNull(unsafe.allocation)
        val failed = inspectLocalAllocation(temp.root, listOf(file(0, "first"))) { _, _, _ ->
            throw java.io.IOException()
        }
        assertNull(failed.allocation)
        assertEquals(1, failed.count(LocalFileDiskCheck.Status.PRESENT))
    }
}
