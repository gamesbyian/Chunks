package io.github.gamesbyian.chunks.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Offline negative controls for torn, reordered, forged and contradictory
 * app-private journal lines. Even a complete VERIFIED log has no right to
 * delete/write a provider URI; that requires fresh read-only observation.
 */
class OwnedMediaStorePublicationJournalTest {
    private val id = "a".repeat(32)
    private val name = "owned-recovery-" + "b".repeat(32) + ".txt"
    private val intent = "CHUNKS_MS1\tINTENT\t$id\t$name\ttext/plain\t4\t" +
        "c".repeat(64)
    @Test fun intentOnlyIsNeverACompletedPublication() {
        val result = OwnedMediaStorePublicationJournal.parse(id, listOf(intent))
        assertEquals(OwnedMediaStorePublicationJournal.Phase.INTENT, result?.phase)
        assertNull(result?.rowUri)
    }
    @Test fun missingOrTornAndForgedIntentAreRejected() {
        assertNull(OwnedMediaStorePublicationJournal.parse(id, emptyList()))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(intent.dropLast(3))))
        assertNull(OwnedMediaStorePublicationJournal.parse("d".repeat(32), listOf(intent)))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent.replace(name, "../outside.txt"))))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent.replace("text/plain", "application/x-unsafe"))))
    }
    @Test fun mediaReceiptsRequireExactTypeAndASafeName() {
        val media = intent.replace(".txt\ttext/plain", ".mp4\tvideo/mp4")
        assertEquals("video/mp4", OwnedMediaStorePublicationJournal.parse(id, listOf(media))?.mime)
        assertNull(OwnedMediaStorePublicationJournal.parse(id,
            listOf(media.replace("video/mp4", "application/octet-stream"))))
        assertNull(OwnedMediaStorePublicationJournal.parse(id,
            listOf(media.replace("owned-recovery-", "nested/owned-recovery-"))))
        // Plex batches publish videos and subtitles as flat members (#3681); other extracted types stay ZIP-only.
        assertEquals("video/mp4", OwnedMediaStoreDocumentPublication.flatMemberMime("archive.mp4"))
        assertNull(OwnedMediaStoreDocumentPublication.flatMemberMime("archive.mp3"))
        assertNull(OwnedMediaStoreDocumentPublication.flatMemberMime("archive.exe"))
        assertNull(OwnedMediaStoreDocumentPublication.flatMemberMime("nested/archive.mp4"))
        assertEquals("video/mp4", OwnedMediaStoreDocumentPublication.zipMemberMime("archive.mp4"))
        val legacySubtitle = intent.replace(".txt\ttext/plain", ".srt\ttext/plain")
        assertEquals("text/plain", OwnedMediaStorePublicationJournal.parse(id, listOf(legacySubtitle))?.mime)
        assertNull(OwnedMediaStorePublicationJournal.parse(id,
            listOf(legacySubtitle.replace("text/plain", "video/mp4"))))
    }
    @Test fun zeroByteIntentRequiresTheExactEmptyDigest() {
        val zero = intent.replace("\t4\t", "\t0\t")
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(zero)))
        val emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val parsed = OwnedMediaStorePublicationJournal.parse(id,
            listOf(zero.replace("c".repeat(64), emptySha256)))
        assertEquals(0L, parsed?.expectedSize)
        assertEquals(emptySha256, parsed?.expectedSha256)
        assertEquals(OwnedMediaStorePublicationJournal.Phase.INTENT, parsed?.phase)
    }
    @Test fun outOfOrderOrDuplicatedPublicationTransitionsAreRejected() {
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent, "CHUNKS_MS1\tSYNCED")))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent, "CHUNKS_MS1\tPUBLISH")))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent, "CHUNKS_MS1\tVERIFIED")))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent, intent)))
        assertNull(OwnedMediaStorePublicationJournal.parse(id, listOf(
            intent, "CHUNKS_MS1\tROW\tcontent://unowned/123")))
    }
}
