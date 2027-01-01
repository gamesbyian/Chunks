package io.github.gamesbyian.chunks

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import org.robolectric.shadows.ShadowContentResolver

/**
 * Serves picked and shared test documents from a real provider. The app reads documents through
 * asset descriptors, which Robolectric's registerInputStream shortcut does not supply.
 */
internal object TestDocuments {
    private class Document(val file: File, val opening: () -> Unit)
    private val documents = ConcurrentHashMap<Uri, Document>()

    /** [opening] runs on the reading thread before the descriptor is handed out. */
    fun register(uri: Uri, bytes: ByteArray, opening: () -> Unit = {}) {
        val file = File.createTempFile("test-document", null).apply { deleteOnExit(); writeBytes(bytes) }
        documents[uri] = Document(file, opening)
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                val document = documents[uri] ?: throw FileNotFoundException(uri.toString())
                document.opening()
                return ParcelFileDescriptor.open(document.file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun getType(uri: Uri): String? = null
            override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
        }
        val authority = requireNotNull(uri.authority)
        provider.attachInfo(ApplicationProvider.getApplicationContext(), ProviderInfo().also { it.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }
}
