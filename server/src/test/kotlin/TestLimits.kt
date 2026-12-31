package ch.nokillswit

import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.runTestApplication
import io.ktor.test.dispatcher.runTestWithRealTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How much longer than on GitHub a test may take on a person's computer, which runs other things too (`.claude/docs/testing.md`
 * "Time limits"). It stretches the limits that only end a test that hangs, never one that a test asserts.
 */
private val PATIENCE = if (System.getenv("CI") == "true") 1 else 3

/** The limit of a whole test. */
private val TEST_LIMIT: Duration = 60.seconds * PATIENCE

/** How long a test waits for something that is about to happen: reached only when it does not. */
internal val EVENT_LIMIT: Duration = 20.seconds * PATIENCE

/** Ktor's `testApplication` with the limit of this suite: its own is one minute and cannot be set. */
fun testApplication(block: suspend ApplicationTestBuilder.() -> Unit) =
    runTestWithRealTime(timeout = TEST_LIMIT) { runTestApplication(block = block) }
