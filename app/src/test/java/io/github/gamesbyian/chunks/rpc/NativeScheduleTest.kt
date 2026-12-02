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

class ClientScheduleEditorRulesTest {
    @Test fun daysAreNormalizedAndEncodedForEachClient() {
        val weekdays = NativeSchedule.Days.Specific((1..5).toList())
        org.junit.Assert.assertEquals(NativeSchedule.Days.Weekdays, ClientScheduleEditor.normalized(weekdays))
        assertEquals(62L, ClientScheduleEditor.transmissionMask(weekdays))
        assertEquals(1L + 8L, ClientScheduleEditor.transmissionMask(NativeSchedule.Days.Specific(listOf(3, 7))))
        assertEquals(1L, ClientScheduleEditor.qbittorrentDays(weekdays))
        assertEquals(9L, ClientScheduleEditor.qbittorrentDays(NativeSchedule.Days.Specific(listOf(7))))
        assertNull(ClientScheduleEditor.qbittorrentDays(NativeSchedule.Days.Specific(listOf(1, 3))))
    }

    @Test fun representabilityRefusesWhatAClientCannotStore() {
        val two = ScheduleTarget.Days(NativeSchedule.Days.Specific(listOf(1, 3)))
        org.junit.Assert.assertNotNull(ClientScheduleEditor.representable(TorrentClientKind.QBITTORRENT, ScheduleField.DAYS, two))
        assertNull(ClientScheduleEditor.representable(TorrentClientKind.TRANSMISSION, ScheduleField.DAYS, two))
        org.junit.Assert.assertNotNull(ClientScheduleEditor.representable(TorrentClientKind.TRANSMISSION, ScheduleField.DAYS,
            ScheduleTarget.Days(NativeSchedule.Days.Specific(emptyList()))))
        org.junit.Assert.assertNotNull(ClientScheduleEditor.representable(TorrentClientKind.TRANSMISSION, ScheduleField.START,
            ScheduleTarget.Minute(1440)))
        org.junit.Assert.assertNotNull(ClientScheduleEditor.representable(TorrentClientKind.TRANSMISSION, ScheduleField.END,
            ScheduleTarget.Switch(true)))
    }

    @Test fun onlyRealClockTimesParse() {
        assertEquals(9 * 60 + 5, io.github.gamesbyian.chunks.parseTime("09:05"))
        assertEquals(23 * 60 + 59, io.github.gamesbyian.chunks.parseTime("23:59"))
        for (bad in listOf("24:00", "9:60", "0905", "", "12:5")) assertNull(bad, io.github.gamesbyian.chunks.parseTime(bad))
    }
}
