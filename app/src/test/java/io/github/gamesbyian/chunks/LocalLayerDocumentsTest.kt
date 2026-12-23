package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalPeerLayers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalLayerDocumentsTest {
    private val first = Uri.parse("content://provider.example/folder/a")
    private val next = Uri.parse("content://other.example/another/a")

    @Test fun assembleAcrossProvidersAndRejectWholeInvalidPicks() = runBlocking {
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        val initial = requireNotNull(addLayerDocuments(emptyList(), listOf(first)))
        assertNull(addLayerDocuments(initial, listOf(next, first)))
        assertNull(addLayerDocuments(initial, listOf(Uri.parse("file:///tmp/a"))))
        assertNull(addLayerDocuments(initial, List(32) { Uri.parse("content://files.example/$it") }))
        assertEquals(listOf(first), initial)
        val all = requireNotNull(addLayerDocuments(initial, listOf(next)))
        shadowOf(resolver).registerInputStream(first, byteArrayOf(1, 2).inputStream())
        shadowOf(resolver).registerInputStream(next, byteArrayOf(3).inputStream())
        val copies = requireNotNull(resolver.readLayerCopies(all))
        assertArrayEquals(byteArrayOf(1, 2), copies.first())
        assertArrayEquals(byteArrayOf(3), copies.last())
        shadowOf(resolver).registerInputStream(first, byteArrayOf(1).inputStream())
        shadowOf(resolver).registerInputStream(next, ByteArray(LocalPeerLayers.DOCUMENT_LIMIT).inputStream())
        assertNull(resolver.readLayerCopies(all))
    }
}
