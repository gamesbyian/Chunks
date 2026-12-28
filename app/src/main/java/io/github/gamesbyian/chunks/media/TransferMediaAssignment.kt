package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.io.File

/**
 * Stable presentation key: exact environment + verified infohash. The same hash in two
 * environments has two independent assignments (a per-transfer override never leaks across).
 */
data class MediaTransferKey(val value: String) {
    init { require(value.isNotBlank() && value.length <= 300 && value.none { it.isISOControl() }) }
    internal fun localOwner(): UnifiedTransferKey? {
        val environment = EnvironmentSnapshots.LOCAL
        val prefix = environment.value + "|"
        if (!value.startsWith(prefix)) return null
        return runCatching { UnifiedTransferKey.restore(environment, value.removePrefix(prefix)) }.getOrNull()
            ?.takeIf { of(it) == this }
    }

    /** An older exclusion can block lookup. It never supplies artwork, a match or consent. */
    internal fun earlierExclusions(): List<MediaTransferKey> {
        val local = localOwner()
        if (local != null) {
            val digest = local.identity.v2 ?: return emptyList()
            // A btmh-only review may later prove both topics. Preserve an opt-out
            // under either full topic and under the older 20-byte Local locator.
            return listOfNotNull(local.identity.v1, digest.takeIf { local.identity.v1 != null }, digest.take(40))
                .distinct().map { MediaTransferKey("${local.environment.value}|$it") }
        }
        val profile = value.substringBefore('|')
        if (profile.length != 64 || !profile.all { it in 'a'..'f' || it in '0'..'9' }) return emptyList()
        val key = runCatching {
            UnifiedTransferKey.restore(io.github.gamesbyian.chunks.model.EnvironmentId(profile), value.substringAfter('|'))
        }.getOrNull()?.takeIf { of(it) == this } ?: return emptyList()
        val digest = key.identity.v2 ?: return emptyList()
        // A stopped magnet can acquire a second topic. A historical WebUI locator
        // can also block lookup but cannot provide an assignment or affirmative consent.
        return listOfNotNull(key.identity.v1, digest.takeIf { key.identity.v1 != null }, digest.take(40))
            .distinct().map { MediaTransferKey("$profile|$it") }
    }

    companion object {
        fun of(key: UnifiedTransferKey) = MediaTransferKey("${key.environment.value}|${key.storedIdentity()}")
    }
}

/**
 * Local presentation metadata for one transfer. Choosing, clearing or resetting this NEVER renames
 * files, edits torrent metainfo, changes labels or issues an engine/RPC command.
 */
data class TransferMediaAssignment(
    val key: MediaTransferKey,
    val state: MediaAssignmentState,
    val match: MediaCandidate? = null,
    val suggestions: List<MediaCandidate> = emptyList(),
    /** User deliberately chose a bundled category tile (optionally a different category). */
    val categoryOverride: MediaKind? = null,
    /** Explicit user image (imported from the device); highest artwork precedence. */
    val userArtwork: ArtworkCandidate? = null,
    /** Provenance of [match] before the user's image was added, restored when the image is removed. */
    val stateBeforeImage: MediaAssignmentState? = null,
    /** URL of the poster-role image of [match] the user chose for the detail header; resolved against [match]. */
    val userPosterUrl: String? = null,
    /** URL of the wide banner-role image of [match] the user chose for the detail header; never automatic. */
    val userBannerUrl: String? = null,
    /**
     * List tile presentation chosen by the user: null fits the whole image (default); -1, 0 or 1
     * fills at the start, centre or end. Other positions use TileFocus.encode.
     */
    val squareCrop: Int? = null,
    val lastStatus: MediaLookupStatus? = null,
    val lastMessage: String? = null,
    val attempts: List<ProviderAttempt> = emptyList(),
    val updatedAtMs: Long = 0,
    val recognizerVersion: Int = MediaRecognizer.VERSION,
    /** Per-transfer focus for explicitly chosen detail images. Null preserves the entire image. */
    val posterFocus: Int? = null,
    val bannerFocus: Int? = null
) {
    /** The identification: a confident automatic match or an explicit user choice. */
    val displayMatch: MediaCandidate? get() = match?.takeIf {
        state == MediaAssignmentState.AUTOMATIC || state == MediaAssignmentState.CHOSEN_BY_USER
    }
    /**
     * The likeliest of several suggestions. Its artwork may be shown, labelled as probable. It is never an
     * identification: naming, search, collections and rules use only [displayMatch].
     */
    val provisionalMatch: MediaCandidate? get() = match?.takeIf {
        state == MediaAssignmentState.SUGGESTED && it.kind != MediaKind.ADULT
    }
    /** The record whose images this transfer may show. */
    val artMatch: MediaCandidate? get() = displayMatch ?: provisionalMatch
}

