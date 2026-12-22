package ch.nokillswit

/**
 * The server of one key at a time, for a runner that goes through its keys one by one (`MySqlVersionsTest`): [of] makes and prepares the
 * server of a key when it is first asked for and stops the one before. A server that could not be made or prepared is stopped, and its
 * key remembers why: every later ask fails at once with that cause, instead of starting the same server again and waiting for it again.
 */
class OneAtATime<K : Any, S : Any>(
    private val make: (K) -> S,
    private val prepare: (K, S) -> Unit,
    private val stop: (S) -> Unit,
) {
    private var current: Pair<K, S>? = null
    private val failed = HashMap<K, Exception>()

    @Synchronized
    fun of(key: K): S {
        failed[key]?.let { throw IllegalStateException("The server of $key did not come up, see the first test of it", it) }
        current?.takeIf { it.first == key }?.let { return it.second }
        release()
        var server: S? = null
        try {
            server = make(key)
            prepare(key, server)
        } catch (e: Exception) { // whatever the cause: it is what every test of this key is told
            server?.let { runCatching { stop(it) } }
            failed[key] = e
            throw e
        }
        current = key to server
        return server
    }

    /** Stops the server that is up, if there is one. */
    @Synchronized
    fun release() {
        current?.let { stop(it.second) }
        current = null
    }
}
