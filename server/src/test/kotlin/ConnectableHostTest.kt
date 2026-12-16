package ch.nokillswit

import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.isHostSyntax
import ch.nokillswit.connectors.requireConnectableHost
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Where a connection may lead (`connectors/SchemaConnector.kt`). Literals only: nothing here asks a name server. */
class ConnectableHostTest {
    @Test
    fun `private and loopback addresses are where databases live`() {
        for (host in listOf("127.0.0.1", "10.1.2.3", "192.168.0.4", "100.64.0.1", "8.8.8.8", "::1", "fd12:3456::1", "64:ff9b::10.0.0.1")) {
            requireConnectableHost(host)
        }
    }

    @Test
    fun `no database lives at a link-local, unspecified, multicast or metadata address, in any spelling`() {
        for (host in listOf(
            "169.254.169.254", "::ffff:169.254.169.254", "64:ff9b::169.254.169.254", "64:ff9b::a9fe:a9fe", "fe80::1",
            "0.0.0.0", "::", "224.0.0.1", "ff02::1",
            "fd00:ec2::254", "fd00:ec2:0:0::23", "fd20:ce::254", "100.100.100.200", "168.63.129.16",
        )) {
            assertEquals(ConnectionProblem.UNREACHABLE, assertFailsWith<ConnectorException>(host) { requireConnectableHost(host) }.problem)
        }
    }

    @Test
    fun `one refused address among those of a name is enough, wherever it stands`() {
        fun resolvingTo(vararg addresses: String): (String) -> Array<InetAddress> =
            { _ -> Array(addresses.size) { InetAddress.getByName(addresses[it]) } }

        requireConnectableHost("db.example.test", resolvingTo("10.1.2.3", "fd12:3456::1"))
        for (addresses in listOf(arrayOf("169.254.169.254", "10.1.2.3"), arrayOf("10.1.2.3", "fd12:3456::1", "169.254.169.254"))) {
            val refusal = assertFailsWith<ConnectorException> { requireConnectableHost("db.example.test", resolvingTo(*addresses)) }
            assertEquals(ConnectionProblem.UNREACHABLE, refusal.problem)
        }
    }

    @Test
    fun `a host is a name or an address and nothing that means more in a URL`() {
        for (host in listOf("db", "db.example.test", "db_1.internal", "xn--bcher-kva.example", "10.0.0.1", "::1", "fd12::1")) {
            assertTrue(isHostSyntax(host), host)
        }
        for (host in listOf(
            "", " ", "db/other", "db?ssl=false", "db,other", "db:5432", "user@db", "db#x", "-db", "db other", "[::1]", "::1%eth0", "db\n",
            "jdbc:postgresql://db", ":::",
        )) {
            assertFalse(isHostSyntax(host), host)
        }
    }
}
