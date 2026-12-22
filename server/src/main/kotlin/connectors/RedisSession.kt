package ch.nokillswit.connectors

import ch.nokillswit.catalog.TlsMode
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * One connection to a Redis, signed in. It speaks the few commands that Hypatia needs (`RedisConnector` lists them) and no other; the
 * socket counts what the server sends ([MeteredSocket]) and stops at [hardSeconds], whatever the server does.
 */
internal class RedisSession private constructor(
    private val socket: java.net.Socket,
    private val hardDeadline: Long,
) : AutoCloseable {
    private val reader = RespReader(BufferedInputStream(socket.getInputStream(), BUFFER)) {
        if (System.nanoTime() - hardDeadline > 0) throw SocketTimeoutException("The server took too long")
    }
    private val output = BufferedOutputStream(socket.getOutputStream(), BUFFER)

    /** One command and its reply. Nothing of [args] (the password of an AUTH) is ever in a message. */
    fun call(limits: RespLimits, vararg args: String): Resp = pipeline(listOf(args.map { it.toByteArray() }), limits).single()

    /** All of [commands] are sent in groups, and every reply is read, so that neither side waits for the other with a full buffer. */
    fun pipeline(commands: List<List<ByteArray>>, limits: RespLimits): List<Resp> {
        val replies = ArrayList<Resp>(commands.size)
        for (group in commands.chunked(GROUP)) {
            for (command in group) output.write(encodeCommand(command))
            output.flush()
            repeat(group.size) { replies += reader.read(limits) }
        }
        return replies
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
            // Closing is all that is left to do, and it is done.
        }
    }

    companion object {
        private const val BUFFER = 16 * 1024
        private const val GROUP = 128
        private const val CONNECT_SECONDS = 10
        private const val SOCKET_SECONDS = 15
        private const val HANDSHAKE_SECONDS = 20L
        private const val MAX_ADDRESSES = 4
        private const val MILLIS = 1_000
        private const val NANOS = 1_000_000_000L

        /**
         * Connects, makes the connection secure as [target] says, and signs in. The password is as plain as AUTH makes it, and only a
         * server whose certificate was checked, or that an administrator allowed for, is given it: it is refused before anything goes out.
         * A connection that has none sends nothing secret, whichever server it is, and so is never held back for it.
         *
         * @throws IOException for what the network, TLS or the server does; [ConnectorException] for what is refused
         */
        fun open(target: ConnectionTarget, maxBytes: Long, hardSeconds: Long): RedisSession {
            if (target.hasPassword && !target.mayHandOverPassword) throw ConnectorException(ConnectionProblem.PASSWORD_WITHHELD)
            val deadline = System.nanoTime() + hardSeconds * NANOS
            // Resolved once: the addresses that were judged are the ones that are connected to, whatever DNS says a moment later.
            var resolved: Array<InetAddress> = emptyArray()
            requireConnectableHost(target.host) { host -> InetAddress.getAllByName(host).also { resolved = it } }
            val socket = connected(resolved, target.port, maxBytes)
            val session = try {
                RedisSession(secured(socket, target), deadline)
            } catch (e: IOException) {
                socket.close()
                throw e
            }
            try {
                session.signIn(target)
            } catch (e: IOException) {
                session.close()
                throw e
            } catch (e: ConnectorException) {
                session.close()
                throw e
            }
            return session
        }

        /** The first of [addresses] that answers, each given [CONNECT_SECONDS], and at most [MAX_ADDRESSES] of them. */
        private fun connected(addresses: Array<InetAddress>, port: Int, maxBytes: Long): MeteredSocket {
            var failure: IOException? = null
            for (address in addresses.take(MAX_ADDRESSES)) {
                val socket = MeteredSocket(maxBytes)
                try {
                    socket.connect(InetSocketAddress(address, port), CONNECT_SECONDS * MILLIS)
                    socket.soTimeout = SOCKET_SECONDS * MILLIS
                    socket.tcpNoDelay = true
                    return socket
                } catch (e: IOException) {
                    socket.close()
                    failure?.let(e::addSuppressed)
                    failure = e
                }
            }
            throw failure ?: IOException("The host has no address")
        }

        private fun secured(socket: MeteredSocket, target: ConnectionTarget): Socket {
            val factory = when (target.tls) {
                TlsMode.DISABLED -> return socket
                TlsMode.REQUIRED ->
                    SSLContext.getInstance("TLS").apply { init(null, arrayOf(UncheckedCertificates()), SecureRandom()) }.socketFactory
                // The host name is asked for during the handshake, and so a certificate for another one never gets as far as AUTH.
                TlsMode.VERIFIED -> ServerTrust(target.trustedCertificates).socketFactory()
            }
            val tls = factory.createSocket(socket, target.host, target.port, true) as SSLSocket
            tls.soTimeout = SOCKET_SECONDS * MILLIS
            withDeadline(tls, HANDSHAKE_SECONDS) { tls.startHandshake() }
            return tls
        }

        /** [block] with [seconds] to finish in: a server that answers a byte at a time does not hold a handshake open for ever. */
        private fun withDeadline(socket: Socket, seconds: Long, block: () -> Unit) {
            var late = false
            val watchdog = Thread.ofVirtual().unstarted {
                try {
                    Thread.sleep(seconds * MILLIS)
                    late = true
                    socket.close()
                } catch (_: InterruptedException) {
                    // It finished in time.
                }
            }
            watchdog.start()
            try {
                block()
            } catch (e: IOException) {
                if (late) throw SocketTimeoutException("The handshake took too long").apply { addSuppressed(e) }
                throw e
            } finally {
                watchdog.interrupt()
            }
        }
    }

    private fun signIn(target: ConnectionTarget) {
        if (!target.hasPassword) return signInWithoutPassword(target)
        val reply = if (target.username == DEFAULT_USER) {
            call(SMALL, "AUTH", target.password)
        } else {
            call(SMALL, "AUTH", target.username, target.password)
        }
        reply.expectSignedIn()
    }

    /**
     * A sign-in that was answered with a plain `ERR` is told apart by one `PING`, which holds nothing secret: a server with no
     * password, and a Redis before 6 that has no users, takes it (`PONG`), and one that wants a password does not (`NOAUTH`). Redis 5
     * answers a wrong password with the same `ERR` (`invalid password`), which is why the word of the error alone cannot say.
     */
    private fun Resp.expectSignedIn() {
        if (this is RespText && text == "OK") return
        if (this !is RespFailure || code != "ERR") throw (this as? RespFailure)?.refusal() ?: notRedis()
        when (val probe = call(SMALL, "PING")) {
            is RespText -> if (probe.text == "PONG") throw ConnectorException(ConnectionProblem.PASSWORD_NOT_SET) else notRedis()
            is RespFailure -> throw when (probe.code) {
                "NOAUTH" -> ConnectorException(ConnectionProblem.AUTHENTICATION_FAILED)
                "NOPERM" -> ConnectorException(ConnectionProblem.PASSWORD_NOT_SET)
                else -> probe.refusal()
            }
            else -> notRedis()
        }
    }

    /**
     * A server with no password is asked for none. The default user is signed in already, and what is sent is `PING`, which is a Redis
     * saying `PONG` and a server that wants a password saying `NOAUTH` (every version, `redis-server --requirepass` or an ACL that gives
     * `default` one): that is [ConnectionProblem.PASSWORD_REQUIRED], the one thing that is neither a wrong password nor a missing grant.
     * `NOPERM` is a `default` that may not `PING`, and is judged by the command that is needed. Any other user has to be signed in, and
     * an ACL user that has `nopass` takes every password, the empty one included: `AUTH user ""`, which holds nothing secret. A user
     * that has a password, one that is not there and one that is off all answer `WRONGPASS`, which cannot be told apart.
     */
    private fun signInWithoutPassword(target: ConnectionTarget) {
        if (target.username != DEFAULT_USER) return call(SMALL, "AUTH", target.username, "").expectSignedIn()
        when (val reply = call(SMALL, "PING")) {
            is RespText -> if (reply.text != "PONG") notRedis()
            is RespFailure -> when (reply.code) {
                "NOAUTH" -> throw ConnectorException(ConnectionProblem.PASSWORD_REQUIRED)
                "NOPERM" -> Unit
                else -> throw reply.refusal()
            }
            else -> notRedis()
        }
    }
}

/** A Redis without ACL users signs in as this one, and `AUTH password` is the same as `AUTH default password`. */
private const val DEFAULT_USER = "default"

/** What is read in reply to a command that answers with a word or a number. */
internal val SMALL = RespLimits(maxBulk = 256, maxItems = 4)

/** `OK`, or the failure that a refusal comes to. Nothing the server writes after the code is kept. */
internal fun Resp.expectOk() {
    if (this is RespText && text == "OK") return
    throw (this as? RespFailure)?.refusal() ?: notRedis()
}

/** The failure that [this] reply is. */
internal fun RespFailure.refusal(): ConnectorException = when (code) {
    "WRONGPASS", "NOAUTH" -> ConnectorException(ConnectionProblem.AUTHENTICATION_FAILED)
    "NOPERM" -> ConnectorException(ConnectionProblem.PERMISSION_DENIED, "The account may not send a command that Hypatia needs")
    "LOADING", "BUSY", "MASTERDOWN" -> ConnectorException(ConnectionProblem.FAILED, "The server is not ready to answer")
    else -> ConnectorException(ConnectionProblem.FAILED, "The server refused a command")
}

internal fun notRedis(): Nothing = throw ConnectorException(ConnectionProblem.FAILED, "The server did not answer like Redis")
