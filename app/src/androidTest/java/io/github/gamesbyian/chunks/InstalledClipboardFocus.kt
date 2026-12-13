package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.ComponentName
import android.os.SystemClock
import android.util.Log
import android.view.inspector.WindowInspector
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice

/** Recover one exact unrelated *system app* ANR, never an app failure.
 *
 * Run 42808797258 attempt 1 captured the full emulator window with an
 * Android "Messages isn't responding" overlay, while the Chunks-root
 * screenshot showed the expected healthy Transfers screen underneath.
 * The older reproducible Pixel Launcher ANR has the same focus impact.
 * Only these two exact observed system labels permit clicking "Wait".
 * Never dismiss a Chunks ANR, an unknown app, permission prompt or
 * generic overlay. Real activity focus and all clipboard/Add positive
 * assertions are still independently required after the dismissal.
 */
internal fun dismissExactUnrelatedSystemAnr(device: UiDevice): Boolean {
    val knownUnrelatedSystemApp = listOf(
        "Pixel Launcher isn't responding",
        "Messages isn't responding"
    ).any { device.findObject(By.text(it)) != null }
    if (!knownUnrelatedSystemApp) return false
    val wait = device.findObject(By.text("Wait")) ?: return false
    return runCatching { wait.click(); true }.getOrDefault(false)
}


/** A Compose dialog is a different Android window owned by the same Activity. */
internal fun AndroidComposeTestRule<*, *>.awaitClipboardDialogFocus(activity: Activity, device: UiDevice) {
    onNode(isDialog()).assertExists()
    var dismissedKnownSystemAnr = false
    var nextProbe = 0L
    waitUntil(15_000L) {
        val focused = runOnUiThread {
            val activityRoot = activity.window.decorView
            WindowInspector.getGlobalWindowViews().any { root ->
                root !== activityRoot && root.hasWindowFocus()
            }
        }
        val now = SystemClock.elapsedRealtime()
        if (!focused && !dismissedKnownSystemAnr && now >= nextProbe) {
            nextProbe = now + 500L
            dismissedKnownSystemAnr = dismissExactUnrelatedSystemAnr(device)
        }
        focused
    }
}

/** Kind of window holding input focus, from the window manager's current-focus line only. */
internal fun focusedWindowKind(device: UiDevice, ownPackage: String): String {
    val line = runCatching { device.executeShellCommand("dumpsys window displays") }.getOrNull()
        ?.lineSequence()?.map { it.trim() }?.firstOrNull { it.startsWith("mCurrentFocus=") } ?: return "unavailable"
    return when {
        line == "mCurrentFocus=null" -> "none"
        line.contains(ownPackage) -> "test-activity"
        line.contains("Clipboard", ignoreCase = true) -> "clipboard-overlay"
        line.contains("com.android.systemui") -> "systemui"
        line.contains("launcher", ignoreCase = true) -> "launcher"
        else -> "other"
    }
}

internal enum class ClipboardFocusCase(val label: String) {
    MAGNET("magnet"), URI("uri"), INFORMATION("information"),
    SPEED_CALENDAR("speed-calendar"), ACTIVITY_WINDOW("activity-window"), STORAGE_READINGS("storage-readings"),
}

private val windowComponent = Regex("""(?:^|[\s'\"])([A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+)(?=[}\s'\"]|$)""")
private val displayHeader = Regex("""^Display:.*\bmDisplayId=(\d+)\b""")
private const val lastInputAnr = "Input Dispatcher State at time of last ANR:"

private fun componentOwner(line: String?, target: ComponentName): String {
    if (line == null) return "unavailable"
    if (line == "mCurrentFocus=null" || line.endsWith("name='<none>'")) return "none"
    val component = windowComponent.find(line)?.groupValues?.get(1)
        ?.let(ComponentName::unflattenFromString) ?: return "unavailable"
    return when {
        component == target -> "target"
        component.packageName == target.packageName -> "same-app"
        else -> "external"
    }
}

