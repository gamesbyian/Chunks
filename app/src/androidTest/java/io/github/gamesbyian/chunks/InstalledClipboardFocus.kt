package io.github.gamesbyian.chunks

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

