package io.github.gamesbyian.chunks

import android.content.Context
import android.os.StatFs
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.model.LocalAddStoragePlanner
import io.github.gamesbyian.chunks.model.LocalAddStoragePreflight
import io.github.gamesbyian.chunks.model.LocalFolderInventoryProbe
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The folder advisory budget and target volume are distinct observations.
 * An as-yet uncreated Place may borrow a parent volume's free-space sample,
 * but never its folder inventory or advisory cap. No writes or admission.
 */
internal object LocalAddStorageObservation {
    fun read(
        root: File,
        target: File,
        declaredBytes: Long,
        capReader: (File) -> Long?,
        freeReader: (File) -> Long?,
        folderPercent: (File) -> Int? = { null },
        checkCurrent: () -> Unit = {},
        volumeLimit: (File) -> LocalAddStoragePreflight.VolumeProjection? = { null }
    ): LocalAddStoragePreflight {
        fun unavailable() = LocalAddStoragePlanner.assess(declaredBytes, null, null, null)
        fun directory(file: File) = Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        fun absent(file: File) = Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!root.isAbsolute || !target.isAbsolute ||
            root.toPath().normalize() != root.toPath() || target.toPath().normalize() != target.toPath() ||
            (target != root && target.parentFile != root)) return unavailable()
        return try {
            val rootExists = directory(root)
            if (!rootExists && !absent(root)) return unavailable()
            val volumeFolder = when {
                !rootExists -> root.parentFile?.takeIf(::directory)
                target == root -> root
                directory(target) && target.canonicalFile.parentFile == root.canonicalFile -> target
                absent(target) -> root
                else -> null
            }
            // An existing non-directory, link or inaccessible target is not
            // a lazily created child. Do not borrow free space for it.
            val free = volumeFolder?.let { safeRead { freeReader(it) } }
            val survey = if (rootExists) safeRead { LocalFolderInventoryProbe.measure(root, checkCurrent = checkCurrent) } else null
            val cap = if (rootExists) safeRead { capReader(root) } else null
            val volume = volumeFolder?.let { safeRead { volumeLimit(it) } }
            val percent = if (cap != null) safeRead { folderPercent(root) } else null
            LocalAddStoragePlanner.assess(declaredBytes, survey, cap, free).copy(volumeLimit = volume,
                folderPercent = percent)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            unavailable()
        }
    }

    private fun <T> safeRead(block: () -> T?): T? = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    fun read(context: Context, root: File, target: File, declaredBytes: Long,
             checkCurrent: () -> Unit): LocalAddStoragePreflight {
        val store = LocalCapPreferenceStore(context)
        return read(root, target, declaredBytes,
            capReader = store::get,
            freeReader = { StatFs(it.absolutePath).availableBytes.takeIf { bytes -> bytes >= 0L } },
            folderPercent = store::percent,
            checkCurrent = checkCurrent,
            volumeLimit = { readLimit(context, it, store, checkCurrent) })
    }

    private fun readLimit(context: Context, target: File,
                          store: LocalCapPreferenceStore, checkCurrent: () -> Unit): LocalAddStoragePreflight.VolumeProjection? {
        val manager = context.getSystemService(android.os.storage.StorageManager::class.java) ?: return null
        val id = manager.getUuidForPath(target)
        val setting = store.volumeLimit(id)
        val limit = setting.bytes ?: return null
        // The target may be the parent of a not-yet-created Place. It supplies
        // the volume ID only. Never scan it unless it is already a listed root.
        fun scope() = LocalVolumeFolders.readAll(context, LocalDownloadPlaces.storageFolders(context).map { it.root })
            .singleOrNull { it.id == id }
        val folders = scope()
        val measurement = folders?.let { LocalAllocatedFolderProbe.measureRoots(it.roots, checkCurrent = checkCurrent) }
        if (manager.getUuidForPath(target) != id || store.volumeLimit(id) != setting) return null
        val used = measurement?.takeIf { it.complete && scope() == folders }?.allocatedBytes
        return LocalAddStoragePreflight.VolumeProjection(limit, used, setting.warningPercent)
    }
}

/** The state cell is replaced synchronously with every exact source/root/target
 * change, even before the previous asynchronous effect can be cancelled.
 * A same-infohash source replacement cannot display the previous observation.
 */
@Composable
internal fun rememberLocalAddStoragePreflight(
    review: PendingLocalAdd?,
    root: File?,
    target: File?,
    placeRevision: Int,
    resumeRevision: Int,
    read: ((Context, File, File, Long) -> LocalAddStoragePreflight)? = null
): LocalAddStoragePreflight? {
    val context = LocalContext.current
    val result = remember(context, review, root, target, placeRevision, resumeRevision, read) {
        mutableStateOf<LocalAddStoragePreflight?>(null)
    }
    LaunchedEffect(result) {
        if (review != null && root != null && target != null) {
            result.value = withContext(Dispatchers.IO) {
                read?.invoke(context, root, target, review.preview.sizeBytes)
                    ?: LocalAddStorageObservation.read(context, root, target, review.preview.sizeBytes) { ensureActive() }
            }
        }
    }
    return result.value
}
