package ch.nokillswit.infra.validation

import io.ktor.server.plugins.BadRequestException

/**
 * Canonical single-line identity fields (names and the like): trimmed, and control characters
 * are a clean 400 instead of stored garbage.
 */
fun sanitizeSingleLine(value: String, field: String): String {
    val trimmed = value.trim()
    if (trimmed.any { it.isISOControl() }) {
        throw BadRequestException("$field must not contain control characters")
    }
    return trimmed
}

/**
 * Canonical multi-line free-text fields (a saved query's text and the like): trimmed,
 * with `\n`/`\r`/`\t` allowed (the field spans lines by design) but every OTHER ISO control
 * character rejected as a clean 400 instead of stored garbage — the [sanitizeSingleLine]
 * sibling for fields that are allowed to wrap.
 */
fun sanitizeMultiLine(value: String, field: String): String {
    val trimmed = value.trim()
    if (trimmed.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) {
        throw BadRequestException("$field must not contain control characters")
    }
    return trimmed
}

/**
 * Rejects a collection carrying a duplicate, optionally folded before comparison (e.g. a
 * case-insensitive check) — the hand-typed `size != toSet().size` check repeated across the
 * registry validators, unified here. [message] is the caller's exact rejection text.
 */
fun requireNoDuplicates(values: Collection<String>, message: String, fold: (String) -> String = { it }) {
    val folded = values.map(fold)
    if (folded.size != folded.toSet().size) {
        throw BadRequestException(message)
    }
}

/**
 * Whether [codePoint] is invisible or changes how the text around it is shown, so that a reviewer reads something else than what is
 * stored: the bidirectional controls (U+202A-202E, U+2066-2069, U+200E, U+200F, U+061C), the zero-width and other invisible
 * characters (U+200B, U+2060-2064, U+FEFF, U+180E, U+00AD), the line and paragraph separators (U+2028, U+2029), the tag block
 * (U+E0000-E007F) and the interlinear annotation marks (U+FFF9-FFFB). U+200C and U+200D are NOT in it: Persian and emoji need them.
 */
fun isInvisibleCodePoint(codePoint: Int): Boolean = when (codePoint) {
    in 0x202A..0x202E, in 0x2066..0x2069, 0x200E, 0x200F, 0x061C -> true
    0x200B, in 0x2060..0x2064, 0xFEFF, 0x180E, 0x00AD -> true
    0x2028, 0x2029 -> true
    in 0xE0000..0xE007F -> true
    in 0xFFF9..0xFFFB -> true
    else -> false
}

/**
 * For text an AGENT wrote (what it suggests, and a reviewer's reason for rejecting it, which an agent reads): refuses an invisible
 * or direction-changing character as a clean 400 that names the [field] and the code point, never the text. Judges the text as it
 * came, before it is trimmed, so one at its edge is seen too. Text a person types or edits keeps the rule of [sanitizeMultiLine]
 * alone: people paste from other programs. The names of integration clients and saved filters are refused too: others go by them.
 */
fun requireNoInvisibleCharacters(value: String?, field: String) {
    val found = value?.codePoints()?.filter(::isInvisibleCodePoint)?.findFirst() ?: return
    if (found.isPresent) {
        throw BadRequestException("$field must not contain the invisible character U+%04X".format(found.asInt))
    }
}
