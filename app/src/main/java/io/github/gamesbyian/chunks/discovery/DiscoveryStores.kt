package io.github.gamesbyian.chunks.discovery

import android.content.Context
import android.util.Base64
import io.github.gamesbyian.chunks.AndroidKeystoreSealingKeys
import io.github.gamesbyian.chunks.SealedBlob
import io.github.gamesbyian.chunks.SealingKeys
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** One user-added RSS/Atom feed. [url] may hold a private passkey and is never displayed or logged whole. */
data class FeedSubscription(val id: String, val label: String, val url: String, val addedAtMillis: Long) {
    /** Host only: what the person sees as the outgoing endpoint (F06.08). */
    val host: String get() = runCatching { java.net.URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
    override fun toString(): String = "FeedSubscription(id=$id, host=$host, private url)"
}

/**
 * Saved feed subscriptions, sealed with their own device-bound AES-GCM key because a
 * private feed address is a credential. Kept while Discovery is off (D-DISCOVERY-20261029);
 * removed only by the person. When the key store is unavailable a subscription is kept
 * only in this process and the caller says so.
 */
class FeedSubscriptionStore internal constructor(context: Context, private val keys: SealingKeys) {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(ALIAS))

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Volatile private var volatileOnly: List<FeedSubscription>? = null

    /** Unreadable or tampered records read as no subscriptions; they are never guessed at. */
    @Synchronized fun list(): List<FeedSubscription> {
        volatileOnly?.let { return it }
        val packed = prefs.getString(K_RECORD, null) ?: return emptyList()
        return runCatching {
            val key = checkNotNull(keys.decryptionKey())
            val json = JSONArray(String(SealedBlob.open(key, Base64.decode(packed, Base64.NO_WRAP)), Charsets.UTF_8))
            (0 until minOf(json.length(), MAX)).map { i ->
                val o = json.getJSONObject(i)
                FeedSubscription(o.getString("id"), o.getString("label"), o.getString("url"), o.optLong("added", 0))
            }
        }.getOrDefault(emptyList())
    }

    sealed class Saved {
        data class Persisted(val subscription: FeedSubscription) : Saved()
        data class MemoryOnly(val subscription: FeedSubscription) : Saved()
        data class Refused(val message: String) : Saved()
    }

    @Synchronized fun add(label: String, url: String, now: Long = System.currentTimeMillis()): Saved {
        val check = io.github.gamesbyian.chunks.TorrentLinkCheck.inspect(url)
        if (check !is io.github.gamesbyian.chunks.TorrentLinkCheck.Fetchable) return Saved.Refused(when (check) {
            is io.github.gamesbyian.chunks.TorrentLinkCheck.Problem ->
                if (check.message == io.github.gamesbyian.chunks.TorrentLinkCheck.CREDENTIALS) DiscoveryFeedFetcher.CREDENTIALS
                else DiscoveryFeedFetcher.NOT_HTTPS
            else -> DiscoveryFeedFetcher.NOT_HTTPS
        })
        val current = list()
        val exact = url.trim()
        if (current.any { it.url == exact }) return Saved.Refused(DUPLICATE)
        if (current.size >= MAX) return Saved.Refused(FULL)
        val name = label.filterNot { it.isISOControl() }.trim().take(80).ifEmpty { check.uri.host.orEmpty() }
        val created = FeedSubscription(UUID.randomUUID().toString(), name, exact, now)
        return if (persist(current + created)) Saved.Persisted(created) else Saved.MemoryOnly(created)
    }

    @Synchronized fun remove(id: String): Boolean {
        val next = list().filterNot { it.id == id }
        persist(next)
        return list().none { it.id == id }
    }

    private fun persist(all: List<FeedSubscription>): Boolean {
        if (volatileOnly != null) { volatileOnly = all; return false }
        val json = JSONArray()
        all.forEach { json.put(JSONObject().put("id", it.id).put("label", it.label).put("url", it.url).put("added", it.addedAtMillis)) }
        return runCatching {
            val sealed = SealedBlob.seal(keys.encryptionKey(), json.toString().toByteArray(Charsets.UTF_8))
            check(prefs.edit().putString(K_RECORD, Base64.encodeToString(sealed, Base64.NO_WRAP)).commit())
            true
        }.getOrElse {
            // Never leave an older sealed list that disagrees with what the person now sees.
            prefs.edit().remove(K_RECORD).commit()
            volatileOnly = all
            false
        }
    }

    internal companion object {
        /** Persisted alias; changing it strands saved subscriptions. */
        const val ALIAS = "chunks_discovery_feeds_v1"
        const val PREFS = "chunks_discovery_feeds_v1"
        const val K_RECORD = "sealed_subscriptions"
        const val MAX = 50
        const val DUPLICATE = "This feed is already saved."
        const val FULL = "Chunks keeps up to 50 feeds. Remove one to add another."
    }
}

/**
 * Which feed items the person has already looked at, as truncated SHA-256 digests of the
 * item key (so the store does not list info-hashes or item addresses in clear). Bounded;
 * the oldest marks are dropped first. Clearing it never touches transfers or feeds.
 */
class DiscoverySeenStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_discovery_seen_v1", Context.MODE_PRIVATE)
    @Volatile private var cache: LinkedHashSet<String>? = null

    private fun load(): LinkedHashSet<String> = cache ?: LinkedHashSet(
        prefs.getString(K, "").orEmpty().split(',').filter { it.length == 16 }).also { cache = it }

    fun isSeen(key: String): Boolean = digest(key) in load()

    @Synchronized fun markSeen(keys: Collection<String>) {
        val set = load()
        if (keys.isEmpty()) return
        // Re-inserting moves a mark to the newest end, so eviction drops the oldest.
        keys.forEach { val d = digest(it); set.remove(d); set.add(d) }
        while (set.size > MAX) set.remove(set.first())
        prefs.edit().putString(K, set.joinToString(",")).apply()
    }

    @Synchronized fun clear() { cache = LinkedHashSet(); prefs.edit().remove(K).commit() }
    val size: Int get() = load().size

    private fun digest(key: String): String = MessageDigest.getInstance("SHA-256")
        .digest(key.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    private companion object { const val K = "seen"; const val MAX = 5000 }
}

/** The process-wide Discovery authority: one gate, so every screen and refresh shares one Off. */
object DiscoveryRuntime {
    @Volatile private var gate: DiscoveryGate? = null
    fun gate(context: Context): DiscoveryGate = gate ?: synchronized(this) {
        gate ?: DiscoveryGate(DiscoveryGate.PreferencesStore(context)).also { gate = it }
    }
    /** Test seam only. */
    internal fun resetForTest() { gate = null }
}
