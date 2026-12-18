package ch.nokillswit.connectors

/*
 * What a Redis key is turned into before anything of it is kept. A key name can hold personal data (`user:jan.kowalski@example.com`),
 * so no name is ever stored: only a PATTERN, in which every part that changes from key to key is a placeholder. This file is pure: it
 * knows nothing of Redis, a socket or the catalog, and `RedisKeyPatternsTest` pins every rule below.
 *
 * A key is cut into tokens:
 *  - Hard separators `:` `/` `|` and soft ones `.` `-` `_` end a token and stand in the pattern as they are (a run of them is cut at 4).
 *  - Braces `{` `}`, the hash tags of Redis Cluster (`user:{42}:profile`), end a token and are dropped: a pattern's own braces are
 *    placeholders, and a key must not be able to write one.
 *  - A part that is data, whatever the other keys are like, is a placeholder: `{id}` for digits, `{uuid}`, `{email}` (anything with an
 *    `@`), `{hash}` (hex of 16 or more, or a long random-looking run of letters and digits), `{date}` (ISO 8601 date or date and time).
 *    These are found before the separators are looked at, so `2024-01-02T10:11:12Z` and `jan@example.com` are one part each.
 *  - Any other part is a WORD. A word stays literal only when at least [MIN_SHARED_KEYS] scanned keys have the same word in that place
 *    after the same pattern so far, and only where that place is a NAMESPACE: where more than [MAX_SLOT_WORDS] different words (at the
 *    first place [MAX_ROOT_WORDS], where a shared Redis has its namespaces) are each shared by that many keys (a user name with its own
 *    keys, a tenant), none of them is kept. Every other word is `{x}`. So no name of a single key, or of a few, is ever kept. What
 *    cannot be told apart: one name that alone has 20 keys under a prefix is a namespace as far as the keys can say. The cliff is real:
 *    the 33rd word of a place makes all of them `{x}` (the 129th at the first), and what the catalog has under them goes REMOVED.
 *  - A scan that saw only a part of the keys may keep a word that the catalog has as literal at that place, where the count scaled to the
 *    keys of the database reaches the 20; the catalog's patterns are taken from tables that anybody may have entered, so on a scan that
 *    saw all the keys they are not looked at (they would tell whether a name is in a database), and such a word counts toward crowding.
 *  - What is not text (a control character, bytes that are not UTF-8), a word that is too long or holds more than letters, digits and
 *    a few marks, and what passes [MAX_TOKENS] parts, is `{x}` too.
 */

/** The parts of a key that are data. A word is anything else. */
internal enum class PartKind(val placeholder: String) {
    ID("{id}"), UUID("{uuid}"), EMAIL("{email}"), HASH("{hash}"), DATE("{date}"),

    /** What a word is where too few keys share it. */
    WORD("{x}"),
    OTHER("{x}")
}

internal const val MIN_SHARED_KEYS = 20

/** What stands for a key that is not text; [deriveKeyPatterns] turns it into `{x}`. */
internal const val KEY_NOT_TEXT = "\u0000"

private const val MAX_KEY_CHARS = 512
private const val MAX_TOKENS = 16
private const val MAX_LITERAL = 32
private const val MAX_PATTERN = 400
private const val MAX_SEPARATOR = 4
private const val MIN_HEX_HASH = 16
private const val MIN_RANDOM_HASH = 20
private const val MIN_RANDOM_SEPARATORS = 2
private const val MIN_GLUED_DIGITS = 4
private const val OTHER = "{x}"
private const val LAST_ASCII = 128
private const val HARD = ":/|"
private const val SOFT = ".-_"
private const val BRACES = "{}"
private const val LITERAL_MARKS = "+=~!$%&*()<>?,;'\"#^"

private val DATE = Regex(
    """\d{4}-\d{2}-\d{2}(?:[T ]\d{2}:\d{2}(?::\d{2}(?:\.\d{1,9})?)?(?:Z|[+-]\d{2}(?::?\d{2})?)?)?|\d{8}T\d{6}(?:\.\d{1,9})?Z?""",
)
private val UUID = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
private val GLUED = Regex("""(\p{L}+)(\d+)""")

internal class KeyPart(val separator: String, val kind: PartKind, val text: String)

internal class KeyParts(val parts: List<KeyPart>, val trailing: String)

private fun isDelimiter(c: Char) = c in HARD || c in SOFT || c in BRACES

private fun isHardDelimiter(c: Char) = c in HARD || c in BRACES

