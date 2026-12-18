package ch.nokillswit

import ch.nokillswit.connectors.KEY_NOT_TEXT
import ch.nokillswit.connectors.MAX_ROOT_WORDS
import ch.nokillswit.connectors.MAX_SLOT_WORDS
import ch.nokillswit.connectors.MIN_SHARED_KEYS
import ch.nokillswit.connectors.deriveKeyPatterns
import ch.nokillswit.connectors.derivePatterns
import ch.nokillswit.connectors.generalisedFieldName
import ch.nokillswit.connectors.sharedFieldNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a Redis key becomes before anything of it is kept (`connectors/RedisKeyPatterns.kt`): a pattern, never a name. */
class RedisKeyPatternsTest {
    private fun patternOf(key: String, among: List<String> = emptyList()): String = deriveKeyPatterns(listOf(key) + among).first()

    /** [count] keys that all have [word] in the first place and a different number in the second. */
    private fun family(word: String, count: Int, rest: String = ""): List<String> = (1..count).map { "$word:$it$rest" }

    @Test
    fun `numbers, uuids, e-mail addresses, hashes and dates are placeholders however many keys have them`() {
        val cases = mapOf(
            "user:42" to "{x}:{id}",
            "user:550e8400-e29b-41d4-a716-446655440000" to "{x}:{uuid}",
            "user:jan.kowalski@example.com" to "{x}:{email}",
            "user:jan@host" to "{x}:{email}",
            "user:9f86d081884c7d659a2feaa0c55ad015" to "{x}:{hash}",
            "user:9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08" to "{x}:{hash}",
            "user:q3J7ZkP0mXw9TnV2bYhL8aCd" to "{x}:{hash}",
            "log:2024-01-02" to "{x}:{date}",
            "log:2024-01-02T10:11:12Z" to "{x}:{date}",
            "log:2024-01-02T10:11:12.345+01:00" to "{x}:{date}",
            "log:20240102T101112Z" to "{x}:{date}",
            "user:12345678901234567890" to "{x}:{id}",
        )
        for ((key, expected) in cases) assertEquals(expected, patternOf(key), key)
        // However many share the part: it is data all the same.
        val shared = family("user", MIN_SHARED_KEYS * 5, ":profile")
        assertEquals(setOf("user:{id}:profile"), deriveKeyPatterns(shared).toSet())
    }

    @Test
    fun `a word is kept only where at least twenty keys share it after the same pattern`() {
        val keys = family("cart", MIN_SHARED_KEYS) + family("rare", MIN_SHARED_KEYS - 1)
        val patterns = deriveKeyPatterns(keys)
        assertEquals(setOf("cart:{id}", "{x}:{id}"), patterns.toSet())
        assertEquals(MIN_SHARED_KEYS, patterns.count { it == "cart:{id}" })
        assertEquals(MIN_SHARED_KEYS - 1, patterns.count { it == "{x}:{id}" })
    }

    @Test
    fun `a word under a prefix is counted with that prefix and not alone`() {
        val keys = family("a", MIN_SHARED_KEYS, ":x") + family("b", MIN_SHARED_KEYS - 1, ":x") + family("c", 1, ":x")
        // `x` is under the numbers, which are `{id}` in all of them, and `a` is shared by its own, while `b` and `c` are not.
        val patterns = deriveKeyPatterns(keys)
        assertEquals(MIN_SHARED_KEYS, patterns.count { it == "a:{id}:x" })
        assertEquals(MIN_SHARED_KEYS, patterns.count { it == "{x}:{id}:x" })
        // The twenty keys of `{x}` are the nineteen of `b` and the one of `c`: they share `x` after the same pattern.
    }

    @Test
    fun `no key of fewer than twenty is kept in any part`() {
        for (count in 1 until MIN_SHARED_KEYS) {
            val patterns = deriveKeyPatterns((1..count).map { "secret-name:$it" })
            assertTrue(patterns.none { "secret" in it }, "$count keys: $patterns")
        }
        assertEquals(listOf("{x}"), deriveKeyPatterns(listOf("jan")))
    }

    @Test
    fun `the limit can be given and is the number of keys that share the word`() {
        val keys = family("cart", 3)
        assertEquals(setOf("cart:{id}"), deriveKeyPatterns(keys, minShared = 3).toSet())
        assertEquals(setOf("{x}:{id}"), deriveKeyPatterns(keys, minShared = 4).toSet())
    }

