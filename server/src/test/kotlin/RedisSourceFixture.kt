package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.connectors.RedisSettings
import java.security.cert.X509Certificate
import java.time.Duration
import okhttp3.tls.HeldCertificate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName

/**
 * A real Redis 8 that somebody catalogs, in a container of its own, started by the first test that asks for it. Redis 8 has RedisJSON
 * in it. Every value in it is made up and says so (`secret`, an e-mail address of a Kowalski): [FORBIDDEN] are the words that must not
 * be found in anything that Hypatia keeps, a log or an answer.
 */
class RedisSource private constructor(private val withTls: Boolean, private val image: String = IMAGE, val password: String = PASSWORD) {
    private inner class Server : GenericContainer<Server>(DockerImageName.parse(image))

    /** Signed by an authority no JVM knows, for the name the tests connect to and for no other. */
    private val authority = HeldCertificate.Builder().certificateAuthority(0).build()
    private val certificate = HeldCertificate.Builder().signedBy(authority).addSubjectAlternativeName("localhost").build()

    val authorityPem: String get() = authority.certificatePem()
    val certificatePem: String get() = certificate.certificatePem()

    private val container: Server by lazy {
        val ready = Wait.forLogMessage(".*Ready to accept connections.*", 1).withStartupTimeout(Duration.ofMinutes(3))
        Server().withExposedPorts(PORT).waitingFor(ready)
            .apply {
                if (withTls) {
                    withCopyToContainer(Transferable.of(certificate.certificatePem(), READABLE), "/tls/server.pem")
                    withCopyToContainer(Transferable.of(certificate.privateKeyPkcs8Pem(), READABLE), "/tls/server.key")
                    // TLS on the port that is exposed, and the plain one for the test itself to fill the server through.
                    withCommand(
                        "redis-server", *requirepass(), "--port", INSIDE_PORT.toString(), "--tls-port", PORT.toString(),
                        "--tls-cert-file", "/tls/server.pem", "--tls-key-file", "/tls/server.key", "--tls-ca-cert-file", "/tls/server.pem",
                        "--tls-auth-clients", "no",
                    )
                } else {
                    withCommand("redis-server", *requirepass())
                }
                start()
                Runtime.getRuntime().addShutdownHook(Thread { stop() })
            }
    }

    /** A server without a password has no `requirepass` to give. */
    private fun requirepass(): Array<String> = if (password.isEmpty()) emptyArray() else arrayOf("--requirepass", password)

    val host: String get() = container.host

    private val inside: Int get() = if (withTls) INSIDE_PORT else PORT

    /** One command, as an administrator would type it into `redis-cli`; what it says. */
    fun cli(vararg command: String): String {
        val signIn = if (password.isEmpty()) emptyArray() else arrayOf("-a", password, "--no-auth-warning")
        val result = container.execInContainer("redis-cli", *signIn, "-p", inside.toString(), *command)
        check(result.exitCode == 0) { "redis-cli ${command.first()} failed: ${result.stderr}" }
        return result.stdout.trim()
    }

    /** A Lua script that makes keys, run in logical database [database]. */
    fun script(lua: String, database: Int = 0) {
        val out = cli("-n", database.toString(), "EVAL", lua, "0")
        check(!out.startsWith("(error)") && !out.startsWith("ERR")) { out }
    }

    /** An ACL user with exactly [rules], signing in with [READER_PASSWORD]. */
    fun user(name: String, rules: String) {
        check(cli("ACL", "SETUSER", name, "on", ">$READER_PASSWORD", *rules.split(" ").toTypedArray()) == "OK")
    }

    fun target(
        username: String = "default",
        password: String = this.password,
        tls: TlsMode = if (withTls) TlsMode.VERIFIED else TlsMode.DISABLED,
        schemas: List<String> = emptyList(),
        permitted: Boolean = true,
        scanMaxKeys: Int = RedisScan.DEFAULT_KEYS,
        scanMaxSeconds: Int = RedisScan.DEFAULT_SECONDS,
        host: String = this.host,
        trusted: List<X509Certificate> = emptyList(),
    ) = ConnectionTarget(
        host, container.getMappedPort(PORT), "0", username, password, tls, schemas, permitted, trusted,
        RedisSettings(scanMaxKeys, scanMaxSeconds),
    )

