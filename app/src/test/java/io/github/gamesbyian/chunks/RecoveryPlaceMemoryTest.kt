package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecoveryPlaceMemoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val memory = RecoveryPlaceMemory(context)
    private val rules = RemotePathRuleStore(context)

    private fun rule(root: String = "/home/me/media", tree: String = "sftp-route-a") =
        RemotePathRule(root, tree, RemotePathRule.Proof("a".repeat(40), 1, 1, 1))

    private fun prefs() = context.getSharedPreferences("chunks_recovery_places_v1", Context.MODE_PRIVATE)

    @Before fun clean() {
        prefs().edit().clear().commit()
        context.getSharedPreferences(RemotePathRuleStore.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun onlyTheSameAccountsSameFolderSeesAnEarlierFind() {
        val mine = RecoveryPlaceMemory.remote("one", rule())
        assertEquals("the first search works without any", emptyList<String>(), memory.earlier(mine, "/home/me/media"))
        memory.remember(mine, "/home/me/media", "/home/me/media/TV/Show")
        assertEquals(listOf("/home/me/media/TV/Show"), memory.earlier(mine, "/home/me/media"))
        for (other in listOf(RecoveryPlaceMemory.remote("two", rule()), RecoveryPlaceMemory.remote("one", rule(tree = "sftp-route-b")),
            RecoveryPlaceMemory.remote("one", rule(root = "/home/me")), RecoveryPlaceMemory.device("/home/me/media")))
            assertEquals(emptyList<String>(), memory.earlier(other, "/home/me/media"))
        // Neither the account nor the server can be read back from a key.
        assertTrue(prefs().all.keys.none { "one" == it || "sftp" in it || "/" in it })
    }

    @Test fun removingAccessForgetsWhatItFound() {
        fun found(client: String, rule: RemotePathRule) = memory.earlier(RecoveryPlaceMemory.remote(client, rule), rule.remoteRoot)
        fun remember(client: String, rule: RemotePathRule) =
            memory.remember(RecoveryPlaceMemory.remote(client, rule), rule.remoteRoot, rule.remoteRoot + "/TV")
        assertTrue(rules.add("one", rule()))
        remember("one", rule()); remember("two", rule())
        assertTrue(rules.remove("one", rule()))
        assertEquals(emptyList<String>(), found("one", rule()))
        assertEquals(1, found("two", rule()).size)
        assertTrue(rules.add("one", rule()))
        assertEquals("the same access set up again starts afresh", emptyList<String>(), found("one", rule()))
        remember("one", rule())
        assertTrue(rules.replace("one", rule(), rule(tree = "sftp-route-b")))
        assertEquals(emptyList<String>(), found("one", rule()))
        RemoteProfileForget.keepNothing(context, null, io.github.gamesbyian.chunks.model.EnvironmentId("two"))
        assertEquals(emptyList<String>(), found("two", rule()))
        val device = RecoveryPlaceMemory.device("/storage/x")
        memory.remember(device, "/storage/x", "/storage/x/TV")
        LocalDownloadPlaces.forget(context)
        assertEquals(emptyList<String>(), memory.earlier(device, "/storage/x"))
    }

    @Test fun itStaysSmallAndRefusesWhatIsNotBelowTheRoot() {
        val scope = RecoveryPlaceMemory.device("/r")
        for (bad in listOf("/other/TV", "/r2/TV", "/r/../etc", "/r/" + "x".repeat(3_000))) memory.remember(scope, "/r", bad)
        assertEquals(emptyList<String>(), memory.earlier(scope, "/r"))
        for (at in 1..9) memory.remember(scope, "/r", "/r/$at")
        memory.remember(scope, "/r", "/r/8")
        assertEquals(listOf("/r/8", "/r/9", "/r/7", "/r/6"), memory.earlier(scope, "/r"))
        for (at in 1..60) memory.remember(RecoveryPlaceMemory.device("/root$at"), "/root$at", "/root$at/TV")
        assertEquals(RecoveryPlaceMemory.MAX_SCOPES, prefs().all.size)
        assertEquals(1, memory.earlier(RecoveryPlaceMemory.device("/root60"), "/root60").size)
        prefs().edit().putString(scope.key, "{damaged").commit()
        assertEquals(emptyList<String>(), memory.earlier(scope, "/r"))
        prefs().edit().putInt(scope.key, 3).commit()
        assertEquals(emptyList<String>(), memory.earlier(scope, "/r"))
    }

    @Test fun aWholeFoldersMoveIsKeptAtTheFolderThatMoved() {
        val scope = RecoveryPlaceMemory.device("/r")
        fun moved() = memory.moved(scope, "/r")
        memory.remember(scope, "/r", "/r/new/tv", "/r/done/tv/Show A" to "/r/new/tv/Show A")
        assertEquals(listOf("/r/done" to "/r/new"), moved())
        assertEquals(listOf("/r/new/tv"), memory.earlier(scope, "/r"))
        // Gathered files and folders outside this root say nothing about a move.
        memory.remember(scope, "/r", "/r/x")
        memory.remember(scope, "/r", "/r/x", "/other/a" to "/r/x")
        memory.remember(scope, "/r", "/r/x", "/r/x" to "/r/x")
        memory.remember(scope, "/r", "/r/x", "/r/../a" to "/r/x")
        assertEquals(listOf("/r/done" to "/r/new"), moved())
        memory.remember(scope, "/r", "/r/newer", "/r/done/B" to "/r/newer/B")
        assertEquals("the last answer for a folder replaces the one before", listOf("/r/done" to "/r/newer"), moved())
        memory.remember(scope, "/r", "/r/done", "/r/newer/B" to "/r/done/B")
        assertEquals("moved back", listOf("/r/newer" to "/r/done"), moved())
        memory.remember(scope, "/r", "/r/archive/q", "/r/q/Z" to "/r/archive/q/Z")
        assertEquals("everything went one folder down", "/r" to "/r/archive", moved().first())
        for (at in 1..9) memory.remember(scope, "/r", "/r/n$at", "/r/o$at/J" to "/r/n$at/J")
        assertEquals(RecoveryPlaceMemory.MAX_FOLDERS, moved().size)
        assertEquals(emptyList<Pair<String, String>>(), memory.moved(RecoveryPlaceMemory.device("/r2"), "/r2"))
        memory.forgetDevice()
        assertEquals(emptyList<Pair<String, String>>(), moved())
        // Saved before moves were kept.
        prefs().edit().putString(scope.key, """{"at":1,"in":["TV"]}""").commit()
        assertEquals(listOf("/r/TV"), memory.earlier(scope, "/r"))
        assertEquals(emptyList<Pair<String, String>>(), moved())
    }
}
