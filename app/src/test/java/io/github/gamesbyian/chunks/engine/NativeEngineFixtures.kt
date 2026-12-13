package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.runners.model.MultipleFailureException

/** Registers local JVM engine fixtures before invoking their startup callback. */
internal class NativeEngineFixtures : AutoCloseable {
    private val owned = mutableListOf<LocalTorrentEngine>()

    fun start(
        config: LocalEngineConfig,
        startEngine: (LocalTorrentEngine) -> Unit = LocalTorrentEngine::start,
    ): LocalTorrentEngine = LocalTorrentEngine(config).also { engine ->
        owned.add(engine)
        startEngine(engine)
    }

    /** Verify the previous native session stopped before reopening its persisted state in the same JVM. */
    fun retire(engine: LocalTorrentEngine) {
        check(engine in owned) { "Native engine belongs to another fixture" }
        engine.close()
        assertEquals("Owning fixture left a native listener", 0, engine.listenPort())
        assertNull("Owning fixture left a native inventory", engine.completeIdentityInventory())
        owned.remove(engine)
    }

    fun snapshot(): List<LocalTorrentEngine> = owned.toList()

    override fun close() {
        val failures = snapshot().asReversed().mapNotNull { engine ->
            runCatching { retire(engine) }.exceptionOrNull()
        }
        MultipleFailureException.assertEmpty(failures)
    }
}
