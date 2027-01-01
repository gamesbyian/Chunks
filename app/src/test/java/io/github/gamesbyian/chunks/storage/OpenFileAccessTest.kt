package io.github.gamesbyian.chunks.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenFileAccessTest {
    private fun record(flags: String) = "pos:\t0\nflags:\t$flags\nmnt_id:\t29\n"

    @Test fun readsTheAccessModeBelowTheOtherFlags() {
        assertEquals(0, OpenFileAccess.parse(record("02100000")))
        assertEquals(1, OpenFileAccess.parse(record("02100001")))
        assertEquals(2, OpenFileAccess.parse(record("0100002")))
    }

    @Test fun anUnreadableRecordMatchesNoAccessMode() {
        for (info in listOf("", "pos:\t0\n", record(""), record("9"), record("03"), record("-1"), record("0") + record("1")))
            assertEquals(info, OpenFileAccess.UNKNOWN, OpenFileAccess.parse(info))
    }
}
