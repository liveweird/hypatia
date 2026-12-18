package ch.nokillswit.connectors

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/*
 * The part of RESP2 that Hypatia speaks. The server on the other side may be anything, so a reply is read with limits and never
 * trusted: how long a text may be, how many items a list has, how deep it nests, and how many values one reply holds. What is over a
 * limit is a violation, except one bulk string that is merely too long for what it was asked for, which is read past and said so.
 */

/** A reply. A failure keeps its code only: what a server writes after it may quote a key or a value. */
internal sealed interface Resp

internal class RespText(val text: String) : Resp

internal class RespFailure(val code: String) : Resp

internal class RespNumber(val value: Long) : Resp

internal class RespBulk(val bytes: ByteArray) : Resp

internal data object RespNil : Resp

/** A bulk string longer than the caller takes: its bytes were read past and are gone. */
internal data object RespOversized : Resp

internal class RespList(val items: List<Resp>) : Resp

/**
 * What one reply may be. [maxBulk] over is skipped; the rest over is a [RespViolation], except a list that is longer than [maxItems]
 * where [skipLong] says it is read past, as a bulk string is, and is [RespOversized].
 */
internal class RespLimits(val maxBulk: Int, val maxItems: Int, val maxValues: Int = maxItems + 2, val skipLong: Boolean = false)

/** The server did not answer like Redis, or went over a limit that no Redis would. */
internal class RespViolation(what: String) : IOException(what)

private const val MAX_LINE = 512
private const val MAX_BULK_OF_REDIS = 512L * 1024 * 1024
private const val MAX_DEPTH = 4
private const val MAX_CODE = 32
private const val CHUNK = 8 * 1024
private const val CR = '\r'.code
private const val LF = '\n'.code

/**
 * Reads replies from [input], which has to be buffered; [beforeRead] is called before each blocking read,
 * so that a deadline can stop a reply that never ends.
 */
internal class RespReader(private val input: InputStream, private val beforeRead: () -> Unit = {}) {
    private var values = 0

    /** Above 0 while a list that was too long is read past: its values are not counted, and none is kept. */
    private var skipping = 0

    fun read(limits: RespLimits): Resp {
        values = 0
        return value(limits, 0)
    }

    private fun value(limits: RespLimits, depth: Int): Resp {
        if (depth > MAX_DEPTH || (skipping == 0 && ++values > limits.maxValues)) violation("too many values")
        beforeRead()
        return when (byte().toChar()) {
            '+' -> RespText(line(MAX_LINE))
            // An error may be as long as it likes (it can quote a key); only its code is wanted, and the rest is read and dropped.
            '-' -> RespFailure(code(line(MAX_LINE, truncate = true)))
            ':' -> RespNumber(number(line(MAX_LINE)))
            '$' -> bulk(limits)
            '*' -> list(limits, depth)
            else -> violation("an answer that is not RESP2")
        }
    }

    private fun bulk(limits: RespLimits): Resp {
        val length = number(line(MAX_LINE))
        if (length == -1L) return RespNil
        if (length < 0 || length > MAX_BULK_OF_REDIS) violation("a text of an impossible length")
        if (length > limits.maxBulk) {
            skip(length + 2)
            return RespOversized
        }
        val bytes = ByteArray(length.toInt())
        var read = 0
        while (read < bytes.size) {
            beforeRead()
            val got = input.read(bytes, read, minOf(CHUNK, bytes.size - read))
            if (got < 0) throw EOFException()
            read += got
        }
        if (byte() != CR || byte() != LF) violation("a text without its end")
        return RespBulk(bytes)
    }

    private fun list(limits: RespLimits, depth: Int): Resp {
        val length = number(line(MAX_LINE))
        if (length == -1L) return RespNil
        if (length < 0 || (length > limits.maxItems && !limits.skipLong)) violation("a list of an impossible length")
        if (length > limits.maxItems) {
            skipping++
            try {
                repeat(length.toInt()) { value(limits, depth + 1) }
            } finally {
                skipping--
            }
            return RespOversized
        }
        val items = ArrayList<Resp>(minOf(length.toInt(), INITIAL_ITEMS))
        repeat(length.toInt()) { items += value(limits, depth + 1) }
        return RespList(items)
    }

    /** Reads and drops [count] bytes. Not `skip`: what the socket counts is what is read. */
    private fun skip(count: Long) {
        var left = count
        val scratch = ByteArray(CHUNK)
        while (left > 0) {
            beforeRead()
            val got = input.read(scratch, 0, minOf(left, CHUNK.toLong()).toInt())
            if (got < 0) throw EOFException()
            left -= got
        }
    }

    /** One byte, after the deadline was looked at: a server that sends a line a byte a second is stopped as well. */
    private fun byte(): Int {
        beforeRead()
        return input.read().also { if (it < 0) throw EOFException() }
    }

    /** The text up to the end of the line, in Latin-1: what a text can hold beyond ASCII is never looked at. */
    private fun line(max: Int, truncate: Boolean = false): String {
        val text = StringBuilder()
        while (true) {
            val next = byte()
            if (next == CR) break
            if (text.length >= max) {
                if (!truncate) violation("a line that is too long")
            } else {
                text.append(next.toChar())
            }
        }
        if (byte() != LF) violation("a line without its end")
        return text.toString()
    }

    private fun number(text: String): Long =
        text.takeIf { it.length <= MAX_NUMBER && NUMBER.matches(it) }?.toLongOrNull() ?: violation("a number that is none")

    /** Only the first word, and only when it looks like the code of an error: `WRONGPASS`, `NOPERM`. */
    private fun code(text: String): String = text.substringBefore(' ').take(MAX_CODE).takeIf { CODE.matches(it) } ?: "ERR"

    private fun violation(what: String): Nothing = throw RespViolation("The server sent $what")

    private companion object {
        const val MAX_NUMBER = 20
        const val INITIAL_ITEMS = 64
        val NUMBER = Regex("-?[0-9]+")
        val CODE = Regex("[A-Z][A-Z_]*")
    }
}

/** One command, as RESP writes it: an array of bulk strings. */
internal fun encodeCommand(args: List<ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    out.write("*${args.size}\r\n".toByteArray())
    for (arg in args) {
        out.write("$${arg.size}\r\n".toByteArray())
        out.write(arg)
        out.write("\r\n".toByteArray())
    }
    return out.toByteArray()
}
