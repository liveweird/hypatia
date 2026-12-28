package ch.nokillswit.infra.fetch

import okhttp3.Response
import java.io.ByteArrayOutputStream

/** The most bytes an answer of an identity provider or of Toadie may have. */
const val MAX_FETCH_BYTES = 1_048_576

/**
 * The one capped response-body reader every outbound HTTP client shares: refuses a declared `Content-Length` over [maxBytes],
 * stops streaming the moment the body crosses it, and treats a body shorter or longer than its declared length as a truncated
 * exchange. Only the failures differ per caller, so each passes its own factories.
 */
internal fun readCappedBody(
    response: Response,
    tooLarge: () -> Throwable,
    unavailable: () -> Throwable,
    maxBytes: Int = MAX_FETCH_BYTES,
): String {
    val body = response.body
    val declaredLength = body.contentLength()
    if (declaredLength > maxBytes) throw tooLarge()
    val initialSize = minOf(maxBytes, declaredLength.coerceAtLeast(0).toInt())
    val output = ByteArrayOutputStream(initialSize)
    val source = body.source()
    val buffer = ByteArray(8_192)
    var received = 0
    while (true) {
        val count = source.read(buffer, 0, minOf(buffer.size, maxBytes - received + 1))
        if (count == -1) break
        received += count
        if (received > maxBytes) throw tooLarge()
        output.write(buffer, 0, count)
    }
    if (declaredLength >= 0 && received.toLong() != declaredLength) throw unavailable()
    return output.toString(Charsets.UTF_8)
}
