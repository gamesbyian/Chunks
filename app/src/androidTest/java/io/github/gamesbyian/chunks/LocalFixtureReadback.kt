package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.ComposeTestRule
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import org.junit.runners.model.MultipleFailureException

/** Supplies the complete native readback for tests that host a bare Details control. */
internal class LocalFixtureReadback(private val rule: ComposeTestRule) {
    private var pending: Pair<LocalTorrentEngine, String>? = null

    fun expectAfterDispatch(device: LocalTorrentEngine, hash: String) {
        check(pending == null)
        pending = device to hash
    }

    fun accept(device: LocalTorrentEngine, hash: String) {
        val fence = LocalMutationFence.revision
        rule.waitUntil(5_000) {
            val revision = fence.snapshot()
            if (!fence.isCurrent(revision)) return@waitUntil false
            val inventory = device.completeIdentityInventory() ?: return@waitUntil false
            if (hash !in inventory) return@waitUntil false
            rule.runOnUiThread { fence.acceptObservation(revision, inventory) && !fence.blocksMutations() }
        }
        pending = null
    }

    fun tearDown(primaryFailure: Throwable?, vararg cleanup: () -> Unit) {
        val failures = mutableListOf<Throwable>()
        // The command owner settles the fence. This fixture only supplies the
        // subsequent read, before closing the engine or deleting its files.
        runCatching { pending?.let { (device, hash) -> accept(device, hash) } }
            .exceptionOrNull()?.let(failures::add)
        cleanup.forEach { action -> runCatching(action).exceptionOrNull()?.let(failures::add) }
        if (primaryFailure != null) failures.forEach(primaryFailure::addSuppressed)
        else MultipleFailureException.assertEmpty(failures)
    }
}
