package ch.nokillswit

import ch.nokillswit.connectors.MAX_RULE
import ch.nokillswit.connectors.PlannedRule
import ch.nokillswit.connectors.RULE_CHARACTERS_AT_ONCE
import ch.nokillswit.connectors.RULE_ROWS_AT_ONCE
import ch.nokillswit.connectors.ruleBatches
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How the rules of views are divided among the statements that ask for them: the short ones many to one, the long ones a few. */
class PostgresRuleBatchPlanTest {
    private fun rules(vararg lengths: Int) = lengths.mapIndexed { index, length -> PlannedRule(index + 1L, length) }

    private fun characters(batches: List<List<Long>>, rules: List<PlannedRule>) =
        batches.map { batch -> batch.sumOf { oid -> rules.first { it.oid == oid }.length.toLong() } }

    @Test
    fun `no view is no statement`() = assertEquals(emptyList(), ruleBatches(emptyList()))

    @Test
    fun `short rules go in one batch up to its rows`() {
        val rules = rules(*IntArray(RULE_ROWS_AT_ONCE * 2 + 1) { 2_000 })

        assertEquals(listOf(RULE_ROWS_AT_ONCE, RULE_ROWS_AT_ONCE, 1), ruleBatches(rules).map { it.size })
    }

    @Test
    fun `the longest rules come three at a time, as many as the characters allow`() {
        val rules = rules(*IntArray(7) { MAX_RULE })

        assertEquals(listOf(3, 3, 1), ruleBatches(rules).map { it.size })
    }

    @Test
    fun `many short rules and a few long ones are few batches`() {
        val rules = rules(*IntArray(1_500) { 2_000 }, MAX_RULE, 900_000, MAX_RULE, 900_000, MAX_RULE)
        val batches = ruleBatches(rules)

        assertEquals(1_500 / RULE_ROWS_AT_ONCE + 2, batches.size)
        assertEquals(setOf(1_501L, 1_502L, 1_503L, 1_504L, 1_505L), batches.drop(3).flatten().toSet())
        assertTrue(characters(batches, rules).all { it <= RULE_CHARACTERS_AT_ONCE }, "${characters(batches, rules)}")
    }

    @Test
    fun `the batches are in the order of the oids, whatever order the rules were listed in and however long they are`() {
        val rules = listOf(
            PlannedRule(30, MAX_RULE), PlannedRule(10, 5), PlannedRule(20, MAX_RULE), PlannedRule(40, 7), PlannedRule(50, MAX_RULE),
        )
        val batches = ruleBatches(rules)

        assertEquals(listOf(10L, 20L, 30L, 40L, 50L), batches.flatten())
        // 10 + 20 + 30 are 2,000,005 characters and 40 is 7 more: all of them fit, and 50 does not.
        assertEquals(listOf(listOf(10L, 20L, 30L, 40L), listOf(50L)), batches)
    }

    @Test
    fun `every rule is in exactly one batch, and none holds more than it may`() {
        val lengths = IntArray(1_000) { (it * 7_919) % (MAX_RULE + 1) }
        val rules = rules(*lengths)
        val batches = ruleBatches(rules)

        assertEquals(rules.map { it.oid }.sorted(), batches.flatten().sorted())
        assertTrue(batches.all { it.size <= RULE_ROWS_AT_ONCE })
        assertTrue(characters(batches, rules).all { it <= RULE_CHARACTERS_AT_ONCE })
    }
}