/** The tokens of [key], or one that stands for all of it where it is no text. */
internal fun partsOf(key: String): KeyParts {
    val tokens = KeyTokens(key)
    val parts = ArrayList<KeyPart>()
    while (true) parts += tokens.next() ?: break
    return KeyParts(parts, tokens.trailing)
}

/** The tokens of one key, one at a time, so that a long list of keys does not hold all of its tokens at once. */
internal class KeyTokens(key: String) {
    private val notText = key.any { it.isISOControl() }
    private val overlong = key.length > MAX_KEY_CHARS
    private val text = key.take(MAX_KEY_CHARS)
    private var pending: KeyPart? = null
    private var at = 0
    private var count = 0
    private var finished = false

    /** The separators after the last token; known once [next] has returned null. */
    var trailing = ""
        private set

    fun next(): KeyPart? {
        val queued = pending
        return when {
            finished -> null
            queued != null -> queued.also { pending = null; count++ }
            notText -> stop(KeyPart("", PartKind.OTHER, ""))
            else -> scan()
        }
    }

    /** The separators, and the token after them. */
    private fun scan(): KeyPart? {
        var separator = ""
        while (at < text.length) {
            val c = text[at]
            when {
                c in BRACES -> at++
                c in HARD || c in SOFT -> {
                    if (separator.length < MAX_SEPARATOR) separator += c
                    at++
                }
                count >= MAX_TOKENS -> return stop(KeyPart(separator.intern(), PartKind.OTHER, ""))
                else -> return token(separator.intern())
            }
        }
        if (overlong) return stop(KeyPart(separator.intern(), PartKind.OTHER, ""))
        finished = true
        trailing = separator
        return null
    }

    private fun token(separator: String): KeyPart {
        val token = partAt(text, at, separator)
        at = token.end
        pending = token.second
        count++
        return token.first
    }

    private fun stop(last: KeyPart): KeyPart {
        finished = true
        return last
    }
}

/** One token: where it ends, and its part, or two where a word has a long number at its end. */
private class Token(val end: Int, val first: KeyPart, val second: KeyPart? = null)

/**
 * Reads the token that starts at [start]. Only a word keeps its text: what a number, an address or a hash was is never needed
 * again, and a list of keys holds one part of each at a time.
 */
private fun partAt(text: String, start: Int, separator: String): Token {
    wholeAt(text, start, DATE)?.let { return Token(start + it.length, KeyPart(separator, PartKind.DATE, "")) }
    wholeAt(text, start, UUID)?.let { return Token(start + it.length, KeyPart(separator, PartKind.UUID, "")) }
    // Up to the next hard separator: what an e-mail address or a long hash may hold of the soft ones is inside it.
    var segmentEnd = start
    while (segmentEnd < text.length && !isHardDelimiter(text[segmentEnd])) segmentEnd++
    val whole = when {
        text.indexOf('@', start).let { it in start until segmentEnd } -> PartKind.EMAIL
        looksRandom(text.substring(start, segmentEnd)) -> PartKind.HASH
        else -> null
    }
    if (whole != null) return Token(segmentEnd, KeyPart(separator, whole, ""))
    var end = start
    while (end < text.length && !isDelimiter(text[end])) end++
    return wordParts(separator, text.substring(start, end)).let { Token(end, it.first(), it.getOrNull(1)) }
}

/** A word is a number, a hash or a word, and a word with a long number at its end is a word and a number. */
private fun wordParts(separator: String, word: String): List<KeyPart> {
    val glued = GLUED.matchEntire(word)
    return when {
        word.all { it in '0'..'9' } -> listOf(KeyPart(separator, PartKind.ID, ""))
        isHex(word) -> listOf(KeyPart(separator, PartKind.HASH, ""))
        // `user12345` is a word and a number, not one word that nobody shares.
        glued != null && glued.groupValues[2].length >= MIN_GLUED_DIGITS ->
            listOf(KeyPart(separator, PartKind.WORD, glued.groupValues[1]), KeyPart("", PartKind.ID, ""))
        else -> listOf(KeyPart(separator, PartKind.WORD, word))
    }
}

/** Where a match of [pattern] that starts at [start] ends, when it is a whole part (the key goes on with a delimiter or ends). */
private fun wholeAt(text: String, start: Int, pattern: Regex): String? {
    val match = pattern.matchAt(text, start) ?: return null
    val end = start + match.value.length
    return if (end == text.length || isDelimiter(text[end])) match.value else null
}

