package ch.nokillswit.connectors

import org.postgresql.core.Oid
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.channels.SocketChannel
import java.util.function.BiFunction
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket

/**
 * How many messages a PostgreSQL server may send that nobody asked for, over one connection: notices, notifications, reports of a
 * changed parameter and errors. The driver keeps every one of them in memory (a notice as an exception with its stack, a notification
 * in a list, a parameter in a map, an error chained to the one before), and a server decides how many it sends: one takes six bytes,
 * so the byte limit that serves MySQL would not stop a million of them. An honest read sends a handful of parameters when it is signed
 * in to, and at most one error.
 */
internal const val MAX_UNASKED_MESSAGES = 1_000

/**
 * What they may add up to over a connection: a count and a size of one multiply (a thousand messages of 16 KiB are 16 MiB, and the
 * driver keeps more than the bytes), so the sum is bounded too. Honest ones are a few hundred bytes.
 */
internal const val MAX_UNASKED_BYTES = 1L shl 20

/** The largest message that is not a row. Honest ones are a few hundred bytes (the longest, an error, names what went wrong). */
internal const val MAX_MESSAGE_BYTES = 16L shl 10

/**
 * What the rows between one `ReadyForQuery` and the next may be: in bytes, in number (an honest fetch is the `FETCH_ROWS` 250 of
 * `PostgresConnector`) and in values of one row (the widest select of `PostgresConnector` has 15 columns; a value takes at least four
 * declared bytes and the driver keeps an object for it, so they are counted too: 65,535 empty values are 4 bytes each and some 20 of
 * heap each). The driver has a limit of its own (`maxResultBuffer`) and this takes its place on purpose: the driver's counts over the
 * connection and is never reset in the extended protocol, and where it trips it has read nothing of the row it refused, goes on from
 * the middle of it and leaves the guard and the driver disagreeing about where the next message starts. Only `Z` starts again: a `C`
 * or an `s` is not the end of a round trip, and a server that sent both would double what the driver holds before it handed anything
 * on.
 */
internal const val MAX_FETCH_BYTES = 16L shl 20
internal const val MAX_FETCH_ROWS = 5_000
internal const val MAX_ROW_COLUMNS = 32

/**
 * The largest single value of a row. The driver decodes each one with `new String(bytes, UTF_8)`, which on JDK 21 takes some six times
 * the bytes at once when the text is not Latin-1 (the bytes, an array of the decoded characters and the string itself): one value of
 * 32 MiB would need 190 MiB of a heap that has 256. An honest value is a comment (10,000 characters of four bytes at the most), an
 * expression or a view rule ([PostgresConnector]'s `MAX_RULE`, a million characters, four million bytes): this is a little more than that.
 */
internal const val MAX_VALUE_BYTES = 4L shl 20

/** The server sent what no PostgreSQL server sends, or in a form the driver would read differently from how it is counted here. */
internal class UnexpectedMessageException : IOException("Not a message of a PostgreSQL server")

/**
 * How many descriptions of columns (`T`), commands that completed (`C`) and closed statements or portals (`3`) a server may send
 * between one `ReadyForQuery` and the next. The driver keeps no limit of its own on them: each of the simple-protocol statements it
 * sends of itself (`BEGIN READ ONLY`, `SET application_name`) is answered by one `C` and its `Z`, and a server that answers with
 * `T` and `C` and never a `Z` makes the driver chain a result for every pair (6,468 pairs of 16 KiB were 90 MiB and a heap of
 * 256 gone in four seconds) and walk the chain on every one of them (400,000 `C` were 248 seconds of one thread). An honest exchange
 * of Hypatia's has one of each (`PostgresTypesTest` measures the most of every statement against a real PostgreSQL and pins it
 * under this); the room is for a description of a statement and of its portal, and a `BEGIN` sent in the same round trip.
 */
internal const val MAX_RESULTS_PER_EXCHANGE = 4

/**
 * How many messages of authentication (`R`) a server may send over one connection. The driver answers each request it is sent (a
 * server that repeats the request for an MD5 password got 1.2 million answers in 12 seconds) and nothing else limits them. An honest
 * sign-in has two of them with MD5 or a password, and four with SCRAM (the mechanisms, the server's first message, its final one, and
 * `AuthenticationOk`); the room is for what a later PostgreSQL adds to that. They are never counted again after a `Z`: signing in
 * happens once.
 */
