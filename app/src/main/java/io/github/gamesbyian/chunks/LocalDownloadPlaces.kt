package io.github.gamesbyian.chunks

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Real POSIX folders the local device engine can save torrents into, with the
 * standard shared Downloads/Chunks Downloads preferred where Android lets an
 * app write there: Android 11+ always, Android 10 only after the user grants
 * its storage permission (requested from an explicit button, never on its
 * own). Chunks never reads another app's preferences (such as a browser's
 * download folder) and never asks for all-files access.
 *
 * Every candidate is write-probed on the IO lane before it may become the
 * default. The public folder is created lazily, only when an Add is
 * confirmed, and never on a remote server.
 */
internal object LocalDownloadPlaces {
    const val PUBLIC_FOLDER_NAME = "Chunks Downloads"
    /** Read to seed, write to download; both are declared for Android 10 only. */
    val ANDROID_10_STORAGE_PERMISSIONS = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    private const val PREFS = "local-download-place"
    private const val KEY_DEFAULT = "default-kind"
    private const val KEY_RESOLVED_ROOT = "resolved-root"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun publicParent(): File? = try {
        @Suppress("DEPRECATION")
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    } catch (_: Exception) { null }

    private fun legacyStorage(): Boolean = try {
        @Suppress("DEPRECATION")
        Environment.isExternalStorageLegacy()
    } catch (_: Exception) { false }

    private fun publicPlace(parent: File) = LocalDownloadPlace(
        LocalPlaceKind.PUBLIC_DOWNLOADS, File(parent, PUBLIC_FOLDER_NAME),
        "Downloads/$PUBLIC_FOLDER_NAME",
        tr("local_download_places.visible_in_the_files_app_and_kept",
            "Visible in the Files app and kept if Chunks is uninstalled. A reinstalled Chunks may not be allowed to reopen these " +
            "files to keep seeding.")
    )

    /** Probe every candidate. Performs small file I/O: call off the main thread. */
    fun choices(context: Context): List<LocalPlaceChoice> =
        LocalPlaceKind.entries.mapNotNull { choice(context, it) }

    /** Probe only the requested place when the caller already knows its kind. */
    fun choice(context: Context, kind: LocalPlaceKind): LocalPlaceChoice? = when (kind) {
        LocalPlaceKind.PUBLIC_DOWNLOADS -> publicChoice(context)
        LocalPlaceKind.APP_STORAGE -> appDownloads(context)?.let { root ->
            LocalPlaceChoice(LocalDownloadPlace(kind, root,
                tr("local_download_places.chunks_app_folder", "Chunks app folder"),
                tr("local_download_places.private_to_chunks_on_this_device_storage",
                    "Private to Chunks on this device storage. Removed if Chunks is uninstalled.")),
                LocalPlaceWriteProbe.verify(root))
        }
        LocalPlaceKind.REMOVABLE_APP_STORAGE -> removableChoice(context)
    }

    private fun publicChoice(context: Context): LocalPlaceChoice? {
        val parent = publicParent() ?: return null
        val place = publicPlace(parent)
        val access = LocalPublicDownloadsAccess.refusal(Build.VERSION.SDK_INT,
            legacyStorage = Build.VERSION.SDK_INT > Build.VERSION_CODES.Q || legacyStorage(),
            storagePermissionGranted = Build.VERSION.SDK_INT > Build.VERSION_CODES.Q ||
                ANDROID_10_STORAGE_PERMISSIONS.all {
                    context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
                })
        val failure = when {
            access != null -> access.text
            Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED ->
                tr("local_download_places.shared_storage_is_not_mounted", "Shared storage is not mounted")
            // Probe the parent when the public folder has not yet been created.
            place.root.exists() -> LocalPlaceWriteProbe.verify(place.root)
            else -> LocalPlaceWriteProbe.verify(parent)
        }
        return LocalPlaceChoice(place, failure,
            needsStoragePermission = access == LocalPublicDownloadsAccess.Refusal.NEEDS_PERMISSION)
    }