private fun isHex(word: String) = word.length >= MIN_HEX_HASH && word.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/**
 * A long run of letters and digits that looks drawn at random: a base64 token, a session id. Words of a language and names with
 * several underscores do not look like it, and neither does text with a space or a letter of another script.
 */
private fun looksRandom(segment: String): Boolean {
    if (segment.length < MIN_RANDOM_HASH || segment.all { it in '0'..'9' }) return false
    if (isHex(segment)) return true
    if (!segment.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "+=_-" }) return false
    val separators = segment.count { it == '_' || it == '-' }
    return separators <= MIN_RANDOM_SEPARATORS && segment.any { it in 'a'..'z' } && segment.any { it in 'A'..'Z' } &&
        segment.any { it in '0'..'9' }
}

private fun String.isLiteralWord(): Boolean = isNotEmpty() && length <= MAX_LITERAL &&
    codePoints().allMatch { Character.isLetterOrDigit(it) || (it < LAST_ASCII && it.toChar() in LITERAL_MARKS) }

/** At most this many words of a place are each shared by [MIN_SHARED_KEYS] keys before the place is no namespace but data. */
internal const val MAX_SLOT_WORDS = 32

/** The same for the first place of a key, where the namespaces of a shared Redis are: a 33rd of them must not collapse the other 32. */
internal const val MAX_ROOT_WORDS = 128

/** The tree of the prefixes that the patterns are made of may have this many nodes; past it a key is `{x}` and the scan a sample. */
internal const val MAX_PATTERN_NODES = 100_000

/** What [derivePatterns] found: the pattern of each key, and whether a key had to be `{x}` for want of room. */
internal class DerivedPatterns(val patterns: List<String>, val overflowed: Boolean)

/**
 * The pattern of each of [keys], in the same order. A word is kept as it is where at least [minShared] keys have it in that place after
 * the same pattern so far, and the place has no more than [maxSlotWords] such words ([MAX_ROOT_WORDS] at the first place); it is `{x}`
 * otherwise. [known] are the patterns the catalog has, and are for a scan that saw only a part of the keys: [knownScale] is how many
 * times the keys of the database the scan saw (the keys it has over the keys seen), and a word that is literal in a known pattern at
 * the same place is kept where its count times that reaches [minShared]; such a word counts toward the crowding of the place as well.
 * The keys are only read: nothing of them is kept past the call but what comes back.
 */
internal fun derivePatterns(
    keys: List<String>,
    minShared: Int = MIN_SHARED_KEYS,
    known: Set<String> = emptySet(),
    knownScale: Double = 1.0,
    maxSlotWords: Int = MAX_SLOT_WORDS,
    maxNodes: Int = MAX_PATTERN_NODES,
): DerivedPatterns {
    val levels = PatternLevels(keys, Limits(minShared, knownScale, maxSlotWords, maxNodes), known)
    while (levels.step()) continue
    return levels.result()
}

internal fun deriveKeyPatterns(
    keys: List<String>,
    minShared: Int = MIN_SHARED_KEYS,
    known: Set<String> = emptySet(),
    knownScale: Double = 1.0,
    maxSlotWords: Int = MAX_SLOT_WORDS,
): List<String> = derivePatterns(keys, minShared, known, knownScale, maxSlotWords).patterns

private class Limits(val minShared: Int, val knownScale: Double, val maxSlotWords: Int, val maxNodes: Int)

/** A word in a place: the pattern so far and the separator before it. */
private data class WordAt(val place: Long, val word: String)

/** A list of ints that does not box them. */
private class IntList {
    private var items = IntArray(INITIAL)
    var size = 0
        private set

    operator fun get(index: Int) = items[index]

    fun add(value: Int): Int {
        if (size == items.size) items = items.copyOf(size * 2)
        items[size] = value
        return size++
    }

    private companion object {
        const val INITIAL = 64
    }
}

/** Pieces of a pattern (a separator and a word or a placeholder), each with a number. */
private class Pieces {
    private val ids = HashMap<String, Int>()
    private val texts = ArrayList<String>()

    fun id(piece: String): Int = ids.getOrPut(piece) { texts.add(piece).let { texts.size - 1 } }

    fun find(piece: String): Int = ids[piece] ?: -1

    fun text(id: Int) = texts[id]
}

/** The known patterns, as the pieces that the tree is made of: a node is where a pattern had got to. */
private class KnownTrie(known: Set<String>, private val pieces: Pieces) {
    private val children = HashMap<Long, Int>()
    private var nodes = 1

