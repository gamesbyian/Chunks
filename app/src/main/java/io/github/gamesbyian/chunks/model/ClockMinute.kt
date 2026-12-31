package io.github.gamesbyian.chunks.model

import java.time.LocalTime

/** One locale-independent clock minute for reviewed schedule fields and their wire values. */
internal object ClockMinute {
    fun parse(text: String, allowShortHour: Boolean = false): Int? {
        if (text.length != 5 && !(allowShortHour && text.length == 4)) return null
        val colon = text.length - 3
        if (text[colon] != ':') return null
        val hour = if (colon == 1) digit(text[0]) else pair(text[0], text[1])
        val minute = pair(text[colon + 1], text[colon + 2])
        return if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
    }

    fun localTime(text: String): LocalTime? = parse(text)?.let { LocalTime.ofSecondOfDay(it * 60L) }

    fun format(minute: Int): String = LocalTime.ofSecondOfDay(minute * 60L).toString()

    private fun digit(value: Char): Int = if (value in '0'..'9') value - '0' else -1

    private fun pair(first: Char, second: Char): Int {
        val high = digit(first)
        val low = digit(second)
        return if (high >= 0 && low >= 0) high * 10 + low else -1
    }
}