interface TransferMediaAssignmentStore {
    fun get(key: MediaTransferKey): TransferMediaAssignment?
    fun put(a: TransferMediaAssignment)
    fun putAll(list: Collection<TransferMediaAssignment>) = list.forEach(::put)
    fun remove(key: MediaTransferKey)
    fun clear()
    fun all(): List<TransferMediaAssignment>
}

/** One app-private JSON file, atomically rewritten; bounded to [maxEntries] most recent. */
class FileTransferMediaAssignmentStore(private val file: File, private val maxEntries: Int = 5_000) : TransferMediaAssignmentStore {
    private val map = LinkedHashMap<MediaTransferKey, TransferMediaAssignment>()

    init {
        runCatching {
            if (file.isFile && file.length() < 16_000_000) Json.parse(file.readText())["items"]?.array?.forEach { j ->
                decode(j)?.let { map[it.key] = it }
            }
        }
    }

    @Synchronized override fun get(key: MediaTransferKey) = map[key]
    @Synchronized override fun put(a: TransferMediaAssignment) {
        map.remove(a.key); map[a.key] = a
        while (map.size > maxEntries) map.remove(map.keys.first())
        save()
    }
    /** One atomic file rewrite for a batch (e.g. apply-to-related), not one per transfer. */
    @Synchronized override fun putAll(list: Collection<TransferMediaAssignment>) {
        if (list.isEmpty()) return
        list.forEach { map.remove(it.key); map[it.key] = it }
        while (map.size > maxEntries) map.remove(map.keys.first())
        save()
    }
    @Synchronized override fun remove(key: MediaTransferKey) { if (map.remove(key) != null) save() }
    @Synchronized override fun clear() { map.clear(); save() }
    @Synchronized override fun all() = map.values.toList()

    private fun save() = MediaFiles.atomicWrite(file, Json.obj("v" to Json.num(1), "items" to Json.arr(map.values.map(::encode))).encode())

