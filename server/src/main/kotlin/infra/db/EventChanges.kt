package ch.nokillswit.infra.db

// The shared field-diff vocabulary of the per-resource history logs: a FieldChange per changed field, the params encoding that
// carries them, and the value bounds. Each resource owns which of its fields it compares; this file owns what a change looks like.

/**
 * One changed field of a document. A scalar carries [from]/[to]; a list of scalars carries
 * [added]/[removed] (bounded by the CHANGE, not by the list's length); a field whose value is
 * withheld — free text, a structured list, or an over-long value — carries none of them and is
 * reported by NAME only ("Description changed.").
 */
data class FieldChange(
    val field: String,
    val from: String? = null,
    val to: String? = null,
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
)

/**
 * The value ceiling per side. Beyond it a field degrades to name-only rather than being
 * truncated into a misleading diff — and event rows stay small. The note of a link is the one
 * named exception, built without [changeFor] (`linkChanges` in `catalog/LinkWrites.kt`).
 */
internal const val MAX_CHANGE_VALUE_LENGTH = 200

/**
 * The params encoding: `changed` comma-joins the changed field paths in document order, and each field's values follow under
 * `<path>.from`/`.to`/`.added`/`.removed`. A name-only field contributes to `changed` alone.
 * Field paths, tags and references cannot contain a comma, so the joins stay unambiguous.
 */
internal fun encodeChanges(changes: List<FieldChange>): Map<String, String> {
    if (changes.isEmpty()) return emptyMap()
    return buildMap {
        put("changed", changes.joinToString(",") { it.field })
        changes.forEach { change ->
            change.from?.let { put("${change.field}.from", it) }
            change.to?.let { put("${change.field}.to", it) }
            if (change.added.isNotEmpty()) put("${change.field}.added", change.added.joinToString(","))
            if (change.removed.isNotEmpty()) put("${change.field}.removed", change.removed.joinToString(","))
        }
    }
}

/** A document leaf: compared by value, reported per its own kind. */
internal sealed interface Leaf {
    /** A single value, reported as from/to. */
    data class Scalar(val value: String) : Leaf

    /** A list of scalars, reported as added/removed. */
    data class Items(val values: List<String>) : Leaf

    /** Compared by [fingerprint], reported by NAME only — free text and structured lists. */
    data class Opaque(val fingerprint: String) : Leaf
}

internal fun changeFor(path: String, before: Leaf?, after: Leaf?): FieldChange? {
    if (before == after) return null
    return when {
        // Withheld by rule (free text, a structured list): name only. Checked FIRST because an
        // EMPTY array has no elements to classify and lands in [Leaf.Items] — so a links list
        // growing from none to one object pairs an Items side with an Opaque one.
        before is Leaf.Opaque || after is Leaf.Opaque -> FieldChange(path)
        before is Leaf.Items || after is Leaf.Items -> itemsChange(path, before, after)
        else -> scalarChange(path, (before as? Leaf.Scalar)?.value, (after as? Leaf.Scalar)?.value)
    }
}

private fun scalarChange(path: String, from: String?, to: String?): FieldChange {
    val tooLong = (from?.length ?: 0) > MAX_CHANGE_VALUE_LENGTH || (to?.length ?: 0) > MAX_CHANGE_VALUE_LENGTH
    return if (tooLong) FieldChange(path) else FieldChange(path, from = from, to = to)
}

private fun itemsChange(path: String, before: Leaf?, after: Leaf?): FieldChange? {
    val old = (before as? Leaf.Items)?.values.orEmpty()
    val new = (after as? Leaf.Items)?.values.orEmpty()
    val added = new.filterNot { it in old }
    val removed = old.filterNot { it in new }
    // A pure REORDER changes the document but moves no entry — nothing to tell,
    // and a valueless "Tags." entry would only puzzle the reader.
    return if (added.isEmpty() && removed.isEmpty()) null else listChange(path, added, removed)
}

/** What a list gained and lost, for a caller that knows it already. */
internal fun listChange(path: String, added: List<String>, removed: List<String>): FieldChange {
    val tooLong = added.sumOf { it.length + 1 } > MAX_CHANGE_VALUE_LENGTH ||
        removed.sumOf { it.length + 1 } > MAX_CHANGE_VALUE_LENGTH
    return if (tooLong) FieldChange(path) else FieldChange(path, added = added, removed = removed)
}
