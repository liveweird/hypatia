package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id

/*
 * The results to check: which result of a flow between two columns lacks a classification that its source carries. The rule is in
 * `.claude/docs/catalog-model.md` "Results to check"; here it is said once, in SQL, for whoever reads it.
 */

/** One result to check for one classification: a pair of columns as the data flows, from the source to the result. */
internal data class CheckRow(val classificationId: UInt, val fromId: UInt, val toId: UInt)

/**
 * The results to check among the links between two columns that [narrow] holds for (one condition over `asset_links l`), for the
 * classification marks that [marks] holds for (one condition over `asset_classifications m`): one row for each classification and pair
 * of columns, with `classification_id`, `from_id`, `to_id`, `from_table_id` and `to_table_id`.
 *
 * The source carries a mark through one of four equality joins (itself, its table, its schema, its database) and the result lacks it
 * through four `NOT EXISTS` of their own, never one `OR` or `IN` over the levels: so PostgreSQL can start from the marks or from the
 * links, whichever is fewer, and can join the result's side instead of asking about every row.
 */
internal fun lineageCheckRule(narrow: () -> SqlText, marks: () -> SqlText = { SqlText("TRUE") }): SqlText {
    /** The column links a source carries its mark `m` to; [joins] leads from the mark to the link `l`. */
    fun carried(joins: String) = SqlText(
        "SELECT m.classification_id, l.target_id AS from_id, l.source_id AS to_id, l.target_table_id AS from_table_id, " +
            "l.source_table_id AS to_table_id, l.transformation FROM asset_classifications m $joins " +
            "WHERE ${lineageLink("l", probed = false)} AND l.source_id <> l.source_table_id AND (",
    ).add(narrow()).sql(") AND (").add(marks()).sql(")")

    return SqlText("WITH carried AS (")
        // On the source column, on its table, on its schema and on its database.
        .add(carried("JOIN asset_links l ON l.target_id = m.asset_id"))
        .sql(" UNION ALL ")
        .add(carried("JOIN asset_links l ON l.target_table_id = m.asset_id"))
        .sql(" UNION ALL ")
        .add(carried("JOIN assets t ON t.schema_id = m.asset_id AND t.kind = 'TABLE' JOIN asset_links l ON l.target_table_id = t.id"))
        .sql(" UNION ALL ")
        .add(
            carried(
                "JOIN assets r ON r.id = m.asset_id AND r.kind = 'DATABASE' " +
                    "JOIN assets t ON t.database_id = r.database_id AND t.kind = 'TABLE' JOIN asset_links l ON l.target_table_id = t.id",
            ),
        )
        .sql(
            ") SELECT c.classification_id, c.from_id, c.to_id, c.from_table_id, c.to_table_id " +
                "FROM carried c JOIN assets rt ON rt.id = c.to_table_id WHERE " +
                "NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = c.to_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = c.to_table_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = rt.schema_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "JOIN assets rr ON rr.id = x.asset_id AND rr.kind = 'DATABASE' " +
                "WHERE rr.database_id = rt.database_id AND x.classification_id = c.classification_id) " +
                "GROUP BY c.classification_id, c.from_id, c.to_id, c.from_table_id, c.to_table_id " +
                "HAVING bool_or(c.transformation IS DISTINCT FROM '${LinkTransformation.AGGREGATED.name}')",
        )
}

/**
 * The rule over the links [linkIds] alone, at most one row past [limit], so that it is known whether any was left out. A link that is
 * not named is not judged, not even beside a named one of the same pair.
 */
internal fun checksOfLinksStatement(linkIds: Collection<UInt>, limit: Int): SqlText =
    lineageCheckRule(narrow = { SqlText("l.id = ").bindAnyId(linkIds) }).sql(" LIMIT ").bind(limit + 1L)

/** The rows of [checksOfLinksStatement], in the caller's transaction and in no particular order. */
internal suspend fun checksOfLinks(linkIds: Collection<UInt>, limit: Int): List<CheckRow> =
    checksOfLinksStatement(linkIds, limit).rows { CheckRow(it.id("classification_id"), it.id("from_id"), it.id("to_id")) }