    companion object {
        fun encode(a: TransferMediaAssignment): Json = Json.obj(
            "k" to Json.Str(a.key.value), "s" to Json.Str(a.state.name),
            "m" to a.match?.let(MediaCodec::candidate),
            "sg" to Json.arr(a.suggestions.map(MediaCodec::candidate)),
            "cat" to Json.str(a.categoryOverride?.name), "sbi" to Json.str(a.stateBeforeImage?.name),
            "ua" to a.userArtwork?.let { u -> Json.obj("u" to Json.Str(u.url), "w" to Json.num(u.width), "h" to Json.num(u.height),
                // A chosen provider image keeps its source and role (its cache key); imports omit both.
                "p" to Json.str(u.provider.takeIf { it != LOCAL_PROVIDER }), "r" to Json.str(u.role.name.takeIf { u.provider != LOCAL_PROVIDER }),
                // A provider image's author/licence credit travels with it (equality and attribution).
                "c" to Json.str(u.credit.takeIf { u.provider != LOCAL_PROVIDER })) }, "ls" to Json.str(a.lastStatus?.name), "lm" to Json.str(a.lastMessage),
            "at" to Json.arr(a.attempts.map { Json.obj("p" to Json.Str(it.provider), "o" to Json.Str(it.outcome), "c" to Json.Bool(it.fromCache)) }),
            "up" to Json.str(a.userPosterUrl), "ub" to Json.str(a.userBannerUrl), "sc" to Json.num(a.squareCrop),
            "pf" to Json.num(a.posterFocus), "bf" to Json.num(a.bannerFocus), "u" to Json.num(a.updatedAtMs), "rv" to Json.num(a.recognizerVersion))

        fun decode(j: Json): TransferMediaAssignment? = runCatching {
            TransferMediaAssignment(
                key = MediaTransferKey(j["k"]!!.string!!), state = MediaAssignmentState.valueOf(j["s"]!!.string!!),
                match = j["m"]?.let(MediaCodec::candidate),
                suggestions = j["sg"]?.array?.mapNotNull(MediaCodec::candidate) ?: emptyList(),
                categoryOverride = j["cat"]?.string?.let { runCatching { MediaKind.valueOf(it) }.getOrNull() },
                userArtwork = j["ua"]?.let { u -> runCatching {
                    val provider = u["p"]?.string?.takeIf { it.matches(Regex("[a-z][a-z0-9-]{0,31}")) } ?: LOCAL_PROVIDER
                    val role = if (provider == LOCAL_PROVIDER) ArtworkRole.SQUARE
                        else u["r"]?.string?.let { r -> ArtworkRole.valueOf(r) } ?: ArtworkRole.SQUARE
                    ArtworkCandidate(provider, u["u"]!!.string!!, role, u["w"]?.int, u["h"]?.int,
                        credit = u["c"]?.string?.takeIf { provider != LOCAL_PROVIDER && it.length <= 200 }) }.getOrNull() },
                userPosterUrl = j["up"]?.string?.takeIf { it.startsWith("https://") && it.length <= 2048 },
                userBannerUrl = j["ub"]?.string?.takeIf { it.startsWith("https://") && it.length <= 2048 },
                posterFocus = j["pf"]?.int?.takeIf(TileFocus::valid),
                bannerFocus = j["bf"]?.int?.takeIf(TileFocus::valid),
                squareCrop = j["sc"]?.int?.takeIf(TileFocus::valid),
                stateBeforeImage = j["sbi"]?.string?.let { runCatching { MediaAssignmentState.valueOf(it) }.getOrNull() },
                lastStatus = j["ls"]?.string?.let { runCatching { MediaLookupStatus.valueOf(it) }.getOrNull() },
                lastMessage = j["lm"]?.string,
                attempts = j["at"]?.array?.mapNotNull { a -> runCatching {
                    ProviderAttempt(a["p"]!!.string!!, a["o"]!!.string!!, a["c"]?.bool == true) }.getOrNull() } ?: emptyList(),
                updatedAtMs = j["u"]?.long ?: 0, recognizerVersion = j["rv"]?.int ?: 1)
        }.getOrNull()
    }
}

class InMemoryTransferMediaAssignmentStore : TransferMediaAssignmentStore {
    private val map = LinkedHashMap<MediaTransferKey, TransferMediaAssignment>()
    @Synchronized override fun get(key: MediaTransferKey) = map[key]
    @Synchronized override fun put(a: TransferMediaAssignment) { map[a.key] = a }
    @Synchronized override fun remove(key: MediaTransferKey) { map.remove(key) }
    @Synchronized override fun clear() = map.clear()
    @Synchronized override fun all() = map.values.toList()
}

/** Retain the three original wire values. Tag custom offsets so older readers fall back to fit. */
internal object TileFocus {
    private const val CUSTOM = 100
    fun encode(percent: Int): Int {
        require(percent in 0..100)
        return if (percent % 50 == 0) percent / 50 - 1 else CUSTOM + percent
    }
    fun valid(value: Int) = value in -1..1 || (value in 101..199 && value != 150)
    fun percent(value: Int): Int = when {
        value in -1..1 -> (value + 1) * 50
        valid(value) -> value - CUSTOM
        else -> 50
    }
}