    init {
        for (pattern in known) {
            var node = 0
            for (piece in piecesOf(pattern)) {
                if (nodes >= MAX_PATTERN_NODES) break
                node = children.getOrPut(edge(node, pieces.id(piece))) { nodes++ }
            }
        }
    }

    /** Where [pieceId] leads from [node], or -1. */
    fun child(node: Int, pieceId: Int): Int = if (node < 0 || pieceId < 0) -1 else children[edge(node, pieceId)] ?: -1

    val isEmpty get() = children.isEmpty()
}

private fun edge(parent: Int, piece: Int) = (parent.toLong() shl Int.SIZE_BITS) or piece.toLong()

/** What a pattern is made of: each separator with the word or placeholder after it, as [PatternLevels] writes them. */
private fun piecesOf(pattern: String): List<String> {
    val pieces = ArrayList<String>()
    var at = 0
    while (at < pattern.length) {
        val start = at
        while (at < pattern.length && (pattern[at] in HARD || pattern[at] in SOFT)) at++
        val end = tokenEnd(pattern, at)
        if (end == start) break
        pieces += pattern.substring(start, end)
        at = end
    }
    return pieces
}

/** Where the word or placeholder that starts at [at] ends. */
private fun tokenEnd(pattern: String, at: Int): Int = when {
    at >= pattern.length -> at
    pattern[at] == '{' -> pattern.indexOf('}', at).let { if (it < 0) pattern.length else it + 1 }
    else -> (at until pattern.length).firstOrNull { isDelimiter(pattern[it]) || pattern[it] == '{' } ?: pattern.length
}

/**
 * The patterns being built, a part of every key at a time. A pattern so far is a node of a tree of prefixes, which keeps for a node
 * its parent and its piece and not its text: how many keys there are is no measure of how many shapes, and a visitor who picks the
 * names of keys must not be able to fill the heap.
 */
private class PatternLevels(private val keys: List<String>, private val limits: Limits, known: Set<String>) {
    private val cursors = Array(keys.size) { KeyTokens(keys[it]) }
    private val node = IntArray(keys.size)
    private val active = BooleanArray(keys.size) { true }
    private val hadPart = BooleanArray(keys.size)
    private val cut = BooleanArray(keys.size)
    private val pieces = Pieces()
    private val separators = Pieces()
    private val trie = KnownTrie(known, pieces)
    private val parent = IntList()
    private val piece = IntList()
    private val length = IntList()
    private val knownAt = IntList()
    private val children = HashMap<Long, Int>()
    private var overflowed = false

    init {
        add(-1, -1, 0, if (trie.isEmpty) -1 else 0)
        add(0, pieces.id(OTHER), OTHER.length, -1)
    }

    private fun add(parentNode: Int, pieceId: Int, total: Int, knownNode: Int) {
        parent.add(parentNode)
        piece.add(pieceId)
        length.add(total)
        knownAt.add(knownNode)
    }

    /** The node of [pieceId] after [from], or the one for `{x}` for the key that finds no room for a new one. */
    private fun child(from: Int, pieceId: Int): Int {
        children[edge(from, pieceId)]?.let { return it }
        if (parent.size >= limits.maxNodes) return OVERFLOW
        add(from, pieceId, length[from] + pieces.text(pieceId).length, trie.child(knownAt[from], pieceId))
        return (parent.size - 1).also { children[edge(from, pieceId)] = it }
    }

    /** Reads the next part of every key that has one and extends its pattern; false when no key had one. */
    fun step(): Boolean {
        val parts = arrayOfNulls<KeyPart>(keys.size)
        // Per place (the pattern so far and the separator) and word, the keys that have it: one map, not one for each place.
        val shared = HashMap<WordAt, Int>()
        var any = false
        for (index in keys.indices) {
            if (!active[index]) continue
            val part = cursors[index].next()
            if (part == null) {
                active[index] = false
                continue
            }
            any = true
            hadPart[index] = true
            parts[index] = part
            if (part.kind == PartKind.WORD && part.text.isLiteralWord()) {
                shared.merge(WordAt(place(index, part), part.text), 1, Int::plus)
            }
        }
        if (!any) return false
        val crowded = crowdedPlaces(shared)
        for (index in keys.indices) {
            val part = parts[index] ?: continue
            val place = place(index, part)
            val kept = part.kind == PartKind.WORD && part.text.isLiteralWord() && place !in crowded &&
                qualifies(place, part.text, shared.getValue(WordAt(place, part.text)))
            extend(index, part.separator + if (kept) part.text else part.kind.placeholder)
        }
        return true
    }

