package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.storage.ExactPreferenceRecord
import io.github.gamesbyian.chunks.normalServiceBase
import android.content.Context
import android.util.Base64
import androidx.compose.runtime.mutableIntStateOf
import io.github.gamesbyian.chunks.AndroidKeystoreSealingKeys
import io.github.gamesbyian.chunks.DownloadSignIn
import io.github.gamesbyian.chunks.SealedBlob
import io.github.gamesbyian.chunks.SealingKeys
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One user-added source: an RSS/Atom feed, or a Torznab-compatible indexer (Prowlarr, Jackett
 * and similar) searched on request. [url] may hold a private passkey and [apiKey] is a
 * credential scoped to this source alone (F06.08); neither is displayed or logged whole.
 */
/** Normalize once per search. Build the encoded words only when a request will be issued. */
internal class IndexerQuery private constructor(words: String) {
    val encoded by lazy { encodeIndexerParameter(words) }

    companion object {
        fun read(query: String): IndexerQuery? = query.filterNot { it.isISOControl() }.trim()
            .takeIf { it.isNotEmpty() && it.length <= FeedSubscription.MAX_QUERY }
            ?.let(::IndexerQuery)
    }
}

private fun encodeIndexerParameter(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal data class FeedSubscription(
    val id: String, val label: String, val url: String, val addedAtMillis: Long,
    val kind: Kind = Kind.FEED, val apiKey: String? = null,
    val requiresSignIn: Boolean = false, val signIn: DownloadSignIn? = null,
    val prowlarrBase: String? = null
) {
    enum class Kind { FEED, TORZNAB }
    /** Host only: what the person sees as the outgoing endpoint (F06.08). */
    val host: String get() = runCatching { java.net.URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
    override fun toString(): String = "FeedSubscription(id=$id, kind=$kind, host=$host, private url)"

    fun canSearch(): Boolean = kind == Kind.TORZNAB && apiKey?.let(::validApiKey) == true

    /** Torznab `t=search` request for the compiled words. The URL only leaves via the authorized request owner. */
    fun searchUrl(query: IndexerQuery): String? {
        if (!canSearch()) return null
        val credential = checkNotNull(apiKey)
        val separator = if ('?' in url) "&" else "?"
        return "$url${separator}t=search&q=${query.encoded}&apikey=${encodeIndexerParameter(credential)}"
    }

    fun searchUrl(query: String): String? = IndexerQuery.read(query)?.let(::searchUrl)

    companion object {
        const val MAX_QUERY = 200
        fun validApiKey(key: String) = key.length in 1..200 && key.all { it in '!'..'~' }

        internal fun prowlarrBaseFor(base: String, url: String, kind: Kind): String? {
            if (kind != Kind.TORZNAB || normalServiceBase(base) != base || !url.startsWith("$base/")) return null
            val id = url.removePrefix("$base/").removeSuffix("/api").toIntOrNull()?.takeIf { it > 0 } ?: return null
            return base.takeIf { url == "$base/$id/api" }
        }
    }
}

/**
 * Saved feed subscriptions, sealed with their own device-bound AES-GCM key because a
 * private feed address is a credential. Kept while Discovery is off (D-DISCOVERY-20261029);
 * removed only by the person. When the key store is unavailable a subscription is kept
 * only in this process and the caller says so.
 */
internal class FeedSubscriptionStore(
    context: Context,
    private val keys: SealingKeys,
    private val sourceKeys: (String) -> SealingKeys = { id -> AndroidKeystoreSealingKeys("${ALIAS}_feed_$id") }
) {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(ALIAS))

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Volatile private var volatileOnly: List<FeedSubscription>? = null
    @Volatile private var sources = emptyMap<String, SourceTicket>()
    private val rosterRevision = mutableIntStateOf(0)
    internal val revision get() = rosterRevision.intValue

    class SourceTicket internal constructor(internal val source: FeedSubscription) {
        @Volatile internal var current = true
            private set

        @Synchronized internal fun revoke() { current = false }

        @Synchronized internal fun publish(block: () -> Unit) {
            if (current) block()
        }
    }

    /** Unreadable or tampered records read as no subscriptions; they are never guessed at. */
    @Synchronized fun list(): List<FeedSubscription> = observeSubscriptions().orEmpty()

    private fun observeSubscriptions(): List<FeedSubscription>? {
        val result = volatileOnly ?: readPersisted()
        val next = result.orEmpty().associate { sub ->
            val active = sources[sub.id]
            sub.id to if (active?.source == sub && active.current) active else SourceTicket(sub)
        }
        if (next != sources) {
            sources.forEach { (id, ticket) -> if (next[id] !== ticket) ticket.revoke() }
            sources = next
            rosterRevision.intValue++
        }
        return result
    }

    /** A portable export reads only the durable roster, without publishing new runtime tickets. */
    @Synchronized internal fun savedSubscriptions(): Pair<List<FeedSubscription>, Boolean> {
        val saved = readPersisted()
        return saved.orEmpty() to (saved != null && volatileOnly == null)
    }

    internal fun ticket(sub: FeedSubscription): SourceTicket? =
        sources[sub.id]?.takeIf { it.current && it.source == sub }

    // A memory-only key may reopen as a different account under the same source ID.
    @Synchronized internal fun confirmedIndexer(sub: FeedSubscription): Boolean =
        volatileOnly == null && sub.kind == FeedSubscription.Kind.TORZNAB && sub.apiKey != null && ticket(sub) != null

    @Synchronized internal fun publishIfCurrent(
        tickets: Collection<SourceTicket>,
        action: () -> Unit
    ) {
        if (tickets.all { it.current }) action()
    }

    /** No saved choice keeps the original default. An unreadable choice admits no destinations. */
    @Synchronized fun searchSelection(): Set<String>? = try {
        val packed = prefs.getString(SEARCH_SELECTION, null)
        if (packed == null) null else {
            val key = checkNotNull(keys.decryptionKey())
            val data = SealedBlob.open(key, Base64.decode(packed, Base64.NO_WRAP))
            val ids = JSONObject(data.decodeToString(throwOnInvalidSequence = true)).getJSONArray("indexers")
            require(ids.length() <= MAX)
            List(ids.length()) { ids.getString(it).also { id -> require(UUID.fromString(id).toString() == id) } }
                .toSet().also { require(it.size == ids.length()) }
        }
    } catch (_: Exception) { emptySet() }

    /** A saved ID cannot silently follow a deleted and recreated endpoint. No credentials are copied. */
    @Synchronized fun rememberSearchSelection(expected: List<FeedSubscription>, selected: Set<String>): Boolean {
        val available = list().filter { it.kind == FeedSubscription.Kind.TORZNAB && it.apiKey != null }
        if (volatileOnly != null || available != expected || available.isEmpty() ||
            !available.map { it.id }.containsAll(selected)) return false
        return try {
            val key = checkNotNull(keys.decryptionKey())
            val data = JSONObject().put("indexers", JSONArray(selected.toList())).toString().encodeToByteArray()
            val packed = Base64.encodeToString(SealedBlob.seal(key, data), Base64.NO_WRAP)
            prefs.edit().putString(SEARCH_SELECTION, packed).commit() &&
                prefs.getString(SEARCH_SELECTION, null) == packed && searchSelection() == selected
        } catch (_: Exception) { false }
    }

    /** False when a saved roster exists that cannot be opened, or changes would live only in this process. */
    @Synchronized fun intact(): Boolean = volatileOnly == null && readPersisted() != null

    private fun readPersisted(): List<FeedSubscription>? {
        return runCatching {
            val packed = prefs.getString(K_RECORD, null) ?: return emptyList()
            val key = checkNotNull(keys.decryptionKey())
            val json = JSONArray(String(SealedBlob.open(key, Base64.decode(packed, Base64.NO_WRAP)), Charsets.UTF_8))
            (0 until minOf(json.length(), MAX)).map { i ->
                val o = json.getJSONObject(i)
                val url = o.getString("url")
                val id = o.getString("id")
                val kind = if (o.optString("kind") == "torznab") FeedSubscription.Kind.TORZNAB else FeedSubscription.Kind.FEED
                val rawBase = o.opt("prowlarrBase") as? String
                val base = rawBase?.let { FeedSubscription.prowlarrBaseFor(it, url, kind) }
                val apiKey = if (o.has("prowlarrBase")) {
                    (o.opt("sealedIndexerKey") as? String)?.takeIf { base != null }
                        ?.let { openSourceCredential(id, it) }?.takeIf { FeedSubscription.validApiKey(it) }
                } else o.optString("key").takeIf { it.isNotEmpty() }
                val signInRecord = o.opt("sealedSignIn") as? String
                // Older draft records can retain the source and sign-in requirement, but have no
                // independently revocable credential and therefore must be reviewed again.
                FeedSubscription(id, o.getString("label"), url, o.optLong("added", 0), kind, apiKey,
                    requiresSignIn = o.optBoolean("requiresSignIn") || o.has("sealedSignIn") || o.has("signIn"),
                    signIn = signInRecord?.let { openSignIn(id, url, it) }, prowlarrBase = base)
            }
        }.getOrNull()
    }

    private fun openSignIn(id: String, url: String, packed: String): DownloadSignIn? = runCatching {
        readSignIn(url, JSONObject(checkNotNull(openSourceCredential(id, packed))))
    }.getOrNull()

    private fun openSourceCredential(id: String, packed: String): String? = runCatching {
        val key = checkNotNull(sourceKeys(id).decryptionKey())
        String(SealedBlob.open(key, Base64.decode(packed, Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()

    private fun sealSignIn(id: String, auth: DownloadSignIn): String {
        val wire = JSONObject().put("kind", auth.kind.name).put("name", auth.name).put("value", auth.value)
        auth.expiresAt?.let { wire.put("expiresAt", it) }
        return sealSourceCredential(id, wire.toString())
    }

    private fun sealSourceCredential(id: String, wire: String): String = Base64.encodeToString(
        SealedBlob.seal(sourceKeys(id).encryptionKey(), wire.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)

    private fun eraseSourceCredential(id: String): Boolean = runCatching {
        val alias = sourceKeys(id)
        alias.erase()
        alias.decryptionKey() == null
    }.getOrDefault(false)

    private fun readSignIn(url: String, record: JSONObject): DownloadSignIn? {
        val origin = DownloadSignIn.origin(url) ?: return null
        val kind = DownloadSignIn.Kind.entries.firstOrNull { it.name == record.optString("kind") } ?: return null
        val name = record.optString("name")
        val value = record.optString("value")
        if (DownloadSignIn.problem(kind, name, value) != null) return null
        val expiry = if (record.has("expiresAt")) record.optLong("expiresAt", -1).takeIf { it > 0 }
            ?: return null else null
        return DownloadSignIn(origin, kind, name, value, expiry)
    }

    private fun signInFits(url: String, signIn: DownloadSignIn): Boolean =
        signIn.origin == DownloadSignIn.origin(url) &&
            DownloadSignIn.problem(signIn.kind, signIn.name, signIn.value) == null &&
            (signIn.expiresAt == null || signIn.expiresAt > 0)

    sealed class Saved {
        data class Persisted(val subscription: FeedSubscription) : Saved()
        data class MemoryOnly(val subscription: FeedSubscription) : Saved()
        data class Refused(val message: String) : Saved()
    }

    @Synchronized fun add(
        label: String, url: String, now: Long = System.currentTimeMillis(),
        kind: FeedSubscription.Kind = FeedSubscription.Kind.FEED, apiKey: String? = null,
        signIn: DownloadSignIn? = null, prowlarrBase: String? = null
    ): Saved {
        val key = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        if (kind == FeedSubscription.Kind.TORZNAB && (key == null || !FeedSubscription.validApiKey(key)))
            return Saved.Refused(API_KEY)
        val check = io.github.gamesbyian.chunks.TorrentLinkCheck.inspect(url)
        if (check !is io.github.gamesbyian.chunks.TorrentLinkCheck.Fetchable) return Saved.Refused(when (check) {
            is io.github.gamesbyian.chunks.TorrentLinkCheck.Problem ->
                if (check.kind == io.github.gamesbyian.chunks.TorrentLinkCheck.Problem.Kind.CREDENTIALS) DiscoveryFeedFetcher.CREDENTIALS
                else DiscoveryFeedFetcher.NOT_HTTPS
            else -> DiscoveryFeedFetcher.NOT_HTTPS
        })
        val current = observeSubscriptions() ?: return Saved.Refused(tr("discovery.discovery_stores.saved_sources_could_not_be_read_nothing",
            "Saved sources could not be read. Nothing was changed."))
        val exact = url.trim()
        if (prowlarrBase != null && FeedSubscription.prowlarrBaseFor(prowlarrBase, exact, kind) == null)
            return Saved.Refused(tr("discovery.discovery_stores.the_indexer_is_outside_the_reviewed_prowlarr",
                "The indexer is outside the reviewed Prowlarr address."))
        if (signIn != null && (kind != FeedSubscription.Kind.FEED || !signInFits(exact, signIn)))
            return Saved.Refused(SIGN_IN_ORIGIN)
        if (current.any { it.url == exact }) return Saved.Refused(DUPLICATE)
        if (current.size >= MAX) return Saved.Refused(FULL)
        val name = label.filterNot { it.isISOControl() }.trim().take(80).ifEmpty { check.uri.host.orEmpty() }
        val created = FeedSubscription(UUID.randomUUID().toString(), name, exact, now, kind,
            key.takeIf { kind == FeedSubscription.Kind.TORZNAB }, requiresSignIn = signIn != null, signIn = signIn, prowlarrBase = prowlarrBase)
        val saved = persist(current + created, keepPriorOnFailure = true)
        if (!saved && (signIn != null || prowlarrBase != null)) eraseSourceCredential(created.id)
        return if (saved) Saved.Persisted(created) else Saved.MemoryOnly(created)
    }

    /** Revoking a private feed leaves it configured and holds reads until a sign-in is supplied again. */
    @Synchronized fun changeFeedSignIn(expected: FeedSubscription, signIn: DownloadSignIn?): Saved {
        val current = list()
        val target = current.firstOrNull { it == expected && it.kind == FeedSubscription.Kind.FEED }
            ?: return Saved.Refused(SOURCE_CHANGED)
        if (signIn != null && !signInFits(target.url, signIn)) return Saved.Refused(SIGN_IN_ORIGIN)
        val updated = target.copy(requiresSignIn = true, signIn = signIn)
        revoke(target.id)
        val priorErased = eraseSourceCredential(target.id)
        if (!priorErased) {
            // A roster commit can still hold the source if Keystore did not confirm erasure.
            val held = updated.copy(signIn = null)
            persist(current.map { if (it.id == target.id) held else it }, keepPriorOnFailure = true)
            return Saved.Refused(SIGN_IN_CHANGE_UNCONFIRMED)
        }
        val persisted = persist(current.map { if (it.id == target.id) updated else it }, keepPriorOnFailure = true)
        if (!persisted && signIn != null) eraseSourceCredential(target.id)
        if (list().none { it == updated }) return Saved.Refused(SOURCE_CHANGED)
        return if (persisted) Saved.Persisted(updated) else Saved.MemoryOnly(updated)
    }

    internal enum class DisconnectResult { CONFIRMED, CHANGED, UNCONFIRMED }

    /** Revoke the exact reviewed sign-in everywhere it was used for this Prowlarr base. */
    @Synchronized internal fun disconnectProwlarr(review: ProwlarrDisconnectReview): DisconnectResult {
        val current = list()
        val affected = ProwlarrDisconnectReview.from(review.selected, current)?.sources ?: return DisconnectResult.CHANGED
        if (affected != review.sources) return DisconnectResult.CHANGED
        val ids = affected.map { it.id }.toSet()
        affected.forEach { revoke(it.id) }
        val erased = affected.map { eraseSourceCredential(it.id) }.all { it }
        val next = current.map { if (it.id in ids) it.copy(apiKey = null) else it }
        val saved = persist(next, keepPriorOnFailure = true)
        return if (erased && saved && list() == next) DisconnectResult.CONFIRMED
            else DisconnectResult.UNCONFIRMED
    }

    /**
     * F06.08: replace one indexer's API key (after it was revoked or rotated) without touching any other source.
     * True only when a fresh read shows the new key on exactly that source.
     */
    @Synchronized fun replaceApiKey(id: String, apiKey: String): Saved {
        val key = apiKey.trim()
        if (!FeedSubscription.validApiKey(key)) return Saved.Refused(API_KEY)
        val current = list()
        val target = current.firstOrNull { it.id == id && it.kind == FeedSubscription.Kind.TORZNAB }
            ?: return Saved.Refused(GONE)
        val updated = target.copy(apiKey = key)
        revoke(id)
        if (target.prowlarrBase != null && !eraseSourceCredential(id)) {
            persist(current.map { if (it.id == id) target.copy(apiKey = null) else it }, keepPriorOnFailure = true)
            return Saved.Refused(SIGN_IN_CHANGE_UNCONFIRMED)
        }
        val persisted = persist(current.map { if (it.id == id) updated else it }, keepPriorOnFailure = target.prowlarrBase != null)
        if (!persisted && target.prowlarrBase != null) eraseSourceCredential(id)
        if (list().firstOrNull { it.id == id }?.apiKey != key) return Saved.Refused(GONE)
        return if (persisted) Saved.Persisted(updated) else Saved.MemoryOnly(updated)
    }

    @Synchronized fun remove(id: String): Boolean {
        val current = list()
        val target = current.firstOrNull { it.id == id } ?: return true
        val next = current.filterNot { it.id == id }
        revoke(id)
        val separatelySealed = target.requiresSignIn || target.prowlarrBase != null
        if (separatelySealed && !eraseSourceCredential(id)) {
            val held = target.copy(signIn = null, apiKey = null)
            persist(current.map { if (it.id == id) held else it }, keepPriorOnFailure = true)
            return false
        }
        val saved = persist(next, keepPriorOnFailure = separatelySealed)
        val missing = list().none { it.id == id }
        return missing && saved
    }

    private fun revoke(id: String) {
        val ticket = sources[id]
        ticket?.revoke()
        if (ticket?.source?.kind == FeedSubscription.Kind.FEED) DiscoveryWatch.withdraw(app)
        rosterRevision.intValue++
    }

    private fun persist(all: List<FeedSubscription>, keepPriorOnFailure: Boolean = false): Boolean {
        if (volatileOnly != null) { volatileOnly = all; return false }
        return runCatching {
            val json = JSONArray()
            all.forEach {
                json.put(JSONObject().put("id", it.id).put("label", it.label).put("url", it.url).put("added", it.addedAtMillis)
                    .put("kind", if (it.kind == FeedSubscription.Kind.TORZNAB) "torznab" else "feed")
                    .apply {
                        if (it.prowlarrBase == null) it.apiKey?.let { key -> put("key", key) }
                        else {
                            put("prowlarrBase", it.prowlarrBase)
                            it.apiKey?.let { key -> put("sealedIndexerKey", sealSourceCredential(it.id, key)) }
                        }
                        if (it.requiresSignIn) put("requiresSignIn", true)
                        it.signIn?.let { auth -> put("sealedSignIn", sealSignIn(it.id, auth)) }
                    })
            }
            val sealed = SealedBlob.seal(keys.encryptionKey(), json.toString().toByteArray(Charsets.UTF_8))
            check(prefs.edit().putString(K_RECORD, Base64.encodeToString(sealed, Base64.NO_WRAP)).commit())
            true
        }.getOrElse {
            // A revoked feed has lost its credential key. Its prior roster can still describe the source.
            if (!keepPriorOnFailure) runCatching { prefs.edit().remove(K_RECORD).commit() }
            volatileOnly = all
            false
        }
    }

    internal companion object {
        /** Persisted alias; changing it strands saved subscriptions. */
        const val ALIAS = "chunks_discovery_feeds_v1"
        const val PREFS = "chunks_discovery_feeds_v1"
        const val K_RECORD = "sealed_subscriptions"
        private const val SEARCH_SELECTION = "sealed_indexer_selection"
        const val MAX = 50
        val DUPLICATE: String get() = tr("discovery.discovery_stores.this_feed_is_already_saved", "This feed is already saved.")
        val API_KEY: String get() = tr("discovery.discovery_stores.enter_the_indexers_api_key_letters_digits",
            "Enter the indexer's API key (letters, digits and symbols, no spaces).")
        val GONE: String get() = tr("discovery.discovery_stores.this_indexer_is_no_longer_saved_so",
            "This indexer is no longer saved, so its key was not changed.")
        val SOURCE_CHANGED: String get() = tr("discovery.discovery_stores.this_feed_changed_or_was_removed_reopen",
            "This feed changed or was removed. Reopen it before editing its sign-in.")
        val SIGN_IN_ORIGIN: String get() = tr("discovery.discovery_stores.save_a_valid_sign_in_for_the",
            "Save a valid sign-in for the feed’s exact HTTPS site.")
        val SIGN_IN_CHANGE_UNCONFIRMED: String get() = tr("discovery.discovery_stores.the_previous_sign_in_could_not_be",
            "The previous sign-in could not be cleared securely. Review the saved feed again.")
        val FULL: String get() = tr("discovery.discovery_stores.chunks_keeps_up_to_50_feeds_remove",
            "Chunks keeps up to 50 feeds. Remove one to add another.")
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

    private fun load(): LinkedHashSet<String> = cache ?: synchronized(this) {
        cache ?: LinkedHashSet(prefs.getString(K, "").orEmpty().split(',').filter { it.length == 16 })
            .also { cache = it }
    }

    fun isSeen(key: String): Boolean = feedItemDigest(key) in load()

    @Synchronized fun markSeen(keys: Collection<String>) {
        if (keys.isEmpty()) return
        // Compose can be reading the prior snapshot while the IO lane records a review.
        val set = LinkedHashSet(load())
        // Re-inserting moves a mark to the newest end, so eviction drops the oldest.
        val digest = MessageDigest.getInstance("SHA-256")
        for (key in keys) {
            val value = feedItemDigest(key, digest)
            set.remove(value)
            set.add(value)
        }
        while (set.size > MAX) set.remove(set.first())
        prefs.edit().putString(K, set.joinToString(",")).apply()
        cache = set
    }

    @Synchronized fun clear() { cache = LinkedHashSet(); prefs.edit().remove(K).commit() }
    val size: Int get() = load().size

    private companion object { const val K = "seen"; const val MAX = 5000 }
}

/** The process-wide Discovery authority: one gate, so every screen and refresh shares one Off. */
object DiscoveryRuntime {
    @Volatile private var gate: DiscoveryGate? = null
    @Volatile private var sources: FeedSubscriptionStore? = null
    @Volatile private var filters: DiscoverySavedFilterStore? = null
    @Volatile private var searches: DiscoverySavedFilterStore? = null
    @Volatile private var seen: DiscoverySeenStore? = null
    fun gate(context: Context): DiscoveryGate = gate ?: synchronized(this) {
        gate ?: DiscoveryGate(DiscoveryGate.PreferencesStore(context)).also { gate = it }
    }

    internal fun sources(context: Context): FeedSubscriptionStore = sources ?: synchronized(this) {
        sources ?: FeedSubscriptionStore(context.applicationContext).also { sources = it }
    }

    internal fun filters(context: Context): DiscoverySavedFilterStore = filters ?: synchronized(this) {
        filters ?: DiscoverySavedFilterStore(context).also { filters = it }
    }

    internal fun searches(context: Context): DiscoverySavedFilterStore = searches ?: synchronized(this) {
        searches ?: DiscoverySavedFilterStore.searches(context).also { searches = it }
    }

    internal fun seen(context: Context): DiscoverySeenStore = seen ?: synchronized(this) {
        seen ?: DiscoverySeenStore(context).also { seen = it }
    }

    /** Test seam only. */
    @Synchronized internal fun resetForTest() {
        gate = null
        sources = null
        filters = null
        searches = null
        seen = null
    }
}

/**
 * Saved Discovery title filters (P5 saved filters). Filter words can reveal what a person
 * looks for, so they are sealed with the Discovery key like feed addresses. A filter only
 * narrows what is shown; it never fetches, adds or starts anything.
 */
class DiscoverySavedFilterStore internal constructor(
    context: Context, private val keys: SealingKeys, prefsName: String = PREFS, private val noun: String = tr("discovery.discovery_stores.filter",
        "filter")
) {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(FeedSubscriptionStore.ALIAS))

    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    @Volatile private var volatileOnly: List<String>? = null

    /** Unreadable or tampered records read as no saved filters. */
    @Synchronized fun list(): List<String> = (volatileOnly ?: readPersisted()).orEmpty()

    @Synchronized internal fun savedWords(): Pair<List<String>, Boolean> {
        val saved = readPersisted()
        return saved.orEmpty() to (saved != null && volatileOnly == null)
    }

    /** Background access requires a saved value that can be reopened securely. */
    @Synchronized fun confirmed(): List<String> = if (volatileOnly == null) list() else emptyList()

    /** Reuse the opened words during this request pass only, while the exact sealed record still matches. */
    internal fun confirmedForPass(): () -> List<String> {
        val record = ExactPreferenceRecord(prefs, K_RECORD, decode = ::decodeWords)
        return { synchronized(this) { if (volatileOnly == null) record.read().orEmpty() else emptyList() } }
    }

    sealed class Saved {
        object Persisted : Saved()
        object MemoryOnly : Saved()
        data class Refused(val message: String) : Saved()
    }

    @Synchronized fun add(text: String): Saved {
        val filter = normalize(text) ?: return Saved.Refused(tr("discovery.discovery_stores.type_the_words_to_save_first",
            "Type the words to save first."))
        val current = volatileOnly ?: readPersisted() ?: return Saved.Refused(tr("discovery.discovery_stores.saved_s_could_not_be_read_nothing",
            "Saved {noun}s could not be read. Nothing was changed.",
            noun))
        if (filter in current) return Saved.Refused(tr("discovery.discovery_stores.this_is_already_saved",
            "This {noun} is already saved.",
            noun))
        if (current.size >= MAX) return Saved.Refused(tr("discovery.discovery_stores.chunks_keeps_up_to_saved_s_remove",
            "Chunks keeps up to {max} saved {noun}s. Remove one to save another.",
            MAX, noun))
        return if (persist(current + filter)) Saved.Persisted else Saved.MemoryOnly
    }

    private fun readPersisted(): List<String>? = try {
        prefs.getString(K_RECORD, null)?.let(::decodeWords).orEmpty()
    } catch (_: Exception) { null }

    private fun decodeWords(packed: String): List<String> {
        val rows = JSONArray(String(SealedBlob.open(checkNotNull(keys.decryptionKey()), Base64.decode(packed, Base64.NO_WRAP)),
            Charsets.UTF_8))
        return (0 until minOf(rows.length(), MAX)).map { rows.getString(it) }.mapNotNull(::normalize).distinct()
    }

    internal class Added(val added: Int, val left: Int)

    /**
     * Adds the ones not yet saved, up to the limit. Null means nothing changed: the saved list could not be opened or the
     * longer one could not be sealed. Portable imports never become memory-only drafts.
     */
    @Synchronized internal fun addAll(texts: List<String>): Added? {
        if (volatileOnly != null) return null
        val current = readPersisted() ?: return null
        val fresh = texts.mapNotNull(::normalize).distinct() - current.toSet()
        val fits = fresh.take(MAX - current.size)
        if (fits.isEmpty()) return Added(0, fresh.size)
        return if (saveWords(current + fits)) Added(fits.size, fresh.size - fits.size) else null
    }

    @Synchronized fun remove(text: String): Boolean {
        val current = volatileOnly ?: readPersisted() ?: return false
        if (text !in current) return volatileOnly == null
        return persist(current.filterNot { it == text })
    }

    private fun persist(all: List<String>): Boolean {
        if (volatileOnly == null && saveWords(all)) return true
        volatileOnly = all
        return false
    }

    private fun saveWords(all: List<String>): Boolean {
        val before = try { prefs.getString(K_RECORD, null) } catch (_: ClassCastException) { return false }
        val packed = runCatching {
            val sealed = SealedBlob.seal(keys.encryptionKey(), JSONArray(all).toString().toByteArray(Charsets.UTF_8))
            Base64.encodeToString(sealed, Base64.NO_WRAP)
        }.getOrNull() ?: return false
        if (runCatching { prefs.edit().putString(K_RECORD, packed).commit() }.getOrDefault(false)) return true
        // A failed Android commit can replace the in-memory preference value.
        runCatching { prefs.edit().putString(K_RECORD, before).commit() }
        return false
    }

    internal companion object {
        const val PREFS = "chunks_discovery_filters_v1"
        const val K_RECORD = "sealed_filters"
        const val MAX = 20
        const val MAX_LENGTH = 200
        val GONE: String get() = tr("discovery.discovery_stores.this_indexer_is_no_longer_saved_so",
            "This indexer is no longer saved, so its key was not changed.")
        val FULL: String get() = tr("discovery.discovery_stores.chunks_keeps_up_to_20_saved_filters",
            "Chunks keeps up to 20 saved filters. Remove one to save another.")
        /** Saved indexer searches: the same sealed list, kept apart from filters. */
        const val SEARCH_PREFS = "chunks_discovery_searches_v1"
        fun searches(context: Context) = DiscoverySavedFilterStore(context,
            AndroidKeystoreSealingKeys(FeedSubscriptionStore.ALIAS), SEARCH_PREFS, "search")

        /** One canonical spelling per filter: control characters dropped, spaces collapsed. */
        fun normalize(text: String): String? = text.filterNot { it.isISOControl() }.trim()
            .split(Regex("\\s+")).filter { it.isNotEmpty() && it != "-" }.joinToString(" ")
            .takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH }
    }
}
