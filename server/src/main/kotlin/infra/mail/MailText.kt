package ch.nokillswit.infra.mail

/**
 * A text of a mail that is somebody's own (a subject of a certificate, the name of a database): a line break or any other control
 * character in it must not start a line of the mail, and in a header it would be an injected one.
 */
internal fun String.withoutControls() = filterNot { it.isISOControl() }

/** The three forms of Polish: 1, 2-4 (but not 12-14: 22-24, 32-34 ...) and the rest. */
internal enum class PolishForm { ONE, FEW, MANY }

internal fun polishForm(n: Long): PolishForm = when {
    n == 1L -> PolishForm.ONE
    n % 10 in 2..4 && n % 100 !in 12..14 -> PolishForm.FEW
    else -> PolishForm.MANY
}

/**
 * A text with a number in it, in every supported language and every form the number asks for (`%d` is the number). As
 * [LocalizedText], its constructor is the add-a-language gate.
 */
internal data class CountedText(
    val enOne: String,
    val enOther: String,
    val plOne: String,
    val plFew: String,
    val plMany: String,
) {
    fun of(language: String, n: Long): String = when (language) {
        "pl" -> when (polishForm(n)) {
            PolishForm.ONE -> plOne
            PolishForm.FEW -> plFew
            PolishForm.MANY -> plMany
        }
        else -> if (n == 1L) enOne else enOther
    }.format(n)
}