    private var filled = false

    /** What [FORBIDDEN] is about, in two logical databases, made once. The tests that read it do not change it. */
    @Synchronized
    fun shop(): RedisSource = apply {
        if (filled) return@apply
        script(SHOP)
        script(LOCKS, database = 1)
        filled = true
    }

    companion object {
        /** Redis 8.12 (`redis:8`), by its digest like nothing else is in a test that pulls an image: what the tests read is what it is. */
        const val IMAGE = "redis@sha256:e490f9a6ba3361161b216cfd6f2fc4126c6e41d63b4c3611fb36dd3f14757030"
        private const val PORT = 6379
        private const val INSIDE_PORT = 6380
        private const val READABLE = 0b110_100_100
        const val PASSWORD = "redis-root-in-a-test"
        const val READER_PASSWORD = "reader-secret; ok?&="

        /** What an account that Hypatia signs in as needs, and no more (`security.md`): `AUTH` is every account's. */
        const val READER_RULES = "~* resetchannels -@all +scan +type +pttl +hrandfield +json.objkeys +info +select"

        /** What nothing Hypatia keeps may hold: names of keys, and values. */
        val FORBIDDEN = listOf("kowalski", "secret", "launch", "audit-member", "bobx")

        val PLAIN = RedisSource(withTls = false)
        val TLS = RedisSource(withTls = true)

        /** A Redis with no password, in the image of the others: what an administrator on a private network has. */
        val OPEN = RedisSource(withTls = false, password = "")

        /** An older Redis, with a password or without, for what it answers to a sign-in; nothing is read from it. */
        fun of(image: String, password: String) = RedisSource(withTls = false, image = image, password = password)

        /** One of its own, for a test that changes what is in it. */
        fun own() = RedisSource(withTls = false)
    }
}

/** Hashes with fields that are data, sessions that expire, JSON, every other kind of key, a pattern of two kinds, and keys of one. */
private const val SHOP = """
for i = 1, 30 do
  redis.call('HSET', 'user:' .. i, 'name', 'Jan Kowalski', 'email', 'jan.kowalski' .. i .. '@example.com', 'age', '41',
             'login-jan.kowalski' .. i .. '@example.com', '1')
end
for i = 1, 25 do
  redis.call('SET', 'session:' .. string.format('%08x-%04x-4%03x-a%03x-%012x', i, i, i, i, i), 'secret-session-token-' .. i, 'PX', 3600000)
end
for i = 1, 22 do redis.call('RPUSH', 'cart:' .. i, 'item-secret-' .. i) end
for i = 1, 25 do
  redis.call('JSON.SET', 'order:' .. i, '$', '{"id":' .. i .. ',"customer":"jan.kowalski@example.com","total":10.5}')
end
for i = 1, 20 do redis.call('ZADD', 'audit:2024-01-' .. string.format('%02d', i), 1, 'secret-audit-member') end
for i = 1, 15 do redis.call('HSET', 'mixed:' .. i, 'a', '1') end
for i = 16, 22 do redis.call('SET', 'mixed:' .. i, 'secret-mixed-value') end
for i = 1, 25 do redis.call('HSET', 'byname:' .. i, 'bob' .. string.rep('x', i), 'v') end
redis.call('SET', 'jan.kowalski@example.com', 'secret-value')
redis.call('HSET', 'team:alpha', 'kowalski', 'admin')
redis.call('HSET', 'team:beta', 'kowalski', 'user')
redis.call('SET', 'secret-project-x:launch-code', '0000')
redis.call('XADD', 'stream:events', '*', 'payload', 'secret-stream-payload')
"""

private const val LOCKS = "for i = 1, 20 do redis.call('SET', 'lock:' .. i, 'secret-lock') end"
