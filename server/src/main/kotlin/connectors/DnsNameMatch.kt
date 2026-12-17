package ch.nokillswit.connectors

import java.security.cert.CertificateParsingException
import java.util.Locale

/**
 * Whether a certificate is for [host], by its DNS alternative names alone, for a host name the JDK cannot judge at all: it has an
 * underscore (which [isHostSyntax] allows and the JDK's matcher for HTTPS calls illegal) or a trailing dot. [ServerTrust] asks only after
 * the JDK has proven the path and only for such a name; every other name is the JDK's to match.
 *
 * Strict where it can be: never the common name; names compared without regard to case; a name is the host, or a `*` that is the whole
 * leftmost label and stands for exactly one label, with at least two labels after it (`*.db.internal` is for `a.db.internal`, never
 * for `a.b.db.internal`, `db.internal` or `a.internal`, and `*.internal` is for nobody). A wildcard that is only part of a label, or
 * is not the leftmost one, matches nothing. A host with a character other than a letter, a digit, `-`, `_` or `.` (a NUL, a control
 * character, a space, anything that is not ASCII), an empty label, a label over 63 characters or a name over 253 is nobody's. Anything
 * that goes wrong reading the names is a refusal. [alternativeNames] is the `subjectAlternativeNames` of the certificate, as it gives
 * them: pairs of a type (2 is a DNS name) and the name.
 */
@Suppress("TooGenericExceptionCaught") // The JDK throws a plain RuntimeException for names it cannot parse: whatever it is, a refusal.
internal fun dnsNamesMatch(host: String, alternativeNames: () -> Collection<List<*>>?): Boolean {
    val wanted = host.removeSuffix(".").takeIf(::isPlainName)?.lowercase(Locale.ROOT) ?: return false
    val names = try {
        alternativeNames()
    } catch (_: CertificateParsingException) {
        return false
    } catch (_: RuntimeException) {
        return false
    }
    return names.orEmpty().any { entry ->
        val name = (entry.getOrNull(1) as? String)?.takeIf { entry.getOrNull(0) == DNS_NAME }
        name != null && matches(wanted, name.lowercase(Locale.ROOT))
    }
}

private fun matches(wanted: String, name: String): Boolean {
    if (name == wanted) return true
    val rest = name.removePrefix("*.").takeIf { name.startsWith("*.") } ?: return false
    // Two labels at least behind the star, so that `*.internal` or `*.com` is for nobody.
    return '.' in rest && isPlainName(rest) &&
        wanted.substringBefore('.').isNotEmpty() && wanted.substringAfter('.', "") == rest
}

/** Letters, digits, `-`, `_` and `.` only, in labels of 1 to 63 characters that do not start or end with `-`. */
private fun isPlainName(name: String): Boolean =
    name.isNotEmpty() && name.length <= MAX_NAME && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_." } &&
        name.split('.').all { it.length in 1..MAX_LABEL && !it.startsWith('-') && !it.endsWith('-') }

private const val DNS_NAME = 2
private const val MAX_NAME = 253
private const val MAX_LABEL = 63
