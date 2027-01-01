package ch.nokillswit

/**
 * A port of this machine that refuses at once: below 1024, so no ordinary program gets it, and no service uses it. One that was
 * free a moment ago may be somebody's by the time a test connects, and one that is held without listening times out on macOS.
 */
internal const val CLOSED_PORT = 1
