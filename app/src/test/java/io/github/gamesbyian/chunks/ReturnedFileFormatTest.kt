package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.LanguagePack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReturnedFileFormatTest {
    private val app = "io.github.gamesbyian.chunks"

    @Test fun onlyAnUnambiguousOuterFormatIsFound() {
        for ((text, expected) in listOf(
            """{"format":"a"}""" to "a",
            """ { "x" : {"format":"inner"}, "y":["format","b"], "format" : "a" } """ to "a",
            """{"\u0066ormat":"a\u002db"}""" to "a-b",
            """{"note":"\"format\":\"b\"}","format":"a"}""" to "a",
            """{"format":"a","format":"b"}""" to null,
            """{"format":"a","\u0066ormat":{}}""" to null,
            """{"x":{"format":"inner"}}""" to null,
            """{"format":{"format":"inner"}}""" to null,
            """{"format":1}""" to null,
            """{"format":"a"}x""" to null,
            """{"format":"a"}{"format":"b"}""" to null,
            """{"format":"a"]""" to null,
            """{"format":"a" """ to null,
            """{"format":"a\""" to null,
            """{"format":"a\u00""" to null,
            """["format","a"]""" to null,
            "" to null
        )) assertEquals(text, expected, ReturnedFileFormat.of(text))
    }

    @Test fun nestingIsBoundedByTheStrictReaderAndNeverOverflowsTheStack() {
        fun nested(levels: Int) = """{"format":"a","x":""" + "[".repeat(levels) + "]".repeat(levels) + "}"
        assertEquals("a", ReturnedFileFormat.of(nested(32)))
        assertNull(ReturnedFileFormat.of(nested(33)))
        val hostile = """{"format":"${LanguagePack.FORMAT}","x":""" + "[{\"a\":".repeat(2_000_000)
        assertTrue(ReturnedFile.open(hostile, app) is ReturnedFile.Problem)
        val closed = """{"x":""" + "[".repeat(3_000_000) + "]".repeat(3_000_000) + ""","format":"${PortableSettingsFile.FORMAT}"}"""
        assertTrue(ReturnedFile.open(closed, app) is ReturnedFile.Problem)
    }

    @Test fun aLanguagePackLargerThanASettingsFileIsAccepted() {
        val pack = """{"format":"${LanguagePack.FORMAT}","messages":{""" +
            (0 until 40_000).joinToString(",") { "\"m$it\":\"" + "x".repeat(250) + "\"" } + "}}"
        assertTrue(pack.length > 10_000_000)
        assertEquals(pack, (ReturnedFile.open(pack, app) as ReturnedFile.Language).text)
        assertTrue(ReturnedFile.open(pack + " ".repeat(16 * 1024 * 1024 - pack.length), app) is ReturnedFile.Language)
        assertTrue(ReturnedFile.open(pack + " ".repeat(16 * 1024 * 1024 - pack.length + 1), app) is ReturnedFile.Problem)
    }

    @Test fun aKnownNameDoesNotReplaceTheStrictCheck() {
        for (format in listOf(PortableSettingsFile.FORMAT, PortableSetup.FORMAT)) {
            val problem = ReturnedFile.open("""{"format":"$format","version":1,"parts":{},"parts":{}}""", app)
            assertTrue((problem as ReturnedFile.Problem).message, "cannot use it" in problem.message)
        }
        assertTrue(ReturnedFile.open(byteArrayOf(0x7b, 0xC3.toByte(), 0x28, 0x7d), app) is ReturnedFile.Problem)
    }
}
