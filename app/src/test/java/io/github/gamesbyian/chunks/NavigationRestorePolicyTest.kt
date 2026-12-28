package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Test

class NavigationRestorePolicyTest {
    @Test fun canonicalTransfersConnectionsAndReadOnlyOptionsRestoreSafely() {
        for (safe in listOf("SERVER", "COMBINED", "MEDIA", "OPTIONS", "ADD_CHOOSE")) {
            assertEquals(safe, NavigationRestorePolicy.restorableSection(safe))
        }
    }

    @Test fun oldLocalAndRemoteListsMigrateToOneReadOnlyCanonicalCatalog() {
        for (old in listOf("LOCAL", "TRANSFERS")) {
            assertEquals("COMBINED", NavigationRestorePolicy.restorableSection(old))
        }
    }

    @Test fun oldLocalAddRestoresOnlyEmptyUniversalDestinationShell() {
        assertEquals("ADD_CHOOSE", NavigationRestorePolicy.restorableSection("LOCAL_ADD"))
    }

    @Test fun commandAndUnrecognizedRoutesNeverRestoreAsActions() {
        for (unsafe in listOf("ADD", "CREATE", "SEEDING", "NAMES", "SNAPSHOT",
            "SNAPSHOT_INSPECT", "PLACES", "ORGANIZE", "ARCHIVES",
            "", "NOT_A_ROUTE", "LOCAL;ADD", null)) {
            assertEquals("COMBINED", NavigationRestorePolicy.restorableSection(unsafe))
        }
    }
    @Test fun retainedCreateReviewResumesOnlyFromSafeRestoredShell() {
        assertEquals(true, NavigationRestorePolicy.resumeRetainedCreateReview(
            "COMBINED", false, retainedRequest = true, retainedSource = false))
        assertEquals(true, NavigationRestorePolicy.resumeRetainedCreateReview(
            "COMBINED", false, retainedRequest = false, retainedSource = true))
        assertEquals(false, NavigationRestorePolicy.resumeRetainedCreateReview(
            "COMBINED", false, retainedRequest = false, retainedSource = false))
        assertEquals(false, NavigationRestorePolicy.resumeRetainedCreateReview(
            "COMBINED", true, retainedRequest = true, retainedSource = true))
        assertEquals(false, NavigationRestorePolicy.resumeRetainedCreateReview(
            "OPTIONS", false, retainedRequest = true, retainedSource = true))
        // Process death still never restores CREATE from saved navigation alone.
        assertEquals("COMBINED", NavigationRestorePolicy.restorableSection("CREATE"))
    }

}
