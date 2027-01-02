package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.storage.ConfirmedPreferenceEdits
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import io.github.gamesbyian.chunks.AndroidKeystoreSealingKeys
import io.github.gamesbyian.chunks.SealedBlob
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Media privacy preferences (plain, app-private) plus the user's *own* optional TMDB credential,
 * encrypted with the shared [SealedBlob] AES-GCM primitive under its own Keystore
 * alias. If the keystore is unavailable the credential is kept only for this process.
 */
class MediaSettingsStore internal constructor(
    context: Context,
    private val keys: SealingKeys
) {
    constructor(context: Context) : this(context, AndroidKeystoreSealingKeys(ALIAS))

    private val prefs = context.applicationContext.getSharedPreferences("chunks_media_settings", Context.MODE_PRIVATE)
    @Volatile private var volatileCredential: String? = null

    /** Everything in this file, so that one interrupted commit can neither grant nor bring back any part of it. */
    private data class Stored(val settings: MediaPrivacySettings, val tmdb: String?)

    private fun decode(prefs: SharedPreferences) = Stored(MediaPrivacySettings(
        onlineLookupConsent = prefs.getBoolean(K_CONSENT, true),
        automaticLookup = prefs.getBoolean(K_AUTO, true),
        disabledProviders = prefs.getStringSet(K_DISABLED, emptySet())?.toSet() ?: emptySet(),
        enabledProviders = prefs.getStringSet(K_ENABLED, emptySet())?.toSet() ?: emptySet(),
        showArtwork = prefs.getBoolean(K_SHOW, true),
        downloadArtwork = prefs.getBoolean(K_DOWNLOAD, true),
        artworkOnMeteredNetwork = prefs.getBoolean(K_METERED, false),
        largeListArtwork = prefs.getBoolean(K_LARGE_LIST, false),
        showSimilarTransfers = prefs.getBoolean(K_SIMILAR, true),
        similarSameEnvironmentOnly = prefs.getBoolean(K_SIMILAR_SAME_ENV, false),
        similarPreviewCount = prefs.getInt(K_SIMILAR_COUNT, 5).takeIf { it in SIMILAR_COUNTS } ?: 5,
        automaticOffFamilies = prefs.getStringSet(K_AUTO_OFF_FAMILIES, emptySet())?.toSet()
            ?.filterTo(mutableSetOf()) { f -> MediaPrivacySettings.AUTOMATIC_FAMILIES.any { it.first == f } } ?: emptySet()),
        prefs.getString(K_TMDB, null))

    private fun stored(): Stored = checkNotNull(edits.read(prefs, ::decode))

    private fun change(update: (Stored) -> Stored?): ConfirmedPreferenceEdits.Edit<Stored> = edits.edit(prefs, ::decode, update) { _, next ->
        val s = next.settings
        putBoolean(K_CONSENT, s.onlineLookupConsent)
        putBoolean(K_AUTO, s.automaticLookup)
        putStringSet(K_DISABLED, s.disabledProviders)
        putStringSet(K_ENABLED, s.enabledProviders)
        putBoolean(K_SHOW, s.showArtwork)
        putBoolean(K_DOWNLOAD, s.downloadArtwork)
        putBoolean(K_METERED, s.artworkOnMeteredNetwork)
        putBoolean(K_LARGE_LIST, s.largeListArtwork)
        putBoolean(K_SIMILAR, s.showSimilarTransfers)
        putBoolean(K_SIMILAR_SAME_ENV, s.similarSameEnvironmentOnly)
        putInt(K_SIMILAR_COUNT, s.similarPreviewCount)
        putStringSet(K_AUTO_OFF_FAMILIES, s.automaticOffFamilies)
        if (next.tmdb == null) remove(K_TMDB) else putString(K_TMDB, next.tmdb)
    }

    /** What applies now. After a failed save that is the earlier state without whatever the failed save turned off. */
    fun load(): MediaPrivacySettings = stored().settings

    /** Blocking. False when Android did not confirm the save; [load] then says what applies. */
    fun save(s: MediaPrivacySettings): Boolean = change { it.copy(settings = s) }.saved

    /** True while the last save is unconfirmed: a new process would read the older stored state again. */
    fun unconfirmed(): Boolean = edits.unconfirmed(prefs) != null

    /** Blocking. Tries once more to save exactly what was last asked for. */
    fun retry(): Boolean {
        val wanted = edits.unconfirmed(prefs)?.wanted ?: return true
        return change { wanted }.saved
    }

    fun tmdbCredential(): String? {
        volatileCredential?.let { return it }
        val packed = stored().tmdb ?: return null
        return runCatching {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            // Reading never creates a key: a missing key is simply no credential.
            val key = checkNotNull(keys.decryptionKey()) { tr("media.media_settings_store.media_credential_key_unavailable",
                "Media credential key unavailable") }
            String(SealedBlob.open(key, bytes), Charsets.UTF_8)
        }.getOrNull()
    }

    /**
     * Blocking. True only when [value] is durably saved, encrypted. Without a Keystore it is kept for this process only.
     * Removal stops its use at once in every case; [unconfirmed] then says whether storage still holds the old key.
     */
    fun setTmdbCredential(value: String?): Boolean {
        val v = value?.trim()?.takeIf { it.isNotEmpty() }
        val sealed = v?.let {
            runCatching { Base64.encodeToString(SealedBlob.seal(keys.encryptionKey(), it.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP) }
                .getOrNull()
        }
        volatileCredential = if (sealed == null) v else null
        return change { it.copy(tmdb = sealed) }.saved && sealed != null
    }

    internal companion object {
        /** What applies while [new] is not saved: a permission only if it was on before and still is; the rest as before. */
        fun whileUnconfirmed(old: MediaPrivacySettings, new: MediaPrivacySettings) = old.copy(
            onlineLookupConsent = old.onlineLookupConsent && new.onlineLookupConsent,
            automaticLookup = old.automaticLookup && new.automaticLookup,
            showArtwork = old.showArtwork && new.showArtwork,
            largeListArtwork = old.largeListArtwork && new.largeListArtwork,
            showSimilarTransfers = old.showSimilarTransfers && new.showSimilarTransfers,
            downloadArtwork = old.downloadArtwork && new.downloadArtwork,
            artworkOnMeteredNetwork = old.artworkOnMeteredNetwork && new.artworkOnMeteredNetwork,
            disabledProviders = old.disabledProviders + new.disabledProviders,
            enabledProviders = old.enabledProviders intersect new.enabledProviders,
            automaticOffFamilies = old.automaticOffFamilies + new.automaticOffFamilies)

        private val edits = ConfirmedPreferenceEdits<Stored> { before, after ->
            Stored(whileUnconfirmed(before.settings, after.settings), before.tmdb.takeIf { after.tmdb != null })
        }

        /** Persisted alias; changing it strands the saved provider credential. */
        const val ALIAS = "chunks_media_provider_credential_v1"
        const val K_CONSENT = "online_lookup_consent"
        const val K_AUTO = "automatic_lookup"
        const val K_DISABLED = "disabled_providers"
        const val K_ENABLED = "enabled_providers"
        const val K_SHOW = "show_artwork"
        const val K_DOWNLOAD = "download_artwork"
        const val K_METERED = "artwork_on_metered"
        const val K_LARGE_LIST = "large_list_artwork"
        val SIMILAR_COUNTS = listOf(3, 5, 10, 20)
        private const val K_SIMILAR_COUNT = "similar_preview_count"
        private const val K_AUTO_OFF_FAMILIES = "automatic_off_families"
        const val K_SIMILAR = "show_similar_transfers"
        const val K_SIMILAR_SAME_ENV = "similar_same_environment_only"
        const val K_TMDB = "tmdb_credential_v1"
    }
}