    @Test
    fun `cluster hash tags do not confuse the placeholders`() {
        val keys = (1..MIN_SHARED_KEYS).flatMap { listOf("user:{$it}:profile", "{user:$it}:profile", "{user}:$it") }
        assertEquals(setOf("user:{id}:profile", "user:{id}"), deriveKeyPatterns(keys).toSet())
        // A key cannot write a placeholder of its own.
        assertEquals("{x}", patternOf("{id}"))
        assertEquals("{x}:{x}", patternOf("{email}:{uuid}"))
        assertFalse(deriveKeyPatterns(listOf("a{b}c")).single().contains("b"))
    }

    @Test
    fun `parts joined by other separators are told apart`() {
        assertEquals("{x}/{x}/{id}", patternOf("jobs/queue/42"))
        assertEquals("{x}|{id}|{uuid}", patternOf("a|1|550e8400-e29b-41d4-a716-446655440000"))
        assertEquals("{x}-{id}", patternOf("order-12345"))
        assertEquals("{x}_{id}_{x}", patternOf("item_42_blue"))
        assertEquals("{x}.{x}", patternOf("jan.kowalski"))
        assertEquals("{x}:{id}.{x}-{id}/{hash}", patternOf("a:1.b-2/${"ab".repeat(16)}"))
    }

    @Test
    fun `a word with a long number at its end is a word and a number`() {
        val keys = (1..MIN_SHARED_KEYS).map { "user${1000 + it}:session" }
        assertEquals(setOf("user{id}:session"), deriveKeyPatterns(keys).toSet())
        // Short numbers are part of the word: v2, s3.
        assertEquals("{x}", patternOf("v2"))
    }

    @Test
    fun `unicode words are kept like others where they are shared`() {
        val keys = (1..MIN_SHARED_KEYS).map { "użytkownik:$it" } + (1 until MIN_SHARED_KEYS).map { "Ян$it:x" } + "😀:1"
        val patterns = deriveKeyPatterns(keys)
        assertEquals(MIN_SHARED_KEYS, patterns.count { it == "użytkownik:{id}" })
        assertTrue(patterns.none { "Ян" in it || "😀" in it }, "$patterns")
    }

    @Test
    fun `a name that is no text, or is too long or odd for a word, is a placeholder`() {
        assertEquals("{x}", patternOf(KEY_NOT_TEXT))
        assertEquals("{x}", patternOf("with\u0001control"))
        assertEquals("{x}", patternOf(""))
        assertEquals("{x}", patternOf(":::"))
        val odd = (1..MIN_SHARED_KEYS).map { "has space:$it" } + (1..MIN_SHARED_KEYS).map { "${"w".repeat(33)}:$it" }
        assertTrue(deriveKeyPatterns(odd).all { it == "{x}:{id}" })
    }

    @Test
    fun `a very long key gives a bounded pattern and keeps nothing of its end`() {
        val long = (1..200).joinToString(":") { "part$it" }
        val pattern = patternOf(long)
        assertTrue(pattern.length <= 400, "${pattern.length}")
        assertTrue(pattern.endsWith("{x}"), pattern)
        assertTrue("part" !in patternOf("x".repeat(100_000)))
        // Twenty keys share fourteen long words: all of them could be kept, and the pattern still stops at its limit.
        val words = (1..14).joinToString(":") { "w$it".padEnd(32, 'z') }
        val shared = deriveKeyPatterns((1..MIN_SHARED_KEYS).map { "$words:$it" })
        assertTrue(shared.all { it.length <= 400 && it.endsWith("{x}") && it.startsWith("w1zzz") }, shared.first())
    }

    @Test
    fun `separators in a run are cut`() {
        assertEquals("{x}::::{x}", patternOf("a" + ":".repeat(50) + "b"))
    }

    @Test
    fun `the patterns come back in the order of the keys, and do not depend on it`() {
        val keys = family("user", 30) + family("cart", MIN_SHARED_KEYS) + family("rare", 3) + listOf("a@b.c", "x:y:z")
        val patterns = deriveKeyPatterns(keys)
        assertEquals(keys.size, patterns.size)
        assertEquals(emptyList(), deriveKeyPatterns(emptyList()))
        val shuffled = keys.indices.shuffled(java.util.Random(7))
        val again = deriveKeyPatterns(shuffled.map { keys[it] })
        for ((position, original) in shuffled.withIndex()) assertEquals(patterns[original], again[position], keys[original])
    }

