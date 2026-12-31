package ch.nokillswit.auth.sso

/** The most issuers anything is remembered of. One is in use; a changed issuer is one more. */
internal const val MAX_SSO_PROVIDERS = 4

/**
 * What is kept of each issuer (its discovery document, its key set), an entry to an issuer, so that nothing fetched from one ever
 * answers for another. At most [MAX_SSO_PROVIDERS]: a further issuer drops the least recently used entry, so that the issuer in use
 * stays while others are tried. [create] makes an empty entry and must not wait on anything: it runs under the lock of the map.
 */
internal class SsoProviders<T : Any>(private val create: (issuer: String) -> T) {
    // In the order of use (each read moves its entry to the end), so the first key is the least recently used one.
    private val byIssuer = LinkedHashMap<String, T>(MAX_SSO_PROVIDERS, 0.75f, true)

    val size: Int get() = synchronized(byIssuer) { byIssuer.size }

    /** The entry of [issuer], made now where there is none. */
    fun of(issuer: String): T = synchronized(byIssuer) {
        byIssuer[issuer] ?: create(issuer).also { made ->
            if (byIssuer.size >= MAX_SSO_PROVIDERS) byIssuer.remove(byIssuer.keys.first())
            byIssuer[issuer] = made
        }
    }

    /** Drops the entry of [issuer], so that the next question of it makes an empty one. */
    fun forget(issuer: String) {
        synchronized(byIssuer) { byIssuer.remove(issuer) }
    }

    /** The entry of [issuer] where there is one; asking makes none and so drops none. */
    fun find(issuer: String): T? = synchronized(byIssuer) { byIssuer[issuer] }
}
