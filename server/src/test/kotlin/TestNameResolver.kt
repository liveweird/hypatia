package ch.nokillswit

import java.net.InetAddress
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolverProvider
import java.util.stream.Stream

/**
 * Host names that a test connects to and that no machine resolves: they all mean this machine. Found by the JDK through
 * `META-INF/services/java.net.spi.InetAddressResolverProvider` for every test of the process, and only for these names; every other
 * name, and every address, is looked up as it would be without it. A hosts file (`jdk.net.hosts.file`) would replace the lookup of
 * every other name too, and `localhost.` is not known to every resolver, so a test cannot depend on either.
 */
class TestNameResolver : InetAddressResolverProvider() {
    override fun get(configuration: Configuration): InetAddressResolver {
        val builtin = configuration.builtinResolver()
        return object : InetAddressResolver {
            override fun lookupByName(host: String, policy: InetAddressResolver.LookupPolicy): Stream<InetAddress> =
                when (host) {
                    in NAMES -> Stream.of(InetAddress.getByAddress(host, LOOPBACK))
                    FIRST_ADDRESS_CLOSED -> Stream.of(NOBODY, LOOPBACK).map { InetAddress.getByAddress(host, it) }
                    else -> builtin.lookupByName(host, policy)
                }

            override fun lookupByAddress(addr: ByteArray): String = builtin.lookupByAddress(addr)
        }
    }

    override fun name(): String = "hypatia-test-names"

    companion object {
        private val LOOPBACK = byteArrayOf(127, 0, 0, 1)

        /** `::1`, where a stub that listens on 127.0.0.1 is not. */
        private val NOBODY = ByteArray(16).also { it[15] = 1 }

        /** Names with an underscore, the one with a trailing dot, and one a certificate can name by its common name alone. */
        const val UNDERSCORE = "my_db"
        const val UNDERSCORE_DOMAIN = "my_db.internal"
        const val UNDERSCORE_SUB = "my_db.db.internal"
        const val TRAILING_DOT = "localhost."
        const val PLAIN = "plain-db.internal"

        /** Two addresses, and nothing listens at the first. */
        const val FIRST_ADDRESS_CLOSED = "two-addresses.internal"
        val NAMES = setOf(UNDERSCORE, UNDERSCORE_DOMAIN, UNDERSCORE_SUB, TRAILING_DOT, PLAIN, "MY_DB")
    }
}