internal const val MAX_AUTHENTICATION_MESSAGES = 8

/** A thread that reads a server's messages was interrupted: its import or test was cancelled, and it stops at the next read. */
internal class ReadInterruptedException : InterruptedIOException("Reading from the server was interrupted")

/**
 * The types of the columns that every select of Hypatia gets from a PostgreSQL server (`PostgresConnector`: `postgresSelects()`, the
 * version and what the driver itself asks), by the oid of the type: booleans, `name`, 2, 4 and 8 byte integers, `oid`, text, and the
 * array of text that lists the columns of a key. **The one place where it is written.** `PostgresTypesTest` runs every select against a
 * real PostgreSQL and fails when one returns a type that is not here (or a column in binary form), so that a new select, or a PostgreSQL
 * that answers otherwise, is a red test and not a refused import.
 *
 * Why it is a limit: the driver turns a type oid it has no name for (the few it has are in a table of its own, with the arrays of
 * them) into a question to the server, and keeps the name it is answered with, for ever, in the `TypeInfoCache` of the connection (and
 * in a cache of names for the whole JVM). A server that declares an oid of its own, or an array of anything, chooses what is kept.
 * With no oid but these, which the driver knows, there is no question and nothing is stored (`PostgresHostileTypeTest`).
 */
internal val ALLOWED_FIELD_TYPES: Set<Int> = setOf(Oid.BOOL, Oid.NAME, Oid.INT8, Oid.INT2, Oid.INT4, Oid.TEXT, Oid.OID, Oid.TEXT_ARRAY)

/**
 * A description of columns (`T`) that PostgreSQL never gives to Hypatia's reads. The reason is the whole of what is said: the bytes
 * of the description are the server's, and a type name or a column name in it is nothing to show or to log.
 */
internal class UnexpectedDescriptionException(val reason: Reason) : IOException(reason.detail) {
    enum class Reason(val detail: String) {
        BINARY_FORMAT("The server sends a column in binary form, which PostgreSQL does not for the reads of Hypatia"),
        UNKNOWN_TYPE("The server sends a column of a type that PostgreSQL does not for the reads of Hypatia"),
    }
}

/**
 * The server's side of the conversation as the driver reads it: messages of one type byte, four bytes of length (which count
 * themselves) and the rest. It sits on the stream of what is already decrypted, where there is nothing before the first message and
 * nothing but messages, lets every byte through unchanged and does two things.
 *
 * **It counts** the messages the driver keeps whatever they say (types `N`, `A`, `S` and `E`): the one past [limit], or past
 * [MAX_UNASKED_BYTES] together, is a [TooMuchReceivedException]. It carries nothing the server wrote, because a notice can quote the
 * data it was raised over. It also bounds what the driver keeps of the rest: a message that is not a row is at most
 * [MAX_MESSAGE_BYTES], and the rows between one `Z` and the next at most [MAX_FETCH_BYTES], [MAX_FETCH_ROWS] and [MAX_ROW_COLUMNS] each,
 * and one value [MAX_VALUE_BYTES].
 *
 * **It lets a description of columns by only if it is one that PostgreSQL gives** to Hypatia's own selects: every column in text form
 * and of a type of [ALLOWED_FIELD_TYPES], and no more of them than a row may have. Otherwise it is an [UnexpectedDescriptionException]
 * before the driver has built a field from it, because the driver would ask the server for the name of a type it does not know, and keep
 * the answer. Between one `Z` and the next it lets by at most [MAX_RESULTS_PER_EXCHANGE] of each of `T`, `C` and `3`, which the driver
 * does not limit, and over the whole connection at most [MAX_AUTHENTICATION_MESSAGES] `R`. It throws a
 * [ReadInterruptedException] at every read of a thread that was interrupted. Rows that the connector reads and passes over
 * before it counts them (of a table that is not in a wanted schema) are not counted over a whole import: that is bounded by its time.
 *
 * **It sees the messages as the driver does.** The driver does not always go by the declared length: it reads a parameter as two
 * strings, a row by the lengths of its values, and takes the fixed ones as the size it knows. A server could declare one message of two
 * gigabytes, follow it with `x\0y\0` and hide a million notices behind what looked like its payload. So every message has to end
 * exactly where the driver will stop reading it, and the type of every one has to be one that the driver is going to read here (no
 * COPY, which no statement of Hypatia starts): anything else is an [UnexpectedMessageException]. Those the driver reads by the declared
 * length (`N`, `E`, `C`, and the answers of SASL) are only skipped.
 */
