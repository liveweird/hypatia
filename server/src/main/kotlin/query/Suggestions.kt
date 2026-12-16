package ch.nokillswit.query

/* "Did you mean …?" for the names a query may mistype. Pure. */

private fun fold(value: String): String = value.trim().lowercase()

/** The edit distance between [a] and [b], by the classic two-row table. */
internal fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(current[j - 1] + 1, previous[j] + 1, previous[j - 1] + cost)
        }
        val swap = previous
        previous = current
        current = swap
    }
    return previous[b.length]
}

/**
 * The nearest [candidates] entry to a mistyped [input]: an exact match ignoring case, otherwise the closest within a third of its
 * length, or one it is a prefix or (from 3 characters) a part of; ties go to the shorter distance, then the alphabet.
 */
internal fun suggest(input: String, candidates: Collection<String>): String? {
    if (input.length > MAX_SUGGESTION_INPUT_CHARS) return null
    val folded = fold(input)
    candidates.firstOrNull { fold(it) == folded }?.let { return it }
    val threshold = maxOf(2, folded.length / 3)
    return candidates.map { it to levenshtein(folded, fold(it)) }
        .filter { (candidate, distance) -> qualifies(folded, fold(candidate), distance, threshold) }
        .minWithOrNull(compareBy({ it.second }, { fold(it.first) }))?.first
}

private fun qualifies(input: String, candidate: String, distance: Int, threshold: Int): Boolean =
    distance <= threshold || candidate.startsWith(input) || (input.length >= 3 && candidate.contains(input))
