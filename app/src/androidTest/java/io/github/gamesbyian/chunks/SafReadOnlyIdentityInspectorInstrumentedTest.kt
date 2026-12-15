package io.github.gamesbyian.chunks

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.storage.SafCreationCandidate
import io.github.gamesbyian.chunks.storage.SafReadOnlyIdentityInspector
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** SAF ContentResolver fixture only; no claim of vendor-provider atomicity. */
@RunWith(AndroidJUnit4::class)
class SafReadOnlyIdentityInspectorInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var fixture: OwnedFixtureDocumentsTree

    @Before fun setup() {
        fixture = OwnedFixtureDocumentsTree(context, "identity-inspector-")
    }

    @After fun cleanup() {
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun existingUriReturnedAsCreateResultIsRejectedWithoutOpeningIt() {
        val foreign = File(fixture.directory, "foreign.bin")
        foreign.writeBytes("FOREIGN-BYTES".toByteArray())
        val bytes = foreign.readBytes()
        val inspector = SafReadOnlyIdentityInspector(context.contentResolver, fixture.tree, fixture.root)
        val before = inspector.snapshot()
        assertNotNull(before)
        val existing = fixture.childDocument("foreign.bin")
        val result = inspector.inspectReturned(before, existing, "foreign.bin")
        assertEquals(SafCreationCandidate.Result.REJECT, result)
        assertArrayEquals(bytes, foreign.readBytes())
    }

    @Test fun newUriIsOnlyUnprovenEvenWhenBothInventoriesAgree() {
        File(fixture.directory, "foreign.bin").writeText("preserve")
        val inspector = SafReadOnlyIdentityInspector(context.contentResolver, fixture.tree, fixture.root)
        val before = inspector.snapshot()
        assertNotNull(before)
        val candidate = DocumentsContract.createDocument(context.contentResolver, fixture.root,
            "application/octet-stream", "new.bin")
        assertNotNull(candidate)
        assertEquals(SafCreationCandidate.Result.UNPROVEN_CANDIDATE,
            inspector.inspectReturned(before, candidate, "new.bin"))
        assertEquals("preserve", File(fixture.directory, "foreign.bin").readText())
        assertEquals(0L, File(fixture.directory, "new.bin").length())
    }

    @Test fun crossScopeOrMalformedUriIsRejected() {
        val inspector = SafReadOnlyIdentityInspector(context.contentResolver, fixture.tree, fixture.root)
        val before = inspector.snapshot()
        val wrong = android.net.Uri.parse("content://unrelated.provider/tree/root/document/root%2Ff")
        assertEquals(SafCreationCandidate.Result.REJECT,
            inspector.inspectReturned(before, wrong, "f"))
        assertEquals(SafCreationCandidate.Result.REJECT,
            inspector.inspectReturned(before, null, "f"))
    }
}
