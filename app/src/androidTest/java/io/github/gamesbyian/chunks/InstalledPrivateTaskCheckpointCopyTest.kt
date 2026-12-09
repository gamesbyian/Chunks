package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledPrivateTaskCheckpointCopyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun copiesOnlyTheExactReviewedSavedCheckpoint() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val store = TransferOutcomeStore(instrumentation.targetContext)
        val scope = "fixture-local-${UUID.randomUUID()}"
        val otherScope = "$scope-other"
        val hash = "A".repeat(40)
        val step = "Vérifier  le dossier 🌿"
        val sentinel = "Existing fixture clipboard"
        val now = System.currentTimeMillis()
        val before = OutcomeObservation(true, 400_000, false, false, false, OutcomeEvidenceSource.LOCAL_ENGINE)
        val current = before.copy(progressPpm = 600_000)
        val saved = TransferOutcome.start(now).withGoal("Private goal", now).withNextStep(step, before, now)
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, store.save(scope, hash, null, saved).status)
        val visibleScope = mutableStateOf(otherScope)
        val clip = rule.activity.getSystemService(ClipboardManager::class.java)
        fun waitForWindow() = rule.waitUntil(15_000) {
            if (!rule.activity.hasWindowFocus() && listOf(
                    "Pixel Launcher isn't responding", "Messages isn't responding"
                ).any { device.findObject(By.text(it)) != null }) {
                device.findObject(By.text("Wait"))?.click()
            }
            rule.activity.hasWindowFocus()
        }
        fun count(label: String) = rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        try {
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        val shown = visibleScope.value
                        TransferOutcomeSection(shown, hash, current,
                            copyOwner = DetailCopyOwner(shown to hash) { visibleScope.value == shown })
                    }
                }
            }
            waitForWindow()
            rule.runOnIdle { clip.setPrimaryClip(ClipData.newPlainText("Fixture", sentinel)) }
            rule.waitUntil(15_000) { count("Track outcome") == 1 }
            assertEquals(0, count("Continue task"))
            rule.runOnIdle { visibleScope.value = scope }
            rule.waitUntil(15_000) { count("Continue task") == 1 }
            press("Continue task")
            assertEquals(1, count("Verified progress when saved was 40%. The client now reports 60%."))
            assertEquals(0, count("Copy next step"))
            assertEquals(sentinel, clip.primaryClip?.getItemAt(0)?.text?.toString())
            press("Review copy of next step")
            rule.waitUntil(15_000) { count(step) == 1 && count("Copy next step") == 1 }
            assertEquals(sentinel, clip.primaryClip?.getItemAt(0)?.text?.toString())
            waitForWindow()
            press("Copy next step")
            rule.waitUntil(15_000) { clip.primaryClip?.getItemAt(0)?.text?.toString() == step }
            assertTrue(clip.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(saved, store.read(scope, hash).outcome)
            press("Clear next step")
            rule.waitUntil(15_000) { count("Next step cleared.") == 1 && count("Copy next step") == 0 }
            val cleared = requireNotNull(store.read(scope, hash).outcome)
            assertEquals(null, cleared.checkpoint)
            assertEquals(saved.ownGoal, cleared.ownGoal)
            waitForWindow()
            assertEquals(step, clip.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            store.save(scope, hash, store.read(scope, hash).outcome, null)
        }
    }
}