    /** Names of letters only, that no part rule turns into data: aaa, aab, ... */
    private fun names(count: Int) = (0 until count).map { i -> "${'a' + i / 676}${'a' + i / 26 % 26}${'a' + i % 26}" }

    @Test
    fun `a place where many names each have twenty keys is data, however many keys each has`() {
        val users = names(1_000).flatMap { name -> (1..25).map { "ratelimit:$name:$it" } }
        assertEquals(setOf("ratelimit:{x}:{id}"), deriveKeyPatterns(users).toSet())
        // The place is judged by what is under the same prefix: the namespace above it is still kept.
        val other = family("cart", 30)
        assertEquals(setOf("ratelimit:{x}:{id}", "cart:{id}"), deriveKeyPatterns(users + other).toSet())
    }

    @Test
    fun `a namespace of a few names stays literal, up to the number a place may have, and one more makes all of them data`() {
        fun under(count: Int) = names(count).flatMap { name -> family("svc:$name", MIN_SHARED_KEYS) }
        val few = deriveKeyPatterns(under(MAX_SLOT_WORDS))
        assertEquals(MAX_SLOT_WORDS, few.toSet().size)
        assertTrue(few.all { it.startsWith("svc:") && it.endsWith(":{id}") && !it.startsWith("svc:{x}") })
        // The cliff, as it is: the 33rd word of a place makes every word of it `{x}`.
        assertEquals(setOf("svc:{x}:{id}"), deriveKeyPatterns(under(MAX_SLOT_WORDS + 1)).toSet())
        // Names with fewer keys than that do not crowd a place: the one namespace there is stays.
        val noise = names(500).map { "svc:$it:1" }
        assertEquals(setOf("svc:cart:{id}", "svc:{x}:{id}"), deriveKeyPatterns(family("svc:cart", MIN_SHARED_KEYS) + noise).toSet())
    }

    @Test
    fun `the first place of a key may have more namespaces, so that a shared Redis keeps them up to the hundred and twenty-eighth`() {
        fun roots(count: Int) = names(count).flatMap { name -> family(name, MIN_SHARED_KEYS) }
        assertEquals(MAX_ROOT_WORDS, deriveKeyPatterns(roots(MAX_ROOT_WORDS)).toSet().size)
        assertTrue(deriveKeyPatterns(roots(MAX_ROOT_WORDS)).none { it.startsWith("{x}") })
        assertEquals(setOf("{x}:{id}"), deriveKeyPatterns(roots(MAX_ROOT_WORDS + 1)).toSet())
    }

    @Test
    fun `a word that the catalog has stays literal where its count scaled to the database reaches twenty`() {
        val seen = family("cart", 5) + family("rare", 5)
        assertEquals(setOf("{x}:{id}"), deriveKeyPatterns(seen).toSet())
        val known = setOf("cart:{id}")
        assertEquals(setOf("cart:{id}", "{x}:{id}"), deriveKeyPatterns(seen, known = known, knownScale = 10.0).toSet())
        // Five keys seen of a database of 19 are not twenty, and of 20 are.
        assertEquals(setOf("{x}:{id}"), deriveKeyPatterns(seen, known = known, knownScale = 3.9).toSet())
        assertEquals(setOf("cart:{id}", "{x}:{id}"), deriveKeyPatterns(seen, known = known, knownScale = 4.0).toSet())
        // Only the place it was literal in: `cart` below another prefix, or part of a longer word, is not it.
        assertEquals(setOf("{x}:{id}"), deriveKeyPatterns(family("car", 5), known = known, knownScale = 10.0).toSet())
        assertEquals(setOf("{x}:{x}:{id}"), deriveKeyPatterns(family("a:cart", 5), known = known, knownScale = 10.0).toSet())
        // A word that is known counts toward the crowding of its place, as a word with twenty keys does.
        val full = names(MAX_SLOT_WORDS).flatMap { family("svc:$it", MIN_SHARED_KEYS) }
        val crowded = full + family("svc:cart", 5)
        assertEquals(setOf("svc:{x}:{id}"), deriveKeyPatterns(crowded, known = setOf("svc:cart:{id}"), knownScale = 10.0).toSet())
        assertEquals(MAX_SLOT_WORDS + 1, deriveKeyPatterns(crowded).toSet().size, "unknown, the five keys of cart are one `{x}` pattern")
    }

