package io.github.gamesbyian.chunks

import android.util.Log
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice

/**
 * Bounded witness for an installed test that loses Activity foreground focus.
 *
 * #2682 shard 1 failed five tests at explicit focus preconditions and two at
 * later clipboard/semantic boundaries, without saying which window held focus.
 * This records one fixed-format line at the failing boundary, then rethrows the
 * original failure unchanged: timeouts, recoveries and assertions stay as they
 * are. Only fixed labels and Booleans are logged, never a window title, package
 * name, clipboard text or assertion message.
 */
internal object ForegroundFocusWitness {
    enum class Stage(val label: String) {
        CLIPBOARD_URI_READ("clipboard-uri-read"),
        FILES_MANIFEST_COPY("files-manifest-copy"),
        NESTED_ZIP_REVIEW_COPY("nested-zip-review-copy"),
        NESTED_ZIP_PUBLISH_COPY("nested-zip-publish-copy"),
        ZIP_KEYBOARD_RETURN("zip-keyboard-return"),
        SEEDING_KEYBOARD_RETURN("seeding-keyboard-return"),
        CREATE_HASH_READBACK("create-hash-readback"),
        DISCOVERY_ACTION("discovery-action"),
    }

    const val TAG = "ChunksFocusWitness"

    /** Runs [block]; on any failure records the focus witness for [stage] and rethrows it unchanged. */
    inline fun <T> atBoundary(stage: Stage, device: UiDevice, ownPackage: String,
                              noinline activityFocused: () -> Boolean?, block: () -> T): T =
        try {
            block()
        } catch (failure: Throwable) {
            runCatching { record(stage, device, ownPackage, activityFocused) }
            throw failure
        }

    fun record(stage: Stage, device: UiDevice, ownPackage: String, activityFocused: () -> Boolean?) {
        val focusLine = runCatching { device.executeShellCommand("dumpsys window displays") }.getOrNull()
            ?.lineSequence()?.map { it.trim() }?.firstOrNull { it.startsWith("mCurrentFocus=") }
        val focus = classify(focusLine, ownPackage)
        val anrVisible = runCatching { device.findObject(By.textContains("isn't responding")) != null }
            .getOrNull()?.toString() ?: "unavailable"
        val activity = runCatching { activityFocused() }.getOrNull()?.toString() ?: "unavailable"
        Log.i(TAG, "CHUNKS_SAFE_DIAG foreground-focus stage=${stage.label} focus=$focus " +
            "anrVisible=$anrVisible activityFocused=$activity")
    }

    /** Kind of window in the window manager's current-focus line; never the line itself. */
    internal fun classify(line: String?, ownPackage: String): String = when {
        line == null -> "unavailable"
        line.contains("Application Not Responding") -> "anr-dialog"
        line.contains("Application Error") -> "crash-dialog"
        line.contains("=null") -> "none"
        line.contains(ownPackage) -> "chunks"
        line.contains("InputMethod") -> "ime"
        line.contains("documentsui") -> "documents-ui"
        line.contains("permissioncontroller") -> "permission-controller"
        line.contains("launcher", ignoreCase = true) -> "launcher"
        line.contains("com.android.systemui") || line.contains("NotificationShade") ||
            line.contains("StatusBar") -> "system-ui"
        else -> "other"
    }
}
