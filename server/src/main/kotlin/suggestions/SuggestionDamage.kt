package ch.nokillswit.suggestions

import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.db.noticeDamaged

/*
 * A suggestion is content: what an agent proposed, as the row says it. Where one of its names (kind, action, origin, link kind,
 * transformation, kind of a reference to Toadie) is none of ours, it cannot be said what was proposed, so it is left out of every
 * list, count and approval, as a database that cannot be told is (`catalog/DamagedDatabases.kt`), and never read as a proposal to
 * clear a field. A person can still reject it, which is the way out of a row nobody can read. `status` carries a CHECK, so it is not
 * asked.
 */

/** SQL: the suggestion [sg] is made of names of ours. */
internal fun soundSuggestion(sg: String): String =
    "(${known<SuggestionKind>("$sg.kind")} AND ${known<SuggestionAction>("$sg.action")} AND " +
        "${known<DataOrigin>("$sg.origin", nullable = true)} AND ${known<LinkKind>("$sg.link_kind", nullable = true)} AND " +
        "${known<LinkTransformation>("$sg.transformation", nullable = true)} AND " +
        "${known<ToadieReferenceKind>("$sg.toadie_kind", nullable = true)})"

/** Names the suggestions that are left out, in the log, each once. */
internal suspend fun noticeDamagedSuggestions() =
    noticeDamaged("suggestions", "Suggestion", "suggestions", "content", "NOT ${soundSuggestion("t")}")
