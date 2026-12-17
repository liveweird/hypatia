package ch.nokillswit

import ch.nokillswit.connectors.CertificatesProblem
import ch.nokillswit.connectors.CertificatesRefused
import ch.nokillswit.connectors.MAX_CERTIFICATE_TEXT
import ch.nokillswit.connectors.isAuthority
import ch.nokillswit.connectors.isSelfSigned
import ch.nokillswit.connectors.names
import ch.nokillswit.connectors.readCertificates
import ch.nokillswit.connectors.sha256
import ch.nokillswit.connectors.writeCertificates
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.tls.HeldCertificate

/** What a person may paste as the certificates of a connection, and what none of it may do. Hostile text first. */
class CertificateTextTest {
    private fun pem(held: HeldCertificate) = held.certificatePem()

    private fun refusal(text: String) = assertFailsWith<CertificatesRefused> { readCertificates(text) }

    private fun block(label: String, body: String) = "-----BEGIN $label-----\n$body\n-----END $label-----\n"

    private fun base64(bytes: ByteArray) = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(bytes)

    // ---- hostile ----

    @Test
    fun `a private key is refused in every form, and nothing of it is in the refusal`() {
        val held = TestCertificates.server("a.internal")
        val keys = listOf(
            held.privateKeyPkcs8Pem(),
            HeldCertificate.Builder().rsa2048().build().privateKeyPkcs1Pem(),
            block("EC PRIVATE KEY", base64(ByteArray(40) { 7 })),
            block("ENCRYPTED PRIVATE KEY", base64(ByteArray(40) { 9 })),
            block("OPENSSH PRIVATE KEY", base64(ByteArray(40) { 3 })),
            // Behind a good certificate, and without its end.
            pem(held) + held.privateKeyPkcs8Pem(),
            held.privateKeyPkcs8Pem().substringBefore("-----END"),
        )
        for (key in keys) {
            val failure = refusal(key)
            assertEquals(CertificatesProblem.PRIVATE_KEY, failure.problem)
            val lines = key.lines().filterNot { it.startsWith("-----") }.filter { it.length > 20 }
            assertTrue(lines.none { it in failure.message.orEmpty() }, "the refusal echoes the key")
            assertEquals("trustedCertificates holds a private key: it was not stored, remove it", failure.message)
        }
    }

    @Test
    fun `a block of another kind is refused, a request or a list of revoked ones included`() {
        for (label in listOf("CERTIFICATE REQUEST", "X509 CRL", "PUBLIC KEY", "TRUSTED CERTIFICATE", "PKCS7", "CERTIFICATE ")) {
            assertEquals(CertificatesProblem.NOT_CERTIFICATES, refusal(block(label, base64(ByteArray(30)))).problem, label)
        }
        // One good one does not make it pass.
        val good = pem(TestCertificates.server("a.internal"))
        assertEquals(CertificatesProblem.NOT_CERTIFICATES, refusal(good + block("PUBLIC KEY", "AAAA")).problem)
    }

    @Test
    fun `a path, a URL and the words a driver opens things with are not certificates`() {
        val words = listOf(
            "/etc/ssl/cert.pem", "file:///etc/passwd", "https://example.com/ca.pem", "classpath:cacerts", "env:CERTIFICATE",
            "sys:user.home",
            "C:\\certs\\ca.pem", "../../../etc/passwd", "BEGIN CERTIFICATE", "-----BEGIN CERTIFICATE", "CERTIFICATE-----",
        )
        for (word in words) {
            val failure = runCatching { readCertificates(word) }.exceptionOrNull()
            assertTrue(failure is CertificatesRefused, "taken for something: $word")
            assertTrue(word !in failure.message.orEmpty(), "the refusal echoes the text")
        }
        assertEquals(CertificatesProblem.NONE, refusal("file:///etc/passwd").problem)
    }

