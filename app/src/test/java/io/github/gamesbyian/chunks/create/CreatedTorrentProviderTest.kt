package io.github.gamesbyian.chunks.create

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CreatedTorrentProviderTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var provider: CreatedTorrentProvider

    @Before fun register() {
        provider = Robolectric.setupContentProvider(CreatedTorrentProvider::class.java, CreatedTorrentProvider.authority(context))
    }

    @Test fun oldTorrentUrisRemainReadOnly() {
        val uri = Uri.Builder().scheme("content")
            .authority(CreatedTorrentProvider.authority(context)).appendPath("Season (2).torrent").build()
        assertEquals("application/x-bittorrent", provider.getType(uri))
        try { provider.openFile(uri, "w"); fail("must be read-only") } catch (_: SecurityException) { }
    }

    @Test fun refusesEverythingOutsideItsFolderOrNotATorrent() {
        File(context.cacheDir, "secret.torrent").writeText("x")
        File(CreatedTorrentProvider.folder(context).apply { mkdirs() }, "notes.txt").writeText("x")
        val base = "content://" + CreatedTorrentProvider.authority(context)
        for (path in listOf("/..%2Fsecret.torrent", "/notes.txt", "/a/b.torrent", "/missing.torrent")) try {
            provider.openFile(Uri.parse(base + path), "r")
            fail("should refuse $path")
        } catch (_: FileNotFoundException) { }
    }
}
