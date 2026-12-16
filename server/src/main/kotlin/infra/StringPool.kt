package ch.nokillswit.infra

/**
 * One instance per distinct text. A hundred thousand columns have a few hundred names and a few dozen types between them, and a
 * driver makes a new string for every row it reads.
 */
class StringPool {
    private val known = HashMap<String, String>()

    fun shared(text: String): String = known.putIfAbsent(text, text) ?: text

    @JvmName("sharedOrNull")
    fun shared(text: String?): String? = text?.let { shared(it) }
}