private fun liveInputWindow(raw: String?): String? {
    val lines = raw?.substringBefore(lastInputAnr)?.lines() ?: return null
    val section = lines.indices.filter {
        lines[it].trim() == "FocusedWindows:" || lines[it].trim() == "FocusedWindows: <none>"
    }.singleOrNull() ?: return null
    if (lines[section].trim().endsWith("<none>")) return "name='<none>'"
    val indent = lines[section].indexOfFirst { it != ' ' }
    val following = lines.drop(section + 1)
    val end = following.indexOfFirst { it.isNotBlank() && it.indexOfFirst { ch -> ch != ' ' } <= indent }
    if (end < 0) return null
    val rows = following.take(end).map(String::trim).filter { it.startsWith("displayId=0,") }
    if (rows.isEmpty()) return "name='<none>'"
    return rows.singleOrNull()?.takeIf { it.contains("name=") }
}

private data class ClipboardRootFocus(
    val attached: Boolean,
    val focused: Boolean,
    val others: Int,
    val defaultDisplay: Boolean,
)

/** Compare the expected Activity, its process windows and the guest's two focus authorities. */
internal fun ComposeTestRule.recordClipboardFocusOwner(
    activity: Activity,
    device: UiDevice,
    category: ClipboardFocusCase,
) {
    val roots = runCatching {
        runOnUiThread {
            val root = activity.window.decorView
            ClipboardRootFocus(root.isAttachedToWindow, root.hasWindowFocus(),
                WindowInspector.getGlobalWindowViews().count { it !== root && it.hasWindowFocus() }.coerceAtMost(3),
                root.display?.displayId == android.view.Display.DEFAULT_DISPLAY)
        }
    }.getOrNull()
    val windowLines = runCatching { device.executeShellCommand("dumpsys -t 5 window displays") }
        .getOrNull()?.takeUnless { "DUMP TIMEOUT" in it }?.lineSequence()?.map(String::trim)
    val nonDefaultDisplay = windowLines?.any { line ->
        displayHeader.find(line)?.groupValues?.get(1)?.let { it != "0" } == true
    } == true
    val window = if (nonDefaultDisplay || roots?.defaultDisplay != true) null else
        windowLines?.filter { it.startsWith("mCurrentFocus=") }?.singleOrNull()
    val input = if (roots?.defaultDisplay == true) {
        liveInputWindow(runCatching { device.executeShellCommand("dumpsys -t 5 input") }
            .getOrNull()?.takeIf { it.length <= 4 * 1024 * 1024 && "DUMP TIMEOUT" !in it })
    } else null
    Log.i(ForegroundFocusWitness.TAG,
        "CHUNKS_SAFE_DIAG clipboard-focus-owner case=${category.label} " +
            "attached=${roots?.attached ?: "unavailable"} focused=${roots?.focused ?: "unavailable"} " +
            "otherFocused=${roots?.others ?: "unavailable"} wm=${componentOwner(window, activity.componentName)} " +
            "input=${componentOwner(input, activity.componentName)}")
}

/** A diagnostic read after the original action or readiness boundary has actually timed out. */
internal fun ComposeTestRule.observeClipboardTimeout(activity: Activity, category: ClipboardFocusCase, action: () -> Unit) {
    try {
        action()
    } catch (failure: ComposeTimeoutException) {
        runCatching {
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            recordClipboardFocusOwner(activity, device, category)
        }
        throw failure
    }
}

/** Record window ownership at a failed clipboard checkpoint without logging any window text. */
internal fun AndroidComposeTestRule<*, *>.recordClipboardCheckpoint(
    activity: Activity,
    device: UiDevice,
    caseName: String,
    stage: String
) {
    val (activityFocused, otherAppWindowFocused) = runOnUiThread {
        val root = activity.window.decorView
        activity.hasWindowFocus() to WindowInspector.getGlobalWindowViews()
            .any { it !== root && it.hasWindowFocus() }
    }
    val windowKind = focusedWindowKind(device, activity.packageName)
    Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG clipboard-checkpoint case=$caseName stage=$stage " +
        "activityFocused=$activityFocused otherAppWindowFocused=$otherAppWindowFocused windowKind=$windowKind")
}
