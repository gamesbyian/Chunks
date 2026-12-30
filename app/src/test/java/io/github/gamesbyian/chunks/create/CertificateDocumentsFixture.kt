package io.github.gamesbyian.chunks.create

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.robolectric.shadows.ShadowContentResolver

/** Real descriptor backing for the Create certificate picker and bounded import tests. */
internal class CertificateDocumentsFixture(context: Context, private val directory: File) {
    private val authority = "chunks.fixture.certificate"

    init {
        val provider = object : ContentProvider() {
            override fun onCreate() = true

            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                assertEquals("r", mode)
                val name = uri.lastPathSegment ?: throw FileNotFoundException()
                return ParcelFileDescriptor.open(File(directory, name), ParcelFileDescriptor.MODE_READ_ONLY)
            }

            override fun getType(uri: Uri) = "application/x-x509-ca-cert"
            override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
        }
        provider.attachInfo(context, ProviderInfo().apply { authority = this@CertificateDocumentsFixture.authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    fun document(name: String, bytes: ByteArray): Uri {
        File(directory, name).writeBytes(bytes)
        return Uri.Builder().scheme("content").authority(authority).appendPath(name).build()
    }
}
