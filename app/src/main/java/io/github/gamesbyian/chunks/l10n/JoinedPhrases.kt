package io.github.gamesbyian.chunks.l10n

/** "a and b", with the word and the order of the language that is shown. Three or more are joined from the left. */
fun joinedWithAnd(items: List<String>): String = items.reduceOrNull { first, second ->
    tr("l10n.both", "{first} and {second}", first, second) }.orEmpty()

/** "a or b", as [joinedWithAnd]. */
fun joinedWithOr(items: List<String>): String = items.reduceOrNull { first, second ->
    tr("l10n.either", "{first} or {second}", first, second) }.orEmpty()
