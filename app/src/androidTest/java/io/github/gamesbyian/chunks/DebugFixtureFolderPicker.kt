package io.github.gamesbyian.chunks

import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import java.util.regex.Pattern

/** Drives Android's real tree chooser for the debug provider, with bounded pre-dispatch waits. */
internal class DebugFixtureFolderPicker(
    private val folderName: String,
    private val fixtureChildren: List<String>,
    private val diagnostic: String
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val launcherTitle = By.res("android", "alertTitle").text("Pixel Launcher isn't responding")
    private var launcherWaitClicks = 0
    private var awaitingLauncherClear = false

    private fun recoverKnownLauncher(stage: String) {
        if (awaitingLauncherClear || launcherWaitClicks >= 3 || device.currentPackageName != "android") return
        if (device.findObject(launcherTitle) == null) return
        val wait = device.findObject(By.res("android", "aerr_wait").text("Wait").clickable(true)) ?: return
        launcherWaitClicks++
        awaitingLauncherClear = true
        wait.click()
        Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG launcher-wait stage=$stage count=$launcherWaitClicks")
    }

    // A subsequent overlay gets its own bounded recovery only after the
    // intended window actually regained focus and the previous dialog vanished.
    private fun observeForegroundRecovery() {
        if (awaitingLauncherClear && device.findObject(launcherTitle) == null) awaitingLauncherClear = false
    }

    private fun pickerForeground() = device.currentPackageName in
        setOf("com.android.documentsui", "com.google.android.documentsui")

    private fun awaitPickerNode(selector: BySelector, stage: String): UiObject2? {
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (pickerForeground()) {
                observeForegroundRecovery()
                device.findObject(selector)?.let { return it }
            } else recoverKnownLauncher(stage)
            SystemClock.sleep(100)
        }
        return null
    }
    // Accessibility can navigate an unfocused Activity. Demand genuine
    // focus before navigation as well as before the single picker launch.
    // Match the existing #1974 external Pixel Launcher recovery exactly;
    // never dismiss an unknown dialog, app ANR or permission prompt.
    fun requireForeground(stage: String, activityFocused: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        var nextProbeAt = 0L
        while (!activityFocused() && SystemClock.elapsedRealtime() < deadline) {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextProbeAt) {
                nextProbeAt = now + 500L
                recoverKnownLauncher(stage)
            }
            SystemClock.sleep(100)
        }
        if (!activityFocused()) {
            pickerWitness(device, stage, launcherWaitClicks > 0)
            error("Chunks did not acquire window focus for the system folder chooser")
        }
        observeForegroundRecovery()
    }

    fun choose() {
        val roots = By.res(Pattern.compile(".*:id/roots_list"))
        val showRoots = By.desc("Show roots")
        val toolbar = By.res(Pattern.compile(".*:id/toolbar"))
        // DocumentsUI can close a restored drawer after the first visible
        // frame. Only dispatch the provider navigation once, but permit
        // bounded drawer opening when the real Show roots action is visible
        // and the drawer is absent on successive observations.
        val providerDeadline = SystemClock.elapsedRealtime() + 25_000L
        var selectedProvider = false
        var folderAlreadyOpen = false
        var drawerOpens = 0
        var nextOpenAt = 0L
        var closedSince = 0L
        while (!selectedProvider && SystemClock.elapsedRealtime() < providerDeadline) {
            val now = SystemClock.elapsedRealtime()
            if (!pickerForeground()) {
                recoverKnownLauncher("documents-ui")
                closedSince = 0L
                SystemClock.sleep(100)
                continue
            }
            observeForegroundRecovery()
            val drawer = device.findObject(roots)
            if (drawer != null) {
                closedSince = 0L
                val row = try {
                    drawer.findObject(By.text("Chunks debug fixture"))
                } catch (_: StaleObjectException) {
                    null
                }
                if (row != null) {
                    // An uncertain provider click remains a failure.
                    row.click()
                    selectedProvider = true
                    continue
                }
            } else {
                // An actual picker can restore the last visited provider or
                // directory. Do not force a redundant trip through roots.
                // The exact returned tree and persisted read-only grant are
                // still independently asserted in both caller journeys.
                val bar = device.findObject(toolbar)
                val atFolder = try {
                    bar?.findObject(By.text(folderName)) != null &&
                        device.findObject(By.text(Pattern.compile("(?i)^use this folder$"))) != null
                } catch (_: StaleObjectException) { false }
                val atRoot = try {
                    bar?.findObject(By.text("Chunks debug fixture")) != null &&
                        device.findObject(By.text(folderName)) != null
                } catch (_: StaleObjectException) { false }
                if (atFolder || atRoot) {
                    folderAlreadyOpen = atFolder
                    selectedProvider = true
                    continue
                }
                if (closedSince == 0L) closedSince = now
                if (now - closedSince >= 500L && now >= nextOpenAt && drawerOpens < 2) {
                    val action = device.findObject(showRoots)
                    if (action != null && device.findObject(roots) == null) {
                        action.click()
                        drawerOpens++
                        nextOpenAt = now + 2_000L
                        closedSince = 0L
                    }
                }
            }
            SystemClock.sleep(100)
        }
        if (!selectedProvider) {
            folderWitness(device, "provider-row", roots, drawerOpens, launcherWaitClicks > 0)
            error("The local fixture provider was absent from the Android folder chooser drawer")
        }
        if (!folderAlreadyOpen) {
            requireNotNull(awaitPickerNode(By.text(folderName), "folder-row")) {
                folderWitness(device, "folder-row", roots, drawerOpens, launcherWaitClicks > 0)
                "The exact fixture folder was absent from its provider"
            }.click()
        }
        val use = By.text(Pattern.compile("(?i)^use this folder$")).enabled(true)
        requireNotNull(awaitPickerNode(use, "use-folder")) {
            folderWitness(device, "use-folder", roots, drawerOpens, launcherWaitClicks > 0)
            "Android did not offer the selected folder"
        }.click()
        val allow = By.text(Pattern.compile("(?i)^allow$")).enabled(true)
        requireNotNull(awaitPickerNode(allow, "confirm-grant")) {
            folderWitness(device, "confirm-grant", roots, drawerOpens, launcherWaitClicks > 0)
            "Android did not ask for confirmation of this folder grant"
        }.click()
    }

    // Only coarse fixture-specific state is exported. Never dump provider
    // rows, document names, paths, URIs or the accessibility hierarchy.
    private fun folderWitness(
        device: UiDevice, stage: String, roots: androidx.test.uiautomator.BySelector,
        drawerOpens: Int, launcherWaitClicked: Boolean,
    ) {
        val providerRow = try {
            val uri = DocumentsContract.buildChildDocumentsUri(FixtureDocumentsProvider.authority(context), "root")
            val id = DocumentsContract.Document.COLUMN_DOCUMENT_ID
            val mime = DocumentsContract.Document.COLUMN_MIME_TYPE
            context.contentResolver.query(uri, arrayOf(id, mime), null, null, null)?.use { rows ->
                var present = false
                while (rows.moveToNext()) {
                    if (rows.getString(0) == "root/$folderName" &&
                        rows.getString(1) == DocumentsContract.Document.MIME_TYPE_DIR) present = true
                }
                if (present) "present" else "absent"
            } ?: "unavailable"
        } catch (_: Exception) {
            "unavailable"
        }
        val surface = when (device.currentPackageName) {
            "com.android.documentsui", "com.google.android.documentsui" -> "documents-ui"
            "com.google.android.apps.nexuslauncher", "com.android.launcher3" -> "launcher"
            "com.android.systemui" -> "system-ui"
            "android" -> "framework"
            "com.android.permissioncontroller", "com.google.android.permissioncontroller" -> "permission-controller"
            context.packageName -> "chunks"
            null -> "unavailable"
            else -> "other"
        }
        val showRootsVisible = device.findObject(By.desc("Show roots")) != null
        val drawerOpen = device.findObject(roots) != null
        val folderVisible = device.findObject(By.text(folderName)) != null
        val childVisible = fixtureChildren.any {
            device.findObject(By.text(it)) != null
        }
        val launcherAnr = device.findObject(By.text("Pixel Launcher isn't responding")) != null
        Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG ${diagnostic}-root stage=$stage providerRow=$providerRow " +
            "drawerOpen=$drawerOpen folderVisible=$folderVisible childVisible=$childVisible drawerOpens=$drawerOpens " +
            "surface=$surface showRootsVisible=$showRootsVisible launcherAnr=$launcherAnr waitClicked=$launcherWaitClicked")
    }

    private fun pickerWitness(device: UiDevice, stage: String, launcherWaitClicked: Boolean) {
        val surface = when (device.currentPackageName) {
            "com.android.documentsui", "com.google.android.documentsui" -> "documents-ui"
            "com.google.android.apps.nexuslauncher", "com.android.launcher3" -> "launcher"
            "com.android.systemui" -> "system-ui"
            "android" -> "framework"
            "com.android.permissioncontroller", "com.google.android.permissioncontroller" -> "permission-controller"
            context.packageName -> "chunks"
            null -> "unavailable"
            else -> "other"
        }
        val reportedSurface = if (diagnostic == "aligned-create" ||
            surface in setOf("documents-ui", "launcher", "chunks")) surface else "other"
        val launcherAnr = device.findObject(By.text("Pixel Launcher isn't responding")) != null
        Log.i("ChunksFocusWitness", "CHUNKS_SAFE_DIAG ${diagnostic}-picker stage=$stage surface=$reportedSurface " +
            "launcherAnr=$launcherAnr waitClicked=$launcherWaitClicked")
    }
}
