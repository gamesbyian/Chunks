package io.github.gamesbyian.chunks.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** F03: which path rTorrent will use for a chosen folder, before anything is sent. */
class RTorrentFolderTest {
    private fun folder(multi: Boolean, name: String = "Show") = RTorrentFolder("/old/Show", true, multi, name, 10L, 5L)

    @Test fun severalFilesLiveInTheTorrentsOwnFolderUnderTheChosenOne() {
        val several = folder(multi = true)
        assertEquals("/new/Show", several.within("/new"))
        assertEquals("/new/Show", several.within("/new/"))
        assertEquals("choosing the torrent's own folder means the one around it", "/new/Show", several.within("/new/Show"))
        assertEquals("/new", several.parent("/new/Show"))
        assertEquals("/new/Showcase/Show", several.within("/new/Showcase"))
        assertEquals("/new/Show", several.owns("/new/Show"))
    }

    @Test fun oneFileLivesInTheChosenFolderItself() {
        val one = folder(multi = false)
        assertEquals("/new", one.within("/new"))
        assertEquals("a folder with the file's name is only a folder", "/new/Show", one.within("/new/Show"))
        assertEquals("/new/Show", one.owns("/new"))
    }

    @Test fun anUnusablePathOrNameIsNeverSent() {
        for (path in listOf("", "/", "relative", "/a/../b", "/a//b", "/a\nb", "/a\\b", "/./a")) assertNull(path, folder(true).within(path))
        for (name in listOf("", ".", "..", "a/b", "a\nb")) assertNull(name, folder(true, name).within("/new"))
        assertNull("nothing is left above the torrent's folder", folder(true).within("/Show"))
    }
}
