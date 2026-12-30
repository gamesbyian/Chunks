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
        if (a[i].isDigit() && b[j].isDigit()) {
            while (i < a.length && a[i] == '0') i++
            while (j < b.length && b[j] == '0') j++
            val startA = i
            val startB = j
            while (i < a.length && a[i].isDigit()) i++
            while (j < b.length && b[j].isDigit()) j++
            val widthA = i - startA
            val widthB = j - startB
            if (widthA != widthB) return widthA - widthB
            for (offset in 0 until widthA) {
                val difference = a[startA + offset] - b[startB + offset]
                if (difference != 0) return difference
            }
        } else {
            val difference = a[i++] - b[j++]
            if (difference != 0) return difference
        }
    }
    return (a.length - i) - (b.length - j)
}
