package io.github.gamesbyian.chunks.model

import java.util.Locale

/** Stable case-insensitive file order with numeric runs, such as Part 2 before Part 10. */
internal fun <T> Iterable<T>.sortedByNaturalPath(
    primary: Comparator<T>? = null,
    ties: Comparator<T>? = null,
    path: (T) -> String
): List<T> = map { it to path(it).lowercase(Locale.ROOT) }.sortedWith { a, b ->
    val first = primary?.compare(a.first, b.first) ?: 0
    if (first != 0) first else {
        val byPath = comparePaths(a.second, b.second)
        if (byPath != 0) byPath else ties?.compare(a.first, b.first) ?: 0
    }
}.map { it.first }

private fun comparePaths(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val digitA = a[i].isDigit()
        val digitB = b[j].isDigit()
        if (digitA && digitB) {
            val startA = i
            val startB = j
            while (i < a.length && a[i].isDigit()) i++
            while (j < b.length && b[j].isDigit()) j++
            val number = compareNumberRuns(a, startA, i, b, startB, j)
            if (number != 0) return number
        } else {
            // Keep every decimal digit in the same sort group relative to punctuation and text.
            val difference = (if (digitA) '0' else a[i]) - (if (digitB) '0' else b[j])
            i++
            j++
            if (difference != 0) return difference
        }
    }
    return (a.length - i) - (b.length - j)
}

/** Archive names compare entire text runs, retaining the established first-page order for punctuation and ties. */
internal fun compareNaturalPathRuns(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val endA = endOfAsciiRun(a, i)
        val endB = endOfAsciiRun(b, j)
        val byRun = if (a[i].isDigit() && b[j].isDigit()) compareNumberRuns(a, i, endA, b, j, endB)
            else compareRanges(a, i, endA, b, j, endB)
        if (byRun != 0) return byRun
        i = endA
        j = endB
    }
    return (a.length - i) - (b.length - j)
}

private fun endOfAsciiRun(value: String, start: Int): Int {
    val digit = value[start] in '0'..'9'
    var end = start + 1
    while (end < value.length && (value[end] in '0'..'9') == digit) end++
    return end
}

private fun compareNumberRuns(a: String, fromA: Int, toA: Int, b: String, fromB: Int, toB: Int): Int {
    var startA = fromA
    var startB = fromB
    while (startA < toA && a[startA] == '0') startA++
    while (startB < toB && b[startB] == '0') startB++
    val width = (toA - startA) - (toB - startB)
    return if (width == 0) compareRanges(a, startA, toA, b, startB, toB) else width
}

private fun compareRanges(a: String, fromA: Int, toA: Int, b: String, fromB: Int, toB: Int): Int {
    val sizeA = toA - fromA
    val sizeB = toB - fromB
    for (offset in 0 until minOf(sizeA, sizeB)) {
        val difference = a[fromA + offset] - b[fromB + offset]
        if (difference != 0) return difference
    }
    return sizeA - sizeB
}
