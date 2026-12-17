package ch.nokillswit.catalog

import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.HexFormat

/**
 * What a stored connection password is sealed with: the associated data of its ciphertext (`infra/crypto/FieldCipher.kt`), so that it
 * opens only with the protection it was stored with. Whoever can write Hypatia's own database, and has no key, can change any setting of
 * a row, and each one would send the password somewhere it was never meant to go: another engine sends it with every request, another
 * place is another server, less TLS or the permission lets an impostor read it, other certificates let another server vouch.
 *
 * The seal is eight lines: `v2`, the engine, the host, the port, the user name, the TLS mode, `1` where the password may go to a
 * server that is not verified and `0` where it may not, and the SHA-256 (lower case hex) of the trusted certificates exactly as they
 * are stored (text of many lines, hashed), nothing for none. No other part can hold a line break, so no two different settings
 * have the same seal; one that does is refused, never cut or escaped. Every part is made the same way on every machine: text is
 * UTF-8 by way of an encoder that refuses what it cannot encode (a lone surrogate would become a `?`, and two different texts the
 * same bytes), numbers are digits, the names of the enumerations are as written in the code, and nothing depends on a locale or a
 * default charset.
 *
 * The form before this (`host\nport\nusername`, no version) is not read by anything: a password stored in it is entered again.
 */
internal object PasswordSeal {
    private const val VERSION = "v2"
    private const val SEPARATOR = '\n'

    /** @throws SealRefused when a part holds the separator or text that cannot be encoded. */
    fun of(
        engine: DatabaseEngine,
        host: String,
        port: Int,
        username: String,
        tls: TlsMode,
        passwordToUnverifiedServer: Boolean,
        trustedCertificates: String?,
    ): String = listOf(
        VERSION,
        engine.name,
        part(host),
        port.toString(),
        part(username),
        tls.name,
        if (passwordToUnverifiedServer) "1" else "0",
        trustedCertificates?.let { fingerprint(utf8(it)) }.orEmpty(),
    ).joinToString(SEPARATOR.toString())

    /** A part that stands on a line of its own. */
    private fun part(text: String): String {
        if (SEPARATOR in text) throw SealRefused()
        utf8(text)
        return text
    }

    private fun utf8(text: String): ByteArray = try {
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
        ByteArray(encoded.remaining()).also(encoded::get)
    } catch (_: CharacterCodingException) {
        throw SealRefused()
    }

    private fun fingerprint(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

/** A setting that cannot be part of a seal: it holds a line break, or text that is not text. Says nothing of which, or of what. */
internal class SealRefused : IllegalArgumentException("The connection cannot be sealed with the password")
