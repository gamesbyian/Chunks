package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.DownloadsSpaceChange
import io.github.gamesbyian.chunks.LocalDeleteSpace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A verified exact-identity user request, not a claim that asynchronous native
 * deletion has finished. Separate readback must inspect the real payload files.
 */
enum class LocalDeleteDataDispatch { REQUESTED, REFUSED, UNCERTAIN, NOT_FOUND }
enum class LocalDeleteDataReadback { ABSENT, STILL_PRESENT, UNAVAILABLE, NATIVE_FAILED }

internal sealed interface LocalDeleteDataPreview {
    /** [allocatedBytes] is what the files hold on disk now, or null when it could not be measured. */
    data class Reviewed(val fileCount: Int, val allocatedBytes: Long? = null) : LocalDeleteDataPreview
    data class Blocked(val reason: String) : LocalDeleteDataPreview
}

data class LocalDeleteDataReceipt(
    val dispatch: LocalDeleteDataDispatch,
    val targets: List<File> = emptyList(),
    val reason: String? = null,
    internal val nativeCompletion: CompletableDeferred<Boolean?>? = null
) {
    /** Free space on the files' volume just before the request, and once they were confirmed absent. */
    internal var volumeBefore: DownloadsSpaceChange? = null
    @Volatile internal var volumeAfter: DownloadsSpaceChange? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun nativeDeletionResult(): Boolean? =
        nativeCompletion?.takeIf { it.isCompleted }?.getCompleted()

    private val canReadBack: Boolean
        get() = targets.isNotEmpty() &&
            (dispatch == LocalDeleteDataDispatch.REQUESTED || dispatch == LocalDeleteDataDispatch.UNCERTAIN)

    /** Wait for the native result, then independently verify the exact reviewed paths. */
    internal suspend fun awaitReadback(timeoutMs: Long = 15_000L): LocalDeleteDataReadback =
        withContext(Dispatchers.IO) {
            val settled = nativeCompletion ?: return@withContext LocalDeleteDataReadback.UNAVAILABLE
            if (!canReadBack) return@withContext LocalDeleteDataReadback.UNAVAILABLE
            val result = withTimeoutOrNull(timeoutMs) {
                if (settled.await() == null) return@withTimeoutOrNull LocalDeleteDataReadback.UNAVAILABLE
                var observed = payloadReadback()
                while (observed == LocalDeleteDataReadback.UNAVAILABLE) {
                    delay(150)
                    observed = payloadReadback()
                }
                observed
            } ?: payloadReadback()
            if (result == LocalDeleteDataReadback.ABSENT) volumeAfter = LocalDeleteSpace.volume(targets)
            result
        }

    /** Independent read-only witness, including pre-existing ordinary payload files. */
    fun payloadReadback(): LocalDeleteDataReadback {
        if (!canReadBack) return LocalDeleteDataReadback.UNAVAILABLE
        // JNI removal is asynchronous. Mere absence before a matching native
        // deletion alert cannot certify this delete-data operation.
        when (nativeDeletionResult()) {
            true -> Unit
            false -> return LocalDeleteDataReadback.NATIVE_FAILED
            null -> return LocalDeleteDataReadback.UNAVAILABLE
        }
        for (target in targets) {
            val path = target.toPath()
            try {
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                    return LocalDeleteDataReadback.STILL_PRESENT
                if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
                    return LocalDeleteDataReadback.UNAVAILABLE
            } catch (_: Exception) { return LocalDeleteDataReadback.UNAVAILABLE }
        }
        return LocalDeleteDataReadback.ABSENT
    }
}