internal class ServerMessageGuard(
    private val inner: InputStream,
    private val limit: Int = MAX_UNASKED_MESSAGES,
    /** Before the stream is closed, which closes the socket under it (a TLS stream does): see [CountingSslSocket]. */
    private val beforeClose: () -> Unit = {},
) : InputStream() {
    private enum class Step { TYPE, LENGTH, SKIP, PREFIX, STRINGS, COUNT, FIELD_NAME, FIELD_FIXED, VALUE_LENGTH, VALUE_SKIP }


    private var step = Step.TYPE
    private var unasked = 0
    private var type = 0
    private var left = 0L
    private var pending = 0L
    private var number = 0L
    private var numberBytes = 0
    private var items = 0
    private var stringLength = 0
    private var stringsLeft = 0
    private var untilEmpty = false

    /** How many `T`, `C` and `3` of the exchange so far, in that order ([MAX_RESULTS_PER_EXCHANGE]): the driver does not limit them. */
    private val results = IntArray(RESULT_TYPES.length)

    /** A field's own bytes, as the driver reads them: its place in the 18, the oid of its type and its format. */
    private var fieldAt = 0
    private var fieldType = 0
    private var fieldFormat = 0
    private var authentications = 0
    private var unaskedBytes = 0L
    private var fetchBytes = 0L
    private var fetchRows = 0
    private val single = ByteArray(1)

    override fun read(): Int {
        interrupted()
        val value = inner.read()
        if (value >= 0) {
            single[0] = value.toByte()
            watch(single, 0, 1)
        }
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        interrupted()
        return inner.read(b, off, len).also { if (it > 0) watch(b, off, it) }
    }

    /** At every read: a server that keeps this thread supplied must not keep it reading after it was cancelled. */
    private fun interrupted() {
        if (Thread.currentThread().isInterrupted) throw ReadInterruptedException()
    }

    override fun available(): Int = inner.available()

    override fun close() {
        beforeClose()
        inner.close()
    }

    private fun watch(bytes: ByteArray, from: Int, count: Int) {
        var at = from
        val end = from + count
        while (at < end) {
            when (step) {
                Step.TYPE -> {
                    type = bytes[at++].toInt()
                    if (type.toChar() !in EXPECTED) throw UnexpectedMessageException()
                    step = Step.LENGTH
                    number = 0
                    numberBytes = 0
                }
                Step.SKIP, Step.VALUE_SKIP -> {
                    val skipped = minOf(pending, (end - at).toLong())
                    at += skipped.toInt()
                    pending -= skipped
                    left -= skipped
                    if (pending == 0L) skippedAll()
                }
                else -> inside(bytes[at++].toInt() and BYTE_MASK)
            }
            if (step != Step.TYPE && step != Step.LENGTH) requireMore()
        }
    }

    /** A step that has not finished the message needs a byte of it: where the declared length has none, it was declared too short. */
    private fun requireMore() {
        if (left == 0L) throw UnexpectedMessageException()
    }

    private fun inside(value: Int) {
        if (step == Step.LENGTH) return length(value)
        left--
        when (step) {
            Step.PREFIX -> number(value, PREFIX_BYTES, ::afterPrefix)
            Step.COUNT -> number(value, COUNT_BYTES, ::afterCount)
            Step.VALUE_LENGTH -> number(value, PREFIX_BYTES, ::afterValueLength)
            Step.STRINGS -> inString(value)
            Step.FIELD_NAME -> if (value == 0) startField()
            Step.FIELD_FIXED -> fieldByte(value)
            else -> throw UnexpectedMessageException()
        }
    }

    private fun length(value: Int) {
        number = (number shl BYTE_BITS) or value.toLong()
        if (++numberBytes == PREFIX_BYTES) begin(number.toInt())
    }

    private fun number(value: Int, bytes: Int, then: (Long) -> Unit) {
        number = (number shl BYTE_BITS) or value.toLong()
        if (++numberBytes == bytes) then(number)
    }

    private fun begin(declared: Int) {
        if (declared < PREFIX_BYTES) throw UnexpectedMessageException()
        left = declared - PREFIX_BYTES.toLong()
        bound()
        if (type.toChar() in COUNTED) counted()
        when (type.toChar()) {
            '1', '2', '3', 'n', 's', 'I' -> fixed(0)
            'Z' -> fixed(1)
            // Eight bytes: the process and a key of four, which is protocol 3.0, the one the driver asks for. Protocol 3.2 has a longer
            // key, and asking for it means changing this first.
            'K' -> fixed(KEY_DATA_BYTES)
            'N', 'E', 'C' -> if (left < 1) throw UnexpectedMessageException() else skipping(Step.SKIP, left)
            'S' -> strings(2, untilEmpty = false)
            'A', 'R' -> counting(Step.PREFIX)
            else -> counting(Step.COUNT)
        }
    }

    private fun counted() {
        unaskedBytes += left + PREFIX_BYTES + 1
        if (++unasked > limit) {
            throw TooMuchReceivedException("The server sent more than $limit notices, notifications, changed parameters and errors")
        }
        if (unaskedBytes > MAX_UNASKED_BYTES) {
            val mebibytes = MAX_UNASKED_BYTES shr MEBI_SHIFT
            val what = "notices, notifications, changed parameters and errors"
            throw TooMuchReceivedException("The server sent more than $mebibytes MiB of $what")
        }
    }

    /** What one message may be, and what the rows of one fetch may add up to: the declared length is known before a byte of it is. */
    private fun bound() {
        when (type.toChar()) {
            'D' -> {
                fetchBytes += left + PREFIX_BYTES + 1
                if (++fetchRows > MAX_FETCH_ROWS) throw TooMuchReceivedException("The server sent more than $MAX_FETCH_ROWS rows at once")
                if (fetchBytes > MAX_FETCH_BYTES) {
                    throw TooMuchReceivedException("The server sent more than ${MAX_FETCH_BYTES shr MEBI_SHIFT} MiB of rows at once")
                }
            }
            'Z' -> {
                fetchBytes = 0
                fetchRows = 0
                results.fill(0)
            }
            'R' -> if (++authentications > MAX_AUTHENTICATION_MESSAGES) throw UnexpectedMessageException()
            'T', 'C', '3' -> {
                // More of them than PostgreSQL can send for one statement of ours are a server that is not one.
                if (++results[RESULT_TYPES.indexOf(type.toChar())] > MAX_RESULTS_PER_EXCHANGE) throw UnexpectedMessageException()
            }
        }
        if (type.toChar() != 'D' && left > MAX_MESSAGE_BYTES) {
            val kibibytes = MAX_MESSAGE_BYTES shr KIBI_SHIFT
            throw TooMuchReceivedException("The server sent a message of more than $kibibytes KiB that is not a row")
        }
    }

    private fun counting(next: Step) {
        step = next
        number = 0
        numberBytes = 0
    }

    private fun fixed(size: Long) {
        if (left != size) throw UnexpectedMessageException()
        skipping(Step.SKIP, size)
    }

    private fun skipping(next: Step, size: Long) {
        if (size > left) throw UnexpectedMessageException()
        step = next
        pending = size
        if (size == 0L) skippedAll()
    }

    private fun strings(count: Int, untilEmpty: Boolean) {
        step = Step.STRINGS
        stringsLeft = count
        stringLength = 0
        this.untilEmpty = untilEmpty
    }

    private fun inString(value: Int) {
        if (value != 0) {
            stringLength++
            return
        }
        // A list of mechanisms ends with an empty one, and the driver reads at least one before it looks for it.
        if (untilEmpty && stringLength == 0 && stringsLeft == 0) throw UnexpectedMessageException()
        val last = if (untilEmpty) stringLength == 0 else --stringsLeft == 0
        if (untilEmpty && !last) stringsLeft++
        stringLength = 0
        if (last) finished()
    }

    private fun afterPrefix(value: Long) {
        if (type.toChar() == 'A') return strings(2, untilEmpty = false)
        when (value.toInt()) {
            AUTH_OK, AUTH_CLEARTEXT -> if (left == 0L) finished() else throw UnexpectedMessageException()
            AUTH_MD5 -> fixed(SALT_BYTES)
            AUTH_SASL -> strings(0, untilEmpty = true)
            // The driver refuses these, or reads them by the declared length.
            else -> skipping(Step.SKIP, left)
        }
    }

    private fun afterCount(value: Long) {
        items = value.toInt()
        when (type.toChar()) {
            't' -> if (left == PARAMETER_BYTES * value) skipping(Step.SKIP, left) else throw UnexpectedMessageException()
            'T' -> when {
                items > MAX_ROW_COLUMNS -> throw TooMuchReceivedException("The server described more than $MAX_ROW_COLUMNS columns")
                items == 0 -> finished()
                else -> step = Step.FIELD_NAME
            }
            else -> when {
                items > MAX_ROW_COLUMNS -> throw TooMuchReceivedException("The server sent a row of more than $MAX_ROW_COLUMNS values")
                items == 0 -> finished()
                else -> counting(Step.VALUE_LENGTH)
            }
        }
    }

    private fun afterValueLength(value: Long) {
        val size = value.toInt()
        when {
            size == NULL_VALUE || size == 0 -> nextValue()
            size < 0 || size > left -> throw UnexpectedMessageException()
            size > MAX_VALUE_BYTES -> {
                throw TooMuchReceivedException("The server sent a value of more than ${MAX_VALUE_BYTES shr MEBI_SHIFT} MiB")
            }
            else -> skipping(Step.VALUE_SKIP, size.toLong())
        }
    }

    private fun skippedAll() {
        when (step) {
            Step.SKIP -> finished()
            else -> nextValue()
        }
    }

    /** After the name of a field come its 18 bytes: the table and the column in it, the type, its size and modifier, and the format. */
    private fun startField() {
        if (left < FIELD_BYTES) throw UnexpectedMessageException()
        step = Step.FIELD_FIXED
        fieldAt = 0
        fieldType = 0
        fieldFormat = 0
    }

    private fun fieldByte(value: Int) {
        when (fieldAt) {
            in TYPE_AT until TYPE_AT + PREFIX_BYTES -> fieldType = (fieldType shl BYTE_BITS) or value
            in FORMAT_AT until FORMAT_AT + COUNT_BYTES -> fieldFormat = (fieldFormat shl BYTE_BITS) or value
        }
        // The type is known with its last byte, and the format with the last of the field.
        if (fieldAt == TYPE_AT + PREFIX_BYTES - 1 && fieldType !in ALLOWED_FIELD_TYPES) {
            throw UnexpectedDescriptionException(UnexpectedDescriptionException.Reason.UNKNOWN_TYPE)
        }
        if (++fieldAt < FIELD_BYTES) return
        if (fieldFormat != 0) throw UnexpectedDescriptionException(UnexpectedDescriptionException.Reason.BINARY_FORMAT)
        if (--items == 0) finished() else step = Step.FIELD_NAME
    }

    private fun nextValue() {
        if (--items == 0) finished() else counting(Step.VALUE_LENGTH)
    }

    private fun finished() {
        if (left != 0L) throw UnexpectedMessageException()
        step = Step.TYPE
    }

    private companion object {
        /** Every type the driver reads from a server in the middle of a statement or while signing in, and none of COPY's. */
        val EXPECTED = "RSKZNEA123nsICTtD".toSet()

        /** NoticeResponse, NotificationResponse, ParameterStatus and ErrorResponse. */
        val COUNTED = setOf('N', 'A', 'S', 'E')

        /** The messages that [MAX_RESULTS_PER_EXCHANGE] counts. */
        const val RESULT_TYPES = "TC3"
        const val BYTE_BITS = 8
        const val MEBI_SHIFT = 20
        const val KIBI_SHIFT = 10
        const val BYTE_MASK = 0xFF
        const val PREFIX_BYTES = 4
        const val COUNT_BYTES = 2
        const val KEY_DATA_BYTES = 8L
        const val SALT_BYTES = 4L
        const val PARAMETER_BYTES = 4L
        const val FIELD_BYTES = 18

        /** Where in the 18 bytes of a field its type (four bytes) and format (two) are: after the table (4), its column (2). */
        const val TYPE_AT = 6
        const val FORMAT_AT = 16
        const val NULL_VALUE = -1
        const val AUTH_OK = 0
        const val AUTH_CLEARTEXT = 3
        const val AUTH_MD5 = 5
        const val AUTH_SASL = 10
    }
}

