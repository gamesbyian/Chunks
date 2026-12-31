package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.Message
import java.io.File
import io.github.gamesbyian.chunks.l10n.tr

/** Kinds of real POSIX folders the local device engine can write torrents into. */
internal enum class LocalPlaceKind(val key: String) {
    /** Android's shared Downloads/Chunks Downloads, visible in Files apps. */
    PUBLIC_DOWNLOADS("public-downloads"),
    /** Chunks' app-specific folder on the primary shared volume. */
    APP_STORAGE("app-storage"),
    /** Chunks' app-specific folder on a removable volume such as an SD card. */
    REMOVABLE_APP_STORAGE("removable-app-storage");

    companion object {
        fun fromKey(key: String?): LocalPlaceKind? = entries.firstOrNull { it.key == key }
    }
}

internal data class LocalDownloadPlace(
    val kind: LocalPlaceKind,
    /** The folder torrents are saved into. A public folder may not exist yet. */
    val root: File,
    val title: String,
    val detail: String
)

/**
 * [failure] is null only when the Place passed its write probe this session.
 * [needsStoragePermission] marks a refusal the user can lift by granting
 * Android 10's storage permission; it never makes the Place usable by itself.
 */
internal data class LocalPlaceChoice(
    val place: LocalDownloadPlace,
    val failure: String?,
    val needsStoragePermission: Boolean = false
) {
    val verified get() = failure == null
}

/**
 * Android 11+ lets any app write its own files into shared Downloads. Android
 * 10 does so only with legacy external storage (granted at install from the
 * manifest flag) AND the user's runtime storage permissions (read to seed,
 * write to download). Returns the
 * refusal reason, or null when the regular write probe should decide.
 */
internal object LocalPublicDownloadsAccess {
    const val ANDROID_10 = 29
    val NEEDS_PERMISSION: String get() = Refusal.NEEDS_PERMISSION.text

    enum class Refusal(private val message: Message) {
        UNSUPPORTED(message("local_download_place_policy.this_android_version_is_not_supported_for",
            "This Android version is not supported for shared Downloads")),
        SCOPED(message("local_download_place_policy.android_10_placed_chunks_in_scoped_storage",
            "Android 10 placed Chunks in scoped storage, so shared Downloads is unavailable")),
        NEEDS_PERMISSION(message("local_download_place_policy.on_android_10_chunks_needs_your_permission",
            "On Android 10, Chunks needs your permission to save into shared Downloads"));
        val text: String get() = message.text
    }

    fun refusal(sdk: Int, legacyStorage: Boolean, storagePermissionGranted: Boolean): Refusal? = when {
        sdk > ANDROID_10 -> null
        sdk < ANDROID_10 -> Refusal.UNSUPPORTED
        !legacyStorage -> Refusal.SCOPED
        !storagePermissionGranted -> Refusal.NEEDS_PERMISSION
        else -> null
    }
}

internal data class LocalPlaceResolution(
    val selected: LocalDownloadPlace?,
    val choices: List<LocalPlaceChoice>,
    /** Shown whenever the remembered or preferred Place could not be used. */
    val notice: String?,
    /** Read-only explanation of how this effective location was chosen. */
    val provenance: Provenance? = null
) {
    enum class Provenance { AUTOMATIC, SAVED_CHOICE, FALLBACK, CURRENT_ADD }
}

/**
 * Picks the default for new local Adds. A remembered user choice wins only
 * while it still verifies; otherwise the first verified Place in preference
 * order is used and the fallback is stated, never silent. The remembered
 * choice itself is left unchanged so a reinserted SD card is used again.
 */
internal object LocalDownloadPlacePolicy {
    private val preference = listOf(
        LocalPlaceKind.PUBLIC_DOWNLOADS,
        LocalPlaceKind.APP_STORAGE,
        LocalPlaceKind.REMOVABLE_APP_STORAGE
    )

    /** Actions that need only a selected Place stop probing as soon as it is verified. */
    fun verifiedPreferred(
        remembered: LocalPlaceKind?, observe: (LocalPlaceKind) -> LocalPlaceChoice?
    ): LocalPlaceChoice? =
        remembered?.let(observe)?.takeIf { it.verified } ?: preference.firstNotNullOfOrNull { kind ->
            if (kind == remembered) null else observe(kind)?.takeIf { it.verified }
        }

    fun resolve(remembered: LocalPlaceKind?, choices: List<LocalPlaceChoice>): LocalPlaceResolution {
        val byKind = choices.associateBy { it.place.kind }
        val fallback = verifiedPreferred(remembered, byKind::get)
        if (fallback != null && fallback.place.kind == remembered) return LocalPlaceResolution(
            fallback.place, choices, null, LocalPlaceResolution.Provenance.SAVED_CHOICE)
        val wanted = remembered?.let(byKind::get)
        val notice = when {
            fallback == null -> tr("local_download_place_policy.no_local_download_folder_passed_chunks_write",
                "No local download folder passed Chunks' write check, so local Adds are unavailable.")
            remembered != null && wanted == null ->
                tr("local_download_place_policy.your_saved_download_location_is_not_available",
                    "Your saved download location is not available on this device now. New Adds use {placeTitle} instead.",
                    fallback.place.title)
            wanted != null ->
                tr("local_download_place_policy.your_saved_download_location_failed_its_write",
                    "Your saved download location ({placeTitle}) failed its write check: {failure}. New Adds use {placeTitle2} " +
                    "instead.",
                    wanted.place.title, wanted.failure, fallback.place.title)
            fallback.place.kind != LocalPlaceKind.PUBLIC_DOWNLOADS -> byKind[LocalPlaceKind.PUBLIC_DOWNLOADS]
                ?.let { tr("local_download_place_policy.downloads_chunks_downloads_is_unavailable_new_adds",
                    "Downloads/Chunks Downloads is unavailable ({failure}). New Adds use {placeTitle}.",
                    it.failure, fallback.place.title) }
            else -> null
        }
        return LocalPlaceResolution(fallback?.place, choices, notice,
            when {
                fallback == null -> null
                remembered != null -> LocalPlaceResolution.Provenance.FALLBACK
                else -> LocalPlaceResolution.Provenance.AUTOMATIC
            })
    }
}

/** Exact, ephemeral destination for a single Add. Never writes the saved default or substitutes roots. */
internal object LocalAddPlacePolicy {
    fun identity(place: LocalDownloadPlace): String = place.kind.key + "|" + place.root.absolutePath

    fun resolve(default: LocalPlaceResolution, currentIdentity: String?): LocalPlaceResolution {
        if (currentIdentity == null) return default
        val choice = default.choices.singleOrNull { identity(it.place) == currentIdentity }
        return LocalPlaceResolution(choice?.takeIf { it.verified }?.place, default.choices,
            if (choice?.verified == true) null else
                tr("local_download_place_policy.the_location_chosen_for_this_add_is",
                    "The location chosen for this Add is unavailable. Choose another location or use the local device default; " +
                    "nothing has been added."),
            LocalPlaceResolution.Provenance.CURRENT_ADD)
    }
}
