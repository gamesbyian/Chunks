package io.github.gamesbyian.chunks.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Native day encodings map to one meaning; malformed values are refused, never guessed. */
class NativeScheduleTest {
    @Test fun transmissionBitmaskUsesSundayAsTheLowestBit() {
        assertEquals(NativeSchedule.Days.EveryDay, NativeSchedule.transmissionDays(127))
        assertEquals(NativeSchedule.Days.Weekdays, NativeSchedule.transmissionDays(62))
        assertEquals(NativeSchedule.Days.Weekends, NativeSchedule.transmissionDays(65))
        assertEquals(NativeSchedule.Days.Specific(listOf(1, 3)), NativeSchedule.transmissionDays(2 + 8))
        assertEquals(NativeSchedule.Days.Specific(listOf(7)), NativeSchedule.transmissionDays(1))
        for (bad in listOf(0L, 128L, -1L)) assertNull(NativeSchedule.transmissionDays(bad))
    }

    @Test fun qbittorrentEnumCoversEveryDayGroupsAndSingleDays() {
        assertEquals(NativeSchedule.Days.EveryDay, NativeSchedule.qbittorrentDays(0))
        assertEquals(NativeSchedule.Days.Weekdays, NativeSchedule.qbittorrentDays(1))
        assertEquals(NativeSchedule.Days.Weekends, NativeSchedule.qbittorrentDays(2))
        assertEquals(NativeSchedule.Days.Specific(listOf(1)), NativeSchedule.qbittorrentDays(3))
        assertEquals(NativeSchedule.Days.Specific(listOf(7)), NativeSchedule.qbittorrentDays(9))
        for (bad in listOf(-1L, 10L)) assertNull(NativeSchedule.qbittorrentDays(bad))
    }
}