    @Test
    fun `text that is too long, and more certificates than a connection takes, are refused`() {
        val one = pem(TestCertificates.server("a.internal"))
        assertEquals(CertificatesProblem.TOO_LONG, refusal("x".repeat(32_769)).problem)
        assertEquals(CertificatesProblem.TOO_LONG, refusal(" ".repeat(32_769)).problem)
        // At the limit, and still a certificate: the limit is of text.
        assertEquals(1, readCertificates(one + " ".repeat(32_768 - one.length)).size)
        val nine = List(9) { pem(TestCertificates.server("n$it.internal")) }.joinToString("")
        assertEquals(CertificatesProblem.TOO_MANY, refusal(nine).problem)
        assertEquals(8, readCertificates(nine.substringBeforeLast("-----BEGIN")).size)
    }

    @Test
    fun `a certificate over 8 KiB is refused`() {
        val big = TestCertificates.server(*Array(400) { "host-number-$it.internal" })
        assertTrue(big.certificate.encoded.size > 8 * 1024, "the fixture is not big enough: ${big.certificate.encoded.size}")
        assertEquals(CertificatesProblem.UNREADABLE, refusal(pem(big)).problem)
    }

    @Test
    fun `a block that is open, empty or not exactly one certificate is refused`() {
        val held = TestCertificates.server("a.internal")
        val der = held.certificate.encoded
        val good = pem(held)
        val cases = mapOf(
            "open" to good.substringBefore("-----END"),
            "empty" to block("CERTIFICATE", ""),
            "base64 garbage" to block("CERTIFICATE", "!!!! not base64 ????"),
            "base64 with characters of the URL alphabet" to block("CERTIFICATE", base64(der) + "-_"),
            "bytes after the certificate" to block("CERTIFICATE", base64(der + byteArrayOf(1, 2, 3))),
            "DER that is no certificate" to block("CERTIFICATE", base64(ByteArray(100) { it.toByte() })),
            "a truncated certificate" to block("CERTIFICATE", base64(der.copyOf(der.size - 10))),
            "a header line" to good.replaceFirst("-----BEGIN CERTIFICATE-----\n", "-----BEGIN CERTIFICATE-----\nProc-Type: 4,ENCRYPTED\n"),
            "a block begun inside a block" to "-----BEGIN CERTIFICATE-----\n${good.trim()}\n-----END CERTIFICATE-----\n",
        )
        for ((name, text) in cases) {
            val failure = runCatching { readCertificates(text) }
            assertTrue(failure.exceptionOrNull() is CertificatesRefused, "taken: $name")
        }
    }

    // ---- what is accepted ----

    @Test
    fun `blank text is none, and text around the blocks is ignored, as the output of openssl is`() {
        assertEquals(emptyList(), readCertificates(""))
        assertEquals(emptyList(), readCertificates(" \n\t "))
        val a = TestCertificates.server("a.internal")
        val b = TestCertificates.authority("b")
        val showcerts = """
            CONNECTED(00000003)
            depth=1 CN = b
            ---
            Certificate chain
             0 s:CN = a.internal
               i:CN = b
            -----BEGIN CERTIFICATE-----
            ${pem(a).lines().drop(1).dropLast(2).joinToString("\n")}
            -----END CERTIFICATE-----
             1 s:CN = b
            ${pem(b)}
            Server certificate
            ---
        """.trimIndent()
        assertEquals(listOf(a.certificate, b.certificate), readCertificates(showcerts))
    }

    @Test
    fun `line breaks of either kind and the width of the lines do not matter, and a duplicate counts once`() {
        val held = TestCertificates.server("a.internal")
        val crlf = pem(held).replace("\n", "\r\n")
        val oneLine = block("CERTIFICATE", Base64.getEncoder().encodeToString(held.certificate.encoded))
        assertEquals(listOf(held.certificate), readCertificates(crlf))
        assertEquals(listOf(held.certificate), readCertificates(oneLine))
        assertEquals(listOf(held.certificate), readCertificates(crlf + oneLine + pem(held)))
        // Duplicates do not count towards the eight.
        val eight = List(8) { TestCertificates.server("n$it.internal") }
        assertEquals(8, readCertificates(pem(eight[0]) + eight.joinToString("") { pem(it) }).size)
    }