/** How long closing a TLS socket waits for the server's answer to its close_notify. */
private const val CLOSE_WAIT_MILLIS = 1_000

/** An output stream that is the one it wraps, and does something before it is closed (which closes the socket under it, for TLS). */
private class QuickToClose(private val out: OutputStream, private val beforeClose: () -> Unit) : OutputStream() {
    override fun write(b: Int) = out.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

    override fun flush() = out.flush()

    override fun close() {
        beforeClose()
        out.close()
    }
}

/** For `TlsMode.DISABLED`: the driver's sockets are plain ones, and what comes in on them is the messages themselves. */
class PostgresPlainSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = CountingPlainSocket()

    override fun createSocket(host: String, port: Int): Socket = unsupported()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Socket = throw IOException("connected socket creation is disabled")
}

private class CountingPlainSocket : Socket() {
    private var counted: InputStream? = null
    private var sent: OutputStream? = null

    override fun getInputStream(): InputStream = counted ?: ServerMessageGuard(super.getInputStream()).also { counted = it }
}

/** [this], with the messages that come in through it guarded. */
internal fun Socket.guarded(): Socket = if (this is SSLSocket) CountingSslSocket(this) else this

/**
 * An SSL socket that is another one with [ServerMessageGuard] on its input. The driver insists on an `SSLSocket` once TLS is on, and
 * the JDK's own cannot be asked for its decrypted bytes any other way: every call but the two streams goes to [tls], because anything
 * left to this object's own state would answer for a socket that was never connected.
 */
