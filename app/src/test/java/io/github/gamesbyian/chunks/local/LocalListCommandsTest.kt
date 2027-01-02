package io.github.gamesbyian.chunks.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.FinishInOrderStore
import io.github.gamesbyian.chunks.LocalDeviceInventory
import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.LocalMutationFence
import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.TransferMoveStore
import io.github.gamesbyian.chunks.clearLocalMutationFence
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The engine is not running here, so no command can be confirmed, and each must say so without claiming a change. */
@RunWith(RobolectricTestRunner::class)
class LocalListCommandsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val inventory = LocalDeviceInventory()
    private lateinit var actions: LocalActionState
    private val row = LocalTransferStatus("1".repeat(40), "A movie", LocalTransferState.SEEDING, false, 1_000_000, 10, 10, 0, 0, 0, "/d", null)
    private val file = LocalTransferFile(0, "A movie.mkv", 10, 10, true)

    @Before fun noEngine() { clearLocalMutationFence(); assertNull(LocalEngineHolder.current()) }
    @After fun clearFence() { clearLocalMutationFence() }

    private fun run(use: (LocalListCommands) -> Unit) = runBlocking {
        coroutineScope {
            val scope: CoroutineScope = this
            actions = LocalActionState(inventory, { scope }, { null }, { null })
            use(LocalListCommands(context, { scope }, inventory, actions, FinishInOrderStore(context), TransferMoveStore(context),
                TransferAliasStore(context), movesChanged = {}, aliasesChanged = {}))
        }
    }

    @Test fun anUnconfirmedFileEditShowsNoFilesAndWaitsForAFreshList() {
        inventory.files = listOf(file)
        run { it.setFileWanted(row, file, wanted = false) }
        assertNotNull(actions.message)
        assertNull("the old rows would show a choice nobody confirmed", inventory.files)
        assertFalse(actions.busy)
        assertTrue(LocalMutationFence.revision.blocksMutations())
    }

    @Test fun anUnconfirmedRemoveIsNotReportedAsDone() {
        run { it.remove(row) }
        assertNotNull(actions.message)
        assertTrue(LocalMutationFence.revision.blocksMutations())
    }

    @Test fun aSecondCommandIsRefusedUntilAFreshList() {
        run { it.remove(row) }
        val first = actions.message
        run { it.setFileWanted(row, file, wanted = false) }
        assertTrue("$first", actions.message != first)
        assertFalse(actions.busy)
    }

    @Test fun anUnreadableSourceOpensNoRemoteReviewAndChangesNothing() {
        var opened = 0
        run { it.prepareRemote(row, sendMagnet = { opened++ }, sendDefinition = { _, _ -> opened++; true }) }
        assertEquals(0, opened)
        assertNotNull(actions.message)
        assertFalse("nothing was changed", LocalMutationFence.revision.blocksMutations())
    }
}
