package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication.RowMismatch
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication.Stage
import java.io.FileNotFoundException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** An uncertain export keeps only a fixed stage and allowlisted row tokens. */
class LocalSingleZipForensicCauseTest {
    @Test fun aRowMismatchReportsItsStageFieldsAndLengthCategoryOnly() {
        assertEquals("stage=final-identity; category=provider-size:observed-zero",
            LocalSingleZipMediaStoreExport.forensicCause(Stage.FINAL_IDENTITY,
                RowMismatch(listOf("provider-size"), "observed-zero")))
        assertEquals("stage=pending-identity; category=mime-type,pending-state",
            LocalSingleZipMediaStoreExport.forensicCause(Stage.PENDING_IDENTITY,
                RowMismatch(listOf("mime-type", "pending-state"), null)))
    }

    @Test fun providerAndDescriptorTextIsNeverRecorded() {
        val secret = "/storage/emulated/0/Download/Chunks Exports/private-name.mkv"
        for (error in listOf(IOException(secret), FileNotFoundException(secret),
                SecurityException("content://media/external/downloads/42 $secret"))) {
            val cause = LocalSingleZipMediaStoreExport.forensicCause(Stage.PENDING_WRITE, error)
            assertEquals("stage=pending-write; category=unclassified", cause)
            assertFalse(cause.contains("private-name"))
        }
    }
}
