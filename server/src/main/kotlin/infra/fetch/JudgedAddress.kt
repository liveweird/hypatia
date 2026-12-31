package ch.nokillswit.infra.fetch

import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.requireConnectableHost
import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/*
 * The address rule of the calls to a server that an administrator names, Toadie and the single sign-on issuer
 * (`.claude/docs/security.md` "Operator-configured outbound HTTP"): private and loopback addresses pass, those that
 * `requireConnectableHost` refuses do not. It comes in two halves, since the client asks its resolver about names only: [judgedDns]
 * judges what a name resolves to, [callableHostProblem] a host that is written as an address. Nothing here quotes a value.
 */

/**
 * A last label that makes a host read as a number, to Java, the resolver or a browser: digits, or `0x` and hex digits. No name of
 * a host ends in one.
 */
private val NUMERIC_LABEL = Regex("""\d+|0[xX][0-9A-Fa-f]*""")

/** The one spelling of an IPv4 address that is taken: four decimal numbers without leading zeros. */
private const val OCTET = """(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)"""
private val DOTTED_QUAD = Regex("""($OCTET\.){3}$OCTET""")

/** A host that the address rule refuses. It names nothing; [OperatorHttp] makes it [OperatorHttpFailure.HOST_NOT_ALLOWED]. */
internal class RefusedHostException : UnknownHostException("The host is refused")

/**
 * What is wrong with calling [address], as words that follow the name of what holds it, or null: one that the client cannot parse,
 * or whose host [callableHostProblem] refuses.
 */
internal fun callableAddressProblem(address: String): String? {
    val url = address.toHttpUrlOrNull() ?: return "must be an address that can be called"
    return callableHostProblem(url)
}

/**
 * What is wrong with the host of [url] where it is written as an address: a number written another way than [DOTTED_QUAD]
 * (`2852039166` is `169.254.169.254` to Java, which the client would call without asking the resolver that judges), or an address
 * that is refused. A name is not looked up here: [judgedDns] judges what it resolves to. An IPv6 address is known by its colons,
 * which no name has, and an IPv4-mapped one has already become the IPv4 address it means.
 */
internal fun callableHostProblem(url: HttpUrl): String? {
    val host = url.host
    if (':' !in host) {
        if (!NUMERIC_LABEL.matches(host.removeSuffix(".").substringAfterLast('.'))) return null
        if (!DOTTED_QUAD.matches(host)) return "must write an IP address as four decimal numbers from 0 to 255"
    }
    return try {
        requireConnectableHost(host)
        null
    } catch (_: ConnectorException) {
        "must not be a link-local, unspecified, multicast or cloud metadata address"
    }
}

/**
 * Resolves a host for the client and judges what it resolved, so that the addresses connected to are the addresses judged: a name
 * that answers differently the second time gains nothing. A literal address is never looked up here; whoever calls judges it
 * ([callableHostProblem]). A name that does not resolve is the failure of [lookup] itself, not a refusal.
 */
internal fun judgedDns(lookup: (String) -> Array<InetAddress>): Dns = Dns { hostname ->
    val resolved = lookup(hostname)
    try {
        requireConnectableHost(hostname) { resolved }
    } catch (_: ConnectorException) {
        throw RefusedHostException()
    }
    resolved.toList()
}