    private fun removableChoice(context: Context): LocalPlaceChoice? {
        val removable = try {
            context.getExternalFilesDirs("Downloads").drop(1).filterNotNull().firstOrNull { dir ->
                try { Environment.isExternalStorageRemovable(dir) } catch (_: Exception) { false }
            }
        } catch (_: Exception) { null }
        val root = removable ?: return null
        val ready = root.isDirectory || root.mkdirs()
        return LocalPlaceChoice(LocalDownloadPlace(LocalPlaceKind.REMOVABLE_APP_STORAGE, root,
            tr("local_download_places.sd_card_chunks_app_folder", "SD card (Chunks app folder)"),
            tr("local_download_places.chunks_folder_on_removable_storage_transfers_fail",
                "Chunks' folder on removable storage. Transfers fail while the card is removed, and the folder is deleted if Chunks " +
                "is uninstalled.")),
            if (ready) LocalPlaceWriteProbe.verify(root) else tr("local_download_places.sd_card_folder_could_not_be_created",
                "SD card folder could not be created"))
    }

    /**
     * Existing folders a moved transfer may be searched in: the shared Downloads folder (which
     * holds Chunks Downloads), Chunks' app folder and its SD card folder. Read-only: unlike
     * [choices], nothing is probed, created or written. Call off the main thread.
     */
    fun searchRoots(context: Context): List<File> = buildList {
        publicParent()?.let { add(it) }
        try { context.getExternalFilesDirs("Downloads").filterNotNull().forEach { add(it) } } catch (_: Exception) {}
    }.filter { try { it.isDirectory } catch (_: Exception) { false } }

    internal fun appDownloads(context: Context): File? =
        context.getExternalFilesDir("Downloads")?.apply { mkdirs() }?.takeIf { it.isDirectory }