internal class CountingSslSocket(private val tls: SSLSocket) : SSLSocket() {
    private var counted: InputStream? = null
    private var sent: OutputStream? = null

    override fun getInputStream(): InputStream =
        counted ?: ServerMessageGuard(tls.inputStream, beforeClose = ::stopWaitingForServer).also { counted = it }

    override fun getOutputStream(): OutputStream = sent ?: QuickToClose(tls.outputStream, ::stopWaitingForServer).also { sent = it }

    override fun getSupportedCipherSuites(): Array<String> = tls.supportedCipherSuites

    override fun getEnabledCipherSuites(): Array<String> = tls.enabledCipherSuites

    override fun setEnabledCipherSuites(suites: Array<String>?) = tls.setEnabledCipherSuites(suites)

    override fun getSupportedProtocols(): Array<String> = tls.supportedProtocols

    override fun getEnabledProtocols(): Array<String> = tls.enabledProtocols

    override fun setEnabledProtocols(protocols: Array<String>?) = tls.setEnabledProtocols(protocols)

    override fun getSession(): SSLSession = tls.session

    override fun getHandshakeSession(): SSLSession? = tls.handshakeSession

    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) = tls.addHandshakeCompletedListener(listener)

    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) = tls.removeHandshakeCompletedListener(listener)

    override fun startHandshake() = tls.startHandshake()

    override fun setUseClientMode(mode: Boolean) = tls.setUseClientMode(mode)

    override fun getUseClientMode(): Boolean = tls.useClientMode

    override fun setNeedClientAuth(need: Boolean) = tls.setNeedClientAuth(need)

    override fun getNeedClientAuth(): Boolean = tls.needClientAuth

    override fun setWantClientAuth(want: Boolean) = tls.setWantClientAuth(want)

    override fun getWantClientAuth(): Boolean = tls.wantClientAuth

    override fun setEnableSessionCreation(flag: Boolean) = tls.setEnableSessionCreation(flag)

    override fun getEnableSessionCreation(): Boolean = tls.enableSessionCreation

    override fun getSSLParameters(): SSLParameters = tls.sslParameters

    override fun setSSLParameters(params: SSLParameters) = tls.setSSLParameters(params)

    override fun getApplicationProtocol(): String? = tls.applicationProtocol

    override fun getHandshakeApplicationProtocol(): String? = tls.handshakeApplicationProtocol

    override fun setHandshakeApplicationProtocolSelector(selector: BiFunction<SSLSocket, MutableList<String>, String>?) =
        tls.setHandshakeApplicationProtocolSelector(selector)

    override fun getHandshakeApplicationProtocolSelector(): BiFunction<SSLSocket, MutableList<String>, String>? =
        tls.handshakeApplicationProtocolSelector

    override fun connect(endpoint: SocketAddress) = tls.connect(endpoint)

    override fun connect(endpoint: SocketAddress, timeout: Int) = tls.connect(endpoint, timeout)

    override fun bind(bindpoint: SocketAddress?) = tls.bind(bindpoint)

    override fun getInetAddress(): InetAddress? = tls.inetAddress

    override fun getLocalAddress(): InetAddress = tls.localAddress

    override fun getPort(): Int = tls.port

    override fun getLocalPort(): Int = tls.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = tls.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = tls.localSocketAddress

    override fun getChannel(): SocketChannel? = tls.channel

    override fun setTcpNoDelay(on: Boolean) = tls.setTcpNoDelay(on)

    override fun getTcpNoDelay(): Boolean = tls.tcpNoDelay

    override fun setSoLinger(on: Boolean, linger: Int) = tls.setSoLinger(on, linger)

    override fun getSoLinger(): Int = tls.soLinger

    override fun sendUrgentData(data: Int) = tls.sendUrgentData(data)

    override fun setOOBInline(on: Boolean) = tls.setOOBInline(on)

    override fun getOOBInline(): Boolean = tls.oobInline

    override fun setSoTimeout(timeout: Int) = tls.setSoTimeout(timeout)

    override fun getSoTimeout(): Int = tls.soTimeout

    override fun setSendBufferSize(size: Int) = tls.setSendBufferSize(size)

    override fun getSendBufferSize(): Int = tls.sendBufferSize

    override fun setReceiveBufferSize(size: Int) = tls.setReceiveBufferSize(size)

    override fun getReceiveBufferSize(): Int = tls.receiveBufferSize

    override fun setKeepAlive(on: Boolean) = tls.setKeepAlive(on)

    override fun getKeepAlive(): Boolean = tls.keepAlive

    override fun setTrafficClass(tc: Int) = tls.setTrafficClass(tc)

    override fun getTrafficClass(): Int = tls.trafficClass

    override fun setReuseAddress(on: Boolean) = tls.setReuseAddress(on)

    override fun getReuseAddress(): Boolean = tls.reuseAddress

    /**
     * Closing waits for the server's own close_notify, for as long as the socket's read timeout (TLS 1.3 does): a server that goes mute
     * after the message that was refused would hold this thread for the whole of the sign-in timeout (15 seconds) or of the statement's
     * (75). One second is more than an honest server needs to answer it. It is the streams that the driver closes first, and closing
     * either of them closes the socket under them, so the wait is cut before each of the three closes.
     */
    private fun stopWaitingForServer() {
        if (!tls.isClosed) runCatching { tls.soTimeout = CLOSE_WAIT_MILLIS }
    }

    override fun close() {
        stopWaitingForServer()
        tls.close()
    }

    override fun shutdownInput() = tls.shutdownInput()

    override fun shutdownOutput() = tls.shutdownOutput()

    override fun toString(): String = tls.toString()

    override fun isConnected(): Boolean = tls.isConnected

    override fun isBound(): Boolean = tls.isBound

    override fun isClosed(): Boolean = tls.isClosed

    override fun isInputShutdown(): Boolean = tls.isInputShutdown

    override fun isOutputShutdown(): Boolean = tls.isOutputShutdown

    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
        tls.setPerformancePreferences(connectionTime, latency, bandwidth)

    override fun <T : Any?> setOption(name: SocketOption<T>, value: T): Socket = apply { tls.setOption(name, value) }

    override fun <T : Any?> getOption(name: SocketOption<T>): T = tls.getOption(name)

    override fun supportedOptions(): MutableSet<SocketOption<*>> = tls.supportedOptions()
}