    @Test
    fun `keys of more shapes than the tree may hold become data, and say so`() {
        val separators = ":/|.-_"
        fun shaped(i: Int) = (0 until 5).joinToString("") { part -> "1" + separators[i / pow6(part) % 6] } + "1"
        val keys = (0 until 1_296).map(::shaped)
        val roomy = derivePatterns(keys)
        assertEquals(false, roomy.overflowed)
        assertEquals(1_296, roomy.patterns.toSet().size)
        val cramped = derivePatterns(keys, maxNodes = 100)
        assertEquals(true, cramped.overflowed)
        assertTrue(cramped.patterns.count { it == "{x}" } > 1_000, "what finds no room is `{x}`")
        assertTrue(cramped.patterns.toSet().size < 200)
    }

    private fun pow6(exponent: Int) = generateSequence(1) { it * 6 }.drop(exponent).first()

    @Test
    fun `names of fields are generalised as the parts of a key are`() {
        assertEquals("email", generalisedFieldName("email"))
        assertEquals("first_name", generalisedFieldName("first_name"))
        assertEquals("{id}", generalisedFieldName("12345"))
        assertEquals("{email}", generalisedFieldName("jan@example.com"))
        assertEquals("{uuid}", generalisedFieldName("550e8400-e29b-41d4-a716-446655440000"))
        assertEquals("{date}", generalisedFieldName("2024-01-02"))
        assertEquals("item_{id}", generalisedFieldName("item_42"))
        assertEquals("{x}", generalisedFieldName("has space"))
        assertEquals("{x}", generalisedFieldName(KEY_NOT_TEXT))
        assertEquals("{x}", generalisedFieldName(""))
        assertEquals("{x}", generalisedFieldName("w".repeat(500)))
    }

    private fun sample(count: Int, vararg names: String) = List(count) { names.toList() }

    @Test
    fun `a field is kept only where at least twenty of the sampled keys have it`() {
        val same = listOf("name", "email", "age")
        assertEquals(emptyList(), sharedFieldNames(emptyList()))
        assertEquals(emptyList(), sharedFieldNames(sample(MIN_SHARED_KEYS - 1, *same.toTypedArray())), "fewer sampled keys than that: none")
        assertEquals(same, sharedFieldNames(sample(MIN_SHARED_KEYS, *same.toTypedArray())))
        // Twenty-five sampled: a field of twenty is kept, one of nineteen is not.
        val keys = List(25) { if (it < 20) listOf("id", "x") else listOf("id") } + emptyList()
        val kept = sharedFieldNames(keys.take(25).mapIndexed { i, names -> if (i < 19) names else names - "x" })
        assertEquals(listOf("id"), kept)
        assertEquals(listOf("id", "x"), sharedFieldNames(keys.take(25)))
    }

    @Test
    fun `a field of one person is not kept when only two teams have it`() {
        // `HSET team:alpha kowalski admin` and `team:beta`: the pattern has 2 keys, and 2 are fewer than 20.
        assertEquals(emptyList(), sharedFieldNames(listOf(listOf("kowalski"), listOf("kowalski"))))
    }

    @Test
    fun `fields that are data become one placeholder, and a name for each key is none`() {
        val keys = (1..25).map { listOf("jan$it@example.com", "name") }
        assertEquals(listOf("name", "{email}"), sharedFieldNames(keys).sorted())
        // Not shared: each key has its own, and none is kept.
        val own = (1..25).map { listOf("a${it}b") }
        assertEquals(emptyList(), sharedFieldNames(own))
    }

    @Test
    fun `at most the limit of fields is kept, the most shared first`() {
        val many = (1..300).map { "field$it" }
        assertEquals(10, sharedFieldNames(List(MIN_SHARED_KEYS) { many }, limit = 10).size)
        val ordered = sharedFieldNames(List(25) { if (it < 22) listOf("b", "a") else listOf("a") } + emptyList())
        assertEquals(listOf("a", "b"), ordered)
    }
}