    @Test
    fun `what is written is one canonical text, and reading it and writing it again changes nothing`() {
        val certificates = listOf(TestCertificates.server("a.internal"), TestCertificates.authority("b")).map { it.certificate }
        val written = writeCertificates(certificates)!!
        assertEquals(certificates, readCertificates(written))
        assertEquals(written, writeCertificates(readCertificates(written)))
        assertTrue(written.lines().all { it.length <= 64 }, "a line is longer than 64 characters")
        assertTrue(written.startsWith("-----BEGIN CERTIFICATE-----\n") && written.endsWith("-----END CERTIFICATE-----\n"))
        // Another dress of the same certificates comes out as the same text.
        assertEquals(written, writeCertificates(readCertificates(written.replace("\n", "\r\n"))))
        assertNull(writeCertificates(emptyList()))
    }

    @Test
    fun `a certificate that the JDK's parser trips over is refused like any other that is none`() {
        // Its key has no bytes at all: ArrayIndexOutOfBoundsException, and not a CertificateException.
        val keyless = "MIHkMIGXoAMCAQICAhAEMAUGAytlcDAQMQ4wDAYDVQQDDAVmeiBlZDAeFw0yNjEyMTYwMjIxMjJaFw0yNzAxMTYwMjIxMjJaMBAxDjAMBgNVBA" +
            "MMBSBlZDBkMCowBQYDK2VwAwEAbHAaUKx6dN6eLs1U0X9onrgZLfL91r+ArUzLLfV1HPOjFTATMBEGA1UdEQQKMAiCBmIudGVzdDAFBgMrZXAD" +
            "QQCl6sfQTn2ob5RmuKld4nrtnuOwjMkk0kV4sFUhoaDz162MT2vckPsspozw1UeWuZfKkHeWOYxAX5u7a6t3qR4C"
        assertEquals(CertificatesProblem.UNREADABLE, refusal(block("CERTIFICATE", keyless)).problem)
    }

    @Test
    fun `a certificate older than version 3 cannot say that it is no authority, so it is one`() {
        // Made with `openssl x509 -req`, without extensions; its key was thrown away.
        val text = "MIIBCjCBswIJAMPwLgXtaR2RMAkGByqGSM49BAEwDjEMMAoGA1UEAwwDb2xkMCAXDTI2MTIxNzAyMzg1OVoYDzIxMjYxMTIzMDIzODU5WjAOMQ" +
            "wwCgYDVQQDDANvbGQwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAARCaBymlGLWjgxli2b4ALjfKugjRLJEumwHW9ulRclBlpYdtmHVe2NMjb2V" +
            "wYrXu4NI+T5OOOh/hCd2D4O3LMqgMAkGByqGSM49BAEDRwAwRAIgKa4CZt9jd4r/wHcUKEB9FqxKqyZ5KyrxfrRVG6QJGQoCIFsxEMPndHvfz+" +
            "gEiv6ZOMLstDeUdlodO8O8EOvUzr0q"
        val old = readCertificates(block("CERTIFICATE", text)).single()
        assertEquals(1, old.version)
        assertTrue(old.isAuthority())
    }

    @Test
    fun `text of many beginnings is judged in one pass`() {
        val beginnings = "-----BEGIN PRIVATE KE".repeat(MAX_CERTIFICATE_TEXT / 21)
        val started = System.nanoTime()
        repeat(200) { refusal(beginnings) }
        // Some milliseconds in all; with every beginning read on to the end of the text it was a minute.
        assertTrue(System.nanoTime() - started < 5_000_000_000L, "judging the text took too long")
    }

