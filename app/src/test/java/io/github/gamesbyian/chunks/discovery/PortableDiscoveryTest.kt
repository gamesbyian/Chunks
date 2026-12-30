package io.github.gamesbyian.chunks.discovery

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.PortableSettingsFile
import io.github.gamesbyian.chunks.SealingKeys
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O098: Discover lists move in the settings file. Anything that is, or could be, a credential stays behind. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableDiscoveryTest {
    private class Keys(seed: Int = 1) : SealingKeys {
        var available = true
        var writable = true
        private val k = SecretKeySpec(ByteArray(32) { (it * seed).toByte() }, "AES")
        override fun encryptionKey(): SecretKey = if (available && writable) k else error("unavailable")
        override fun decryptionKey(): SecretKey? = k.takeIf { available }
        override fun erase() {}
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val keys = Keys()
    private fun feeds(k: SealingKeys = keys) = FeedSubscriptionStore(context, k) { k }
    private fun filters(k: SealingKeys = keys) = DiscoverySavedFilterStore(context, k)
    private fun searches(k: SealingKeys = keys) = DiscoverySavedFilterStore(context, k, DiscoverySavedFilterStore.SEARCH_PREFS, "search")
    private val prefs = listOf(FeedSubscriptionStore.PREFS, DiscoverySavedFilterStore.PREFS, DiscoverySavedFilterStore.SEARCH_PREFS)
    private fun wipe() = prefs.forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }

    @Before fun reset() = wipe()

    @Test fun onlyPlainlyPublicAddressesAreIncluded() {
        for (url in listOf("https://example.org/rss", "https://feeds.example.org/linux-distributions-iso/rss.xml",
            "https://example.org/?page=rss&c=1_2&f=2&q=ubuntu"))
            assertTrue(url, PortableDiscovery.publicAddress(url))
        for (url in listOf("https://rss.example.org/3f2a9c1b7d4e8f60a1b2", "https://example.org/rss?passkey=abc", "https://example.org/rss?u=1;tp=abcd",
            "https://example.org/rss?q=3f2a9c1b7d4e", "https://user:pass@example.org/rss", "http://example.org/rss",
            "https://example.org/get/%33f2a9c1b7d4e8f60", "https://example.org/rss?q=%33f2a9c1b7d4e", "https://example.org/rss#x"))
            assertFalse(url, PortableDiscovery.publicAddress(url))
    }

    @Test fun listsMoveOnceAndCredentialsStayBehind() {
        feeds().add("Public", "https://example.org/rss")
        feeds().add("Passkey", "https://example.org/rss/3f2a9c1b7d4e8f60a1b2")
        feeds().add("Signed", "https://signed.example.org/rss", signIn = DownloadSignIn(
            requireNotNull(DownloadSignIn.origin("https://signed.example.org/rss")), DownloadSignIn.Kind.COOKIE, "session", "sample-token", null))
        feeds().add("Indexer", "https://indexer.example.org/api", kind = FeedSubscription.Kind.TORZNAB, apiKey = "sample-key")
        assertEquals(1, filters().addAll(listOf("linux -beta"))?.added)
        assertEquals(1, searches().addAll(listOf("ubuntu desktop"))?.added)

        val saved = PortableDiscovery.read(context, feeds(), filters(), searches())
        assertEquals(3, saved.left)
        val export = requireNotNull(PortableSettingsFile.export(null, null, null, null, emptyList(), discovery = saved))
        for (secret in listOf("3f2a9c1b7d4e", "signed.example", "indexer.example", "sample")) assertFalse(secret, secret in export.text)
        assertEquals(listOf("3 feeds or indexers with private or unclear addresses were left out."), export.notes)

        val contents = requireNotNull(requireNotNull(PortableSettingsFile.parse(export.text)).discovery)
        wipe()
        assertEquals(PortableDiscovery.Added(1, 1, 1, false), PortableDiscovery.add(context, contents, feeds(), filters(), searches()))
        assertEquals(listOf("https://example.org/rss"), feeds().list().map { it.url })
        assertEquals(listOf("linux -beta"), filters().list())
        assertEquals(listOf("ubuntu desktop"), searches().list())
        assertEquals(PortableDiscovery.Added(0, 0, 0, false), PortableDiscovery.add(context, contents, feeds(), filters(), searches()))
    }

    @Test fun temporaryEntriesStayOutOfPortableExportsAndBackgroundRules() {
        val feeds = feeds()
        val filters = filters()
        val searches = searches()
        feeds.add("Durable", "https://durable.example/rss")
        filters.add("durable filter")
        searches.add("durable search")

        keys.writable = false
        assertTrue(feeds.add("Temporary", "https://volatile.example/rss") is FeedSubscriptionStore.Saved.MemoryOnly)
        assertEquals(DiscoverySavedFilterStore.Saved.MemoryOnly, filters.add("temporary filter"))
        assertEquals(DiscoverySavedFilterStore.Saved.MemoryOnly, searches.add("temporary search"))
        keys.writable = true

        assertEquals(listOf("https://durable.example/rss", "https://volatile.example/rss"), feeds.list().map { it.url })
        assertEquals(listOf("durable filter", "temporary filter"), filters.list())
        assertEquals(listOf("durable search", "temporary search"), searches.list())
        assertTrue(filters.confirmed().isEmpty())
        assertTrue(searches.confirmed().isEmpty())
        val export = PortableDiscovery.read(context, feeds, filters, searches)
        assertEquals(listOf("https://durable.example/rss"), export.contents.feeds.map { it.url })
        assertEquals(listOf("durable filter"), export.contents.filters)
        assertEquals(listOf("durable search"), export.contents.searches)
    }

    @Test fun unreadableSavedChoicesCannotBeReplacedByManualEdits() {
        val feeds = feeds()
        val filters = filters()
        feeds.add("Saved", "https://saved.example/rss")
        filters.add("saved filter")
        val before = prefs.map { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap() }
        keys.available = false
        assertTrue(feeds.add("Changed", "https://new.example/rss") is FeedSubscriptionStore.Saved.Refused)
        assertTrue(filters.add("changed filter") is DiscoverySavedFilterStore.Saved.Refused)
        assertFalse(filters.remove("saved filter"))
        assertEquals(before, prefs.map { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap() })
        keys.available = true
        assertEquals(listOf("https://saved.example/rss"), feeds.list().map { it.url })
        assertEquals(listOf("saved filter"), filters.confirmed())
    }

    @Test fun aFileThatCarriesAPrivateAddressIsRefused() {
        fun file(address: String) = JSONObject().put("format", PortableSettingsFile.FORMAT).put("version", 1).put("parts", JSONObject()
            .put("discovery", JSONObject("""{"feeds":[{"name":"A","address":"$address"}]}"""))).toString()
        assertNotNull(PortableSettingsFile.parse(file("https://example.org/rss")))
        assertNull(PortableSettingsFile.parse(file("https://example.org/rss?passkey=1")))
    }

    @Test fun listsThatCannotBeOpenedOrSavedAreNeverReplaced() {
        feeds().add("Mine", "https://mine.example.org/rss")
        filters().addAll(listOf("mine"))
        val before = prefs.map { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toString() }
        val contents = PortableDiscovery.Contents(listOf(PortableDiscovery.Feed("New", "https://example.org/rss")), listOf("new"), listOf("new"))
        val other = Keys(seed = 3)
        val gone = Keys().apply { available = false }
        assertEquals(2, PortableDiscovery.read(context, feeds(other), filters(other), searches(other)).unreadable)
        gone.let { k ->
            assertEquals(PortableDiscovery.Added(0, 0, 0, true), PortableDiscovery.add(context, contents, feeds(k), filters(k), searches(k)))
            assertEquals(before, prefs.map { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toString() })
        }
        val added = PortableDiscovery.add(context, contents, feeds(other), filters(other), searches(other))
        assertEquals(PortableDiscovery.Added(0, 0, 1, true), added)
        assertEquals(before.take(2), prefs.take(2).map { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toString() })
        // A full list keeps what is saved and says how many did not fit.
        val many = filters().addAll((1..DiscoverySavedFilterStore.MAX).map { "word $it" })
        assertEquals(DiscoverySavedFilterStore.MAX - 1 to 1, many?.let { it.added to it.left })
        assertEquals("mine", filters().list().first())
    }
}