    /** File rename needs a directory isolated from other ordinary storage writers. */
    fun fileRenameRoots(context: Context): List<File> = buildList {
        add(context.filesDir)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val primary = runCatching { context.getExternalFilesDir("Downloads") }.getOrNull()
            if (primary != null && runCatching {
                    Environment.isExternalStorageEmulated(primary) && !Environment.isExternalStorageRemovable(primary)
                }.getOrDefault(false)) {
                add(primary)
            }
        }
    }

    /** Off the main thread. Records the resolved root for read-only panels. */
    fun resolve(context: Context): LocalPlaceResolution =
        inspectResolution(context).also { rememberResolvedRoot(context, it.selected) }

    /** Complete the blocking probe on IO and publish only from an active caller. */
    suspend fun resolveForActiveOwner(context: Context): LocalPlaceResolution {
        val resolution = withContext(Dispatchers.IO) { inspectResolution(context) }
        currentCoroutineContext().ensureActive()
        rememberResolvedRoot(context, resolution.selected)
        return resolution
    }

    internal fun inspectResolution(context: Context): LocalPlaceResolution =
        LocalDownloadPlacePolicy.resolve(rememberedKind(context), choices(context))

    private fun rememberedKind(context: Context) =
        LocalPlaceKind.fromKey(prefs(context).getString(KEY_DEFAULT, null))

    /** Read only the verified default needed by this action and retain its resolved path for storage panels. */
    fun resolveSelected(context: Context): LocalDownloadPlace? =
        inspectSelected(context).also { rememberResolvedRoot(context, it) }

    /** Routing is advisory and must neither change the saved default nor substitute a changed explicit Place. */
    fun inspectSelected(context: Context, addIdentity: String? = null): LocalDownloadPlace? {
        if (addIdentity == null)
            return LocalDownloadPlacePolicy.verifiedPreferred(rememberedKind(context)) { choice(context, it) }?.place
        val kind = LocalPlaceKind.fromKey(addIdentity.substringBefore('|')) ?: return null
        return choice(context, kind)?.takeIf { it.verified && LocalAddPlacePolicy.identity(it.place) == addIdentity }?.place
    }

    private fun rememberResolvedRoot(context: Context, place: LocalDownloadPlace?) {
        place?.let {
            prefs(context).edit().putString(KEY_RESOLVED_ROOT, it.root.absolutePath).apply()
        }
    }

    /** Remember a user's choice only after this session's probe verified it. */
    fun remember(context: Context, choice: LocalPlaceChoice): Boolean =
        choice.verified && prefs(context).edit().putString(KEY_DEFAULT, choice.place.kind.key)
            .putString(KEY_RESOLVED_ROOT, choice.place.root.absolutePath).commit()

    /**
     * Forget the saved choice so new local Adds use the automatic default
     * again. Only the preference changes; no folder or file is touched.
     */
    fun forget(context: Context): Boolean {
        RecoveryPlaceMemory(context).forgetDevice()
        return prefs(context).edit().remove(KEY_DEFAULT).commit()
    }

    /**
     * The folder storage panels should measure: the last resolved default if
     * it currently exists, otherwise Chunks' app-specific Downloads directory.
     */
    fun measuredRoot(context: Context): File? =
        prefs(context).getString(KEY_RESOLVED_ROOT, null)?.let(::File)?.takeIf { it.isDirectory }
            ?: appDownloads(context)

    /** Measurement does not run Add write probes or change the preferred Place. */
    internal fun storageFolders(context: Context): List<StorageFolder> {
        val previous = prefs(context).getString(KEY_RESOLVED_ROOT, null)?.let(::File)
        val apps = context.getExternalFilesDirs(null).map { it?.let { base -> File(base, "Downloads") } }
        val shared = publicParent()?.let { publicPlace(it).root }
        return existingStorageFolders(previous, shared, apps)
    }

    internal data class StorageFolder(val root: File, val label: String)

    internal fun existingStorageFolders(previous: File?, shared: File?, apps: List<File?>): List<StorageFolder> {
        val folders = mutableListOf<StorageFolder>()
        fun include(root: File?, label: String) {
            if (root == null || !root.isAbsolute || !root.canRead() ||
                !java.nio.file.Files.isDirectory(root.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            if (folders.none { it.root == root }) folders += StorageFolder(root, label)
        }
        include(apps.firstOrNull(), tr("local_download_places.chunks_app_folder", "Chunks app folder"))
        include(shared, "Downloads/$PUBLIC_FOLDER_NAME")
        apps.drop(1).forEachIndexed { index, root -> include(root, tr("local_download_places.external_app_folder",
            "External app folder {index}",
            index + 1)) }
        include(previous, tr("local_download_places.last_download_folder", "Last download folder"))
        return folders.sortedByDescending { it.root == previous }
    }

    /**
     * IO lane, only after an explicit Add confirmation: lazily create
     * Downloads/Chunks Downloads if needed and re-verify writes right before
     * the engine uses the folder. Returns null instead of a false success.
     */
    fun materialize(place: LocalDownloadPlace): File? = materialize(place) {}

    // The callback reports the actual failed gate, never a path or exception.
    // It does not run an additional probe, change the selected root or retry.
    fun materialize(place: LocalDownloadPlace, onRefused: (LocalPlaceFailure) -> Unit): File? {
        val root = when (place.kind) {
            LocalPlaceKind.PUBLIC_DOWNLOADS -> place.root.parentFile
                ?.let { LocalPlaceWriteProbe.ensureChild(it, place.root.name) }
            else -> place.root.takeIf { it.isDirectory || it.mkdirs() }
        } ?: run {
            onRefused(LocalPlaceFailure.ROOT_UNAVAILABLE)
            return null
        }
        val failure = LocalPlaceWriteProbe.verifyFailure(root)
        if (failure != null) {
            onRefused(failure)
            return null
        }
        return root
    }
}
