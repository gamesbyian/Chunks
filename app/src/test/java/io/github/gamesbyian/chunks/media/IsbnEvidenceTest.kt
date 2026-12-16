package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.media.providers.OpenLibraryProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IsbnEvidenceTest {
    @Test fun checksumsAndIsbn10Conversion() {
        assertEquals("9780385086950", Isbn.normalize("978-0-385-08695-0"))
        assertEquals("9780385086950", Isbn.normalize("0385086954"))
        assertEquals("9780140328721", Isbn.normalize("0-14-032872-6"))
        assertNull(Isbn.normalize("9780385086951")); assertNull(Isbn.normalize("0385086955")); assertNull(Isbn.normalize("1234567"))
    }

    @Test fun bookNamesCarryTheIsbnOutOfTheTitle() {
        val r = MediaRecognizer.recognize("Stephen King - Carrie (9780385086950).epub")
        assertEquals(MediaKind.BOOK, r.kind); assertEquals("9780385086950", r.isbn); assertEquals("Carrie", r.title)
        assertNull("Films never take an ISBN", MediaRecognizer.recognize("Carrie.1976.0385086954.1080p.mkv").isbn)
        assertNull("Invalid checksum", MediaRecognizer.recognize("Carrie 9780385086951.epub").isbn)
        val q = (MediaQuerySanitizer.fromRecognition(r) as MediaQueryDecision.Allowed).query
        assertEquals("9780385086950", q.isbn); assertTrue(q.canonical.endsWith("|isbn:9780385086950"))
    }

    @Test fun openLibraryTriesTheIsbnFirstThenTheTitle() {
        val doc = """{"docs":[{"key":"/works/OL81633W","title":"Carrie","author_name":["Stephen King"],"author_key":["OL2162284A"],"first_publish_year":1974}]}"""
        val r = MediaRecognizer.recognize("Stephen King - Carrie (9780385086950).epub")
        val q = (MediaQuerySanitizer.fromRecognition(r) as MediaQueryDecision.Allowed).query
        val hit = FakeMediaHttp().on("q=isbn:9780385086950", body = doc)
        val found = OpenLibraryProvider().search(q, hit) as MediaProviderOutcome.Found
        assertEquals("OL81633W", found.candidates.single().ref.externalId)
        assertEquals(1, hit.requests.size)
        val miss = FakeMediaHttp().on("q=isbn:", body = """{"docs":[]}""").on("title=Carrie", body = doc)
        assertTrue(OpenLibraryProvider().search(q, miss) is MediaProviderOutcome.Found)
        assertEquals(2, miss.requests.size)
    }
}
