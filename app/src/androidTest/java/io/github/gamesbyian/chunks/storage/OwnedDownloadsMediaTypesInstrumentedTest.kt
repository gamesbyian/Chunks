package io.github.gamesbyian.chunks.storage

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Every type extraction may save round-trips through the owned Downloads publisher on this API level. */
@RunWith(AndroidJUnit4::class)
class OwnedDownloadsMediaTypesInstrumentedTest {
    @Test fun everyExtractableTypeIsPublishedAndReadBackWithTheMimeMediaStoreKeeps() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val extensions = listOf("txt", "mp4", "mkv", "srt", "vtt") + OwnedMediaStoreDocumentPublication.extractedMediaExtensions
        val failures = mutableListOf<String>()
        val typed = mutableListOf<String>()
        val rows = mutableListOf<android.net.Uri>()
        // Executables and scripts are never typed for extraction.
        listOf("apk", "exe", "sh", "bat", "dex", "jar").forEach {
            assertNull(it, OwnedMediaStoreDocumentPublication.zipMemberMime("Setup.$it"))
        }
        try {
            for (extension in extensions) {
                for (name in listOf("Chunks type probe.$extension", "CHUNKS PROBE.${extension.uppercase()}")) {
                    val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(name) ?: continue
                    val bytes = "Chunks $name type probe\n".toByteArray()
                    val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString("") { "%02x".format(it.toInt() and 255) }
                    try {
                        val receipt = OwnedMediaStoreDocumentPublication.publishVerified(
                            context, name, mime, bytes.inputStream(), bytes.size.toLong(), sha)
                        rows += receipt.uri
                        val verdict = OwnedMediaStorePublicationJournal.assess(context, receipt.operationId).verdict
                        if (verdict != OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED) failures += "$name: $verdict"
                        else if (name.startsWith("Chunks")) typed += "$extension=$mime"
                    } catch (error: Exception) {
                        failures += "$name ($mime): ${error.message}"
                    }
                }
            }
        } finally {
            rows.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
        }
        Log.i("ChunksStorageTypes", "api=${android.os.Build.VERSION.SDK_INT} types=${typed.joinToString(",")}")
        assertEquals(emptyList<String>(), failures)
        // The common release types are typed on every supported API level.
        listOf("avi", "mp3", "flac", "jpg", "png", "pdf", "epub", "zip").forEach { extension ->
            assertTrue("$extension untyped: $typed", typed.any { it.startsWith("$extension=") })
        }
    }
}