    @Test
    fun `names that cannot be read are no names, whatever the JDK throws about them`() {
        val odd = WeakSignatureCertificates.selfSignedWithUnparseableAddress().certificate
        assertEquals(emptyList(), odd.names())
        // The rest of what is told does not read them, and holds.
        assertTrue(odd.sha256().matches(Regex("[0-9a-f]{64}")))
        odd.isSelfSigned()
        odd.isAuthority()
        assertEquals(listOf(odd), readCertificates(writeCertificates(listOf(odd))!!))
    }

    private fun withNames(index: Int, names: Int) = HeldCertificate.Builder().commonName("big$index")
        .apply { repeat(names) { addSubjectAlternativeName("host-$index-$it.some.long.internal.example.test") } }.build()

    private fun wrapped(held: HeldCertificate, width: Int, lineBreak: String = "\n") =
        block("CERTIFICATE", Base64.getMimeEncoder(width, "\n".toByteArray()).encodeToString(held.certificate.encoded))
            .replace("\n", lineBreak)

    /**
     * What is kept is the canonical text, 64 characters to a line, which is longer than the same certificates pasted in one line: what
     * was read has to be what can be read again, so text that would be too long once written is refused when it is read.
     */
    @Test
    fun `text that is read is text that can be written and read again`() {
        val common = (1..7).map { withNames(it, 60) }
        var refused = 0
        var kept = 0
        for (names in 20..400) {
            val held = common + withNames(8, names)
            val unwrapped = held.joinToString("") { block("CERTIFICATE", Base64.getEncoder().encodeToString(it.certificate.encoded)) }
            if (unwrapped.length > 32_768) break
            val canonical = writeCertificates(held.map { it.certificate })!!
            if (canonical.length > 32_768) {
                refused++
                val kept = "${unwrapped.length} pasted, ${canonical.length} kept"
                assertEquals(CertificatesProblem.TOO_LONG, refusal(unwrapped).problem, kept)
            } else {
                kept++
                val read = readCertificates(unwrapped)
                assertEquals(held.map { it.certificate }, read)
                assertEquals(read, readCertificates(writeCertificates(read)!!))
            }
        }
        assertTrue(refused > 0 && kept > 0, "the sizes never crossed the limit: refused $refused, kept $kept")
    }

    @Test
    fun `what is read is the same whatever the wrapping it came in, and writes as the same text`() {
        val held = listOf(withNames(1, 3), withNames(2, 40), TestCertificates.authority("c"))
        val expected = writeCertificates(held.map { it.certificate })!!
        for (width in listOf(4, 64, 76, 100, 1_000)) {
            for (lineBreak in listOf("\n", "\r\n")) {
                val text = held.joinToString("") { wrapped(it, width, lineBreak) }
                val read = readCertificates(text)
                assertEquals(held.map { it.certificate }, read, "width $width")
                assertEquals(expected, writeCertificates(read), "width $width")
                assertEquals(read, readCertificates(writeCertificates(read)!!))
            }
        }
    }

    @Test
    fun `a certificate tells its fingerprint, its names, whether it is an authority and whether it signed itself`() {
        val root = TestCertificates.authority("root")
        val leaf = TestCertificates.server("a.internal", "127.0.0.1", issuer = root)
        val selfSigned = TestCertificates.server("self.internal")
        assertTrue(leaf.certificate.sha256().matches(Regex("[0-9a-f]{64}")))
        assertEquals(leaf.certificate.sha256(), leaf.certificate.sha256())
        assertFalse(leaf.certificate.sha256() == root.certificate.sha256())
        assertEquals(listOf("a.internal", "127.0.0.1"), leaf.certificate.names())
        assertEquals(emptyList(), TestCertificates.server(subject = "no-names").certificate.names())
        assertEquals(50, TestCertificates.server(*Array(60) { "h$it.internal" }).certificate.names().size)
        assertTrue(root.certificate.isAuthority() && root.certificate.isSelfSigned())
        assertFalse(leaf.certificate.isAuthority() || leaf.certificate.isSelfSigned())
        assertTrue(selfSigned.certificate.isSelfSigned())
    }
}
