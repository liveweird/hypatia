package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.MAX_RULE
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A PostgreSQL server that signs anybody in and then sends, without end, whatever message [flood] makes: a notice, a notification, a
 * changed parameter. It floods once it has said that the client is in, before it has said that it is ready ([Moment.SIGN_IN]: the
 * driver takes no notice before that), or after the first statement the client sends ([Moment.STATEMENT]). Over TLS when it has a
 * [context], and the [from]th request on when it floods at a statement. With [Moment.NEVER] it floods nothing: it answers every
 * statement with an empty command and nothing else, and what
 * the client asked is in [statements]. One connection.
 */
class FakePostgresServer(
    private val context: SSLContext? = null,
    private val at: Moment = Moment.STATEMENT,
    /** With [Moment.STATEMENT]: the request that is answered with the flood, counted from 1 (the driver's own `SET`s come first). */
    private val from: Int = 1,
    private val flood: () -> ByteArray = { ByteArray(0) },
) : AutoCloseable {
    /**
     * Rows for the statements that [Moment.NEVER] answers: for a statement that has [Answer.matches], the description of the fields
     * (a RowDescription), the rows, then [Answer.afterRows] with the rows on their way, and a command that completes them. The
     * first [Answer.suspensions] times a statement is executed it is a suspended portal instead, which the driver answers with the next
     * fetch, the same rows once more: [Answer.afterRows] is told which fetch it is, from 1.
     */
    class Answer(
        val matches: String,
        val description: ByteArray,
        val rows: Sequence<ByteArray>,
        val suspensions: Int = 0,
        val afterRows: (fetch: Int) -> Unit = {},
    )

    /** The answers by what a statement contains, the first that fits; [answering] is the one that is the only one. */
    var answers: List<Answer> = emptyList()

    var answering: Answer?
        get() = answers.firstOrNull()
        set(value) {
            answers = listOfNotNull(value)
        }

    private fun answerFor(sql: String) = answers.firstOrNull { sql.contains(it.matches) }

    enum class Moment { SIGN_IN, STATEMENT, NEVER }

    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    /** How many bytes of the flood the server got rid of: what the network of the machine holds is in it, several MiB on Linux. */
    @Volatile
    var sentBytes = 0L
        private set

    private var requests = 0
    private var inTransaction = false
    private var parsed = ""
    private var fetches = 0

    /** The text of every statement the client parsed or queried, in order. */
    val statements: MutableList<String> = CopyOnWriteArrayList()

    init {
        thread(isDaemon = true) { runCatching { listener.accept().use(::serve) } }
    }

    fun target(tls: TlsMode, password: String = PASSWORD) =
        ConnectionTarget("127.0.0.1", listener.localPort, "x", "reader", password, tls, emptyList(), false)

    override fun close() = listener.close()

    private fun serve(socket: Socket) {
        var input = DataInputStream(socket.getInputStream())
        var output: OutputStream = BufferedOutputStream(socket.getOutputStream())
        var length = input.readInt()
        if (input.readInt() == SSL_REQUEST) {
            val tlsContext = context ?: return refuseTls(socket)
            socket.getOutputStream().apply { write('S'.code) }.flush()
            val tls = tlsContext.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
            tls.useClientMode = false
            tls.startHandshake()
            input = DataInputStream(tls.inputStream)
            output = BufferedOutputStream(tls.outputStream)
            length = input.readInt()
            input.readInt()
        }
        input.readNBytes(length - 2 * Int.SIZE_BYTES)
        signIn(output)
        val batch = mutableListOf<Pair<Char, ByteArray>>()
        while (true) {
            val type = input.readByte().toInt().toChar()
            val payload = input.readNBytes(input.readInt() - Int.SIZE_BYTES)
            if (type == 'X') return
            if (type == 'P' || type == 'Q') statements += sqlOf(type, payload)
            if (type == 'P' && statements.last().startsWith("BEGIN")) inTransaction = true
            batch += type to payload
            // Sync closes what the driver sends as one request, and Query is one by itself.
            if (type != 'S' && type != 'Q') continue
            if (at != Moment.NEVER && ++requests >= from) flooding(output)
            answer(output, batch)
            batch.clear()
        }
    }

    /** The statement of a Parse (a name and then the text) or of a Query (the text). */
    private fun sqlOf(type: Char, payload: ByteArray): String {
        val start = if (type == 'P') payload.indexOf(0) + 1 else 0
        val end = (start until payload.size).firstOrNull { payload[it] == 0.toByte() } ?: payload.size
        return payload.decodeToString(start, end)
    }

    private fun commandComplete(sql: String) = frame('C', (if (sql.startsWith("BEGIN")) "BEGIN\u0000" else "SET\u0000").toByteArray())

    /** An empty answer to each message of [batch] that wants one; the driver checks that a BEGIN says so. */
    private fun answer(output: OutputStream, batch: List<Pair<Char, ByteArray>>) {
        for ((type, payload) in batch) when (type) {
            'P' -> output.write(frame('1', ByteArray(0))).also { parsed = sqlOf(type, payload).also { fetches = 0 } }
            'B' -> output.write(frame('2', ByteArray(0)))
            'D' -> {
                if (payload[0] == 'S'.code.toByte()) output.write(frame('t', byteArrayOf(0, 0)))
                output.write(answerFor(parsed)?.description ?: frame('n', ByteArray(0)))
            }
            'Q' -> output.write(commandComplete(sqlOf(type, payload)))
            'E' -> {
                val rows = answerFor(parsed)
                if (rows != null) {
                    rows.rows.forEach { output.write(it) }
                    output.flush()
                    rows.afterRows(++fetches)
                }
                output.write(if (rows != null && fetches <= rows.suspensions) frame('s', ByteArray(0)) else commandComplete(parsed))
            }
        }
        output.write(frame('Z', byteArrayOf((if (inTransaction) 'T' else 'I').code.toByte())))
        output.flush()
    }

    private fun refuseTls(socket: Socket) {
        socket.getOutputStream().apply { write('N'.code) }.flush()
    }

    private fun signIn(output: OutputStream) {
        output.write(frame('R', byteArrayOf(0, 0, 0, 0)))
        if (at == Moment.SIGN_IN) flooding(output)
        for ((name, value) in PARAMETERS) output.write(parameter(name, value))
        output.write(frame('K', byteArrayOf(0, 0, 0, 1, 0, 0, 0, 2)))
        output.write(frame('Z', byteArrayOf('I'.code.toByte())))
        output.flush()
    }

    /**
     * Ends after [FLOOD_SECONDS]: a client that does not stop it fails the test by what it answers, and does not fill the heap of the run.
     */
    private fun flooding(output: OutputStream) {
        output.flush()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(FLOOD_SECONDS)
        while (System.nanoTime() < end) {
            val bytes = flood()
            output.write(bytes)
            sentBytes += bytes.size
        }
        throw IOException("the flood is over")
    }

    companion object {
        const val PASSWORD = "pg-secret-that-must-not-leave"
        private const val SSL_REQUEST = 80877103
        private const val FLOOD_SECONDS = 3L
        private val PARAMETERS = listOf(
            "server_version" to "18.0",
            "client_encoding" to "UTF8",
            "standard_conforming_strings" to "on",
            "integer_datetimes" to "on",
            "DateStyle" to "ISO, MDY",
        )

        /**
         * Every select an import sends, answered with no row but a schema `a`, a view in it and the view's [rule]. The length that the
         * view is listed with is [listed]: by default that of the rule, up to what the select lets by (what is longer is a server that
         * does not keep to it, and the rule is sent all the same).
         */
        fun importAnswers(rule: String, listed: Int = minOf(rule.codePointCount(0, rule.length), MAX_RULE)): List<Answer> {
            fun answer(matches: String, vararg names: String, rows: List<ByteArray> = emptyList()) =
                Answer(matches, fields(*names), rows.asSequence())
            return listOf(
                answer("n.nspname !~", "oid", "name", "comment", rows = listOf(row("1", "a", null))),
                answer(
                    "c.relkind::text AS relkind", "oid", "schema_oid", "name", "relkind", "comment", "row_estimate",
                    rows = listOf(row("2", "1", "v", "v", null, null)),
                ),
                answer("a.atttypid AS type_oid", "table_oid"),
                answer("pg_enum e", "type_oid", "value"),
                answer("con.conparentid", "table_oid"),
                answer("pg_index i", "table_oid"),
                answer("SELECT DISTINCT r.ev_class", "view_oid", "source_oid"),
                answer("AS rule_length", "view_oid", "rule_length", rows = listOf(row("2", listed.toString()))),
                answer("r.ev_action::text AS rule", "view_oid", "rule", rows = listOf(row("2", rule))),
            )
        }

        /** One message as the server sends it: its type, its length (which counts itself) and what it carries. */
        fun frame(type: Char, payload: ByteArray): ByteArray = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).run {
                writeByte(type.code)
                writeInt(payload.size + Int.SIZE_BYTES)
                write(payload)
            }
        }.toByteArray()

        /** A NoticeResponse with these [words], which is where a server can quote what it has. */
        fun notice(words: String): ByteArray = frame('N', "SNOTICE\u0000C00000\u0000M$words\u0000\u0000".toByteArray())

        /** A NotificationResponse of a process, a channel and a payload. */
        fun notification(channel: String, payload: String): ByteArray =
            frame('A', byteArrayOf(0, 0, 0, 7) + "$channel\u0000$payload\u0000".toByteArray())

        /** A CommandComplete, which the driver reads by the length. */
        fun complete(tag: String): ByteArray = frame('C', "$tag\u0000".toByteArray())

        /** A column of a RowDescription: its [name], the oid of its [type] and its [format] (0 for text, 1 for binary). */
        class Field(val name: String, val type: Int = TEXT, val format: Int = 0)

        /** The oid of `text`, which every column of [fields] has: a type PostgreSQL gives to the selects of the connector. */
        const val TEXT = 25

        /** A RowDescription of fields with these names, all of text, in text form: the description of the selects of the connector. */
        fun fields(vararg names: String): ByteArray = described(*names.map { Field(it) }.toTypedArray())

        /** A RowDescription of these [fields]: each name is followed by the 18 bytes of the table, the type, the size and the format. */
        fun described(vararg fields: Field): ByteArray = frame(
            'T',
            byteArrayOf((fields.size shr 8).toByte(), fields.size.toByte()) + fields.map(::field).fold(ByteArray(0), ByteArray::plus),
        )

        /** A field as it is sent: its name and a zero, then table (4), column (2), type (4), size (2), modifier (4), format (2). */
        fun field(field: Field): ByteArray = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).run {
                write(field.name.toByteArray())
                writeByte(0)
                writeInt(0)
                writeShort(0)
                writeInt(field.type)
                writeShort(-1)
                writeInt(-1)
                writeShort(field.format)
            }
        }.toByteArray()

        /** A DataRow of these values, each with its length first, and a null where it is not given. */
        fun row(vararg values: String?): ByteArray = frame(
            'D',
            values.fold(byteArrayOf(0, values.size.toByte())) { row, value ->
                row + if (value == null) byteArrayOf(-1, -1, -1, -1) else value.toByteArray().let { it.size.toBytes() + it }
            },
        )

        private fun Int.toBytes() = byteArrayOf((this shr 24).toByte(), (this shr 16).toByte(), (this shr 8).toByte(), toByte())

        fun parameter(name: String, value: String): ByteArray = frame('S', "$name\u0000$value\u0000".toByteArray())
    }
}