    private fun crowdedPlaces(shared: Map<WordAt, Int>): Set<Long> {
        val qualifying = HashMap<Long, Int>()
        for ((at, count) in shared) if (qualifies(at.place, at.word, count)) qualifying.merge(at.place, 1, Int::plus)
        return qualifying.filter { (place, words) -> words > roomOf(place) }.keys
    }

    private fun extend(index: Int, text: String) {
        val here = node[index]
        if (length[here] + text.length > MAX_PATTERN) {
            node[index] = child(here, pieces.id(OTHER))
            active[index] = false
            cut[index] = true
        } else {
            node[index] = child(here, pieces.id(text))
        }
        if (node[index] == OVERFLOW && here != OVERFLOW) {
            overflowed = true
            active[index] = false
            cut[index] = true
        }
    }

    private fun place(index: Int, part: KeyPart): Long = edge(node[index], separators.id(part.separator))

    private fun nodeOf(place: Long) = (place ushr Int.SIZE_BITS).toInt()

    /** The first place is where the namespaces are, and may have more of them than a place below it. */
    private fun roomOf(place: Long) = if (nodeOf(place) == 0) MAX_ROOT_WORDS else limits.maxSlotWords

    /** A word that enough keys have, or that the catalog has as literal there and that a part of the keys seen stands for enough of. */
    private fun qualifies(place: Long, word: String, count: Int): Boolean {
        if (count >= limits.minShared) return true
        val at = knownAt[nodeOf(place)]
        if (at < 0 || count * limits.knownScale < limits.minShared) return false
        return trie.child(at, pieces.find(separators.text(place.toInt()) + word)) >= 0
    }

    private fun text(from: Int): String {
        val parts = ArrayList<String>()
        var at = from
        while (at > 0) {
            parts += pieces.text(piece[at])
            at = parent[at]
        }
        return parts.asReversed().joinToString("")
    }

    fun result(): DerivedPatterns {
        val texts = HashMap<Int, String>()
        val patterns = keys.indices.map { index ->
            val base = texts.getOrPut(node[index]) { text(node[index]) }
            val trailing = cursors[index].trailing
            when {
                // Nothing but separators is no name of anything.
                !hadPart[index] -> OTHER
                cut[index] || trailing.isEmpty() || base.length + trailing.length > MAX_PATTERN -> base
                else -> base + trailing
            }
        }
        return DerivedPatterns(patterns, overflowed)
    }

    private companion object {
        const val OVERFLOW = 1
    }
}

/**
 * What a field of a hash or the key of a JSON document is called in the catalog, generalised as a key is: a name that is data
 * (a number, a uuid, an e-mail address, a date, a hash) is its placeholder, and so is one that is no plain word. `null` for
 * a name that has nothing to keep.
 */
internal fun generalisedFieldName(name: String): String {
    if (name.isEmpty()) return OTHER
    val key = partsOf(name)
    val built = StringBuilder()
    for (part in key.parts) {
        built.append(part.separator)
        built.append(if (part.kind == PartKind.WORD && part.text.isLiteralWord()) part.text else part.kind.placeholder)
    }
    if (built.isEmpty() || built.length > MAX_LITERAL * 2) return OTHER
    return built.append(key.trailing).toString()
}

/**
 * The columns of a key pattern, from the field names of some of its keys ([sampled]: one list of names per sampled key). A name stays
 * only when at least [minKeys] of them have it (the rule of the names of keys: what fewer keys share may be data, and a field can be as
 * much data as a key), so with fewer sampled keys than that a pattern has no columns. Names are generalised first, and are in the order
 * of how many keys have them, then of their first appearance. At most [limit].
 */
internal fun sharedFieldNames(
    sampled: List<List<String>>,
    limit: Int = MAX_FIELDS_PER_PATTERN,
    minKeys: Int = MIN_SHARED_KEYS,
): List<String> {
    if (sampled.size < minKeys) return emptyList()
    val counts = LinkedHashMap<String, Int>()
    for (names in sampled) names.mapTo(LinkedHashSet(), ::generalisedFieldName).forEach { counts.merge(it, 1, Int::plus) }
    return counts.entries.filter { it.value >= minKeys }.sortedByDescending { it.value }.take(limit).map { it.key }
}

internal const val MAX_FIELDS_PER_PATTERN = 200
