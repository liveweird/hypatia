package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import io.r2dbc.spi.Row

/*
 * The results to check: which result of a flow between two columns lacks a classification that its source carries. The rule is in
 * `.claude/docs/catalog-model.md` "Results to check"; here it is said once, in SQL, for whoever reads it.
 */

/**
 * One pair of columns that the rule finds for one classification, as the data flows from the source to the result: to check, or, when
 * [exemptionId] names a decision that the result rightly lacks it, settled by that.
 */
internal data class CheckRow(val classificationId: UInt, val fromId: UInt, val toId: UInt, val exemptionId: UInt?)

/**
 * The results to check among the links between two columns that [narrow] holds for (one condition over `asset_links l`), for the
 * classification marks that [marks] holds for (one condition over `asset_classifications m`): one row for each classification and pair
 * of columns, with `classification_id`, `from_id`, `to_id`, `from_table_id`, `to_table_id` and `exemption_id`. A pair with an
 * `exemption_id` is one a person has decided about: the rule still finds it, and whoever reads keeps it apart from those to check.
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
            ") SELECT c.classification_id, c.from_id, c.to_id, c.from_table_id, c.to_table_id, e.id AS exemption_id " +
                "FROM carried c JOIN assets rt ON rt.id = c.to_table_id " +
                "LEFT JOIN lineage_exemptions e " +
                "ON e.to_id = c.to_id AND e.from_id = c.from_id AND e.classification_id = c.classification_id WHERE " +
                "NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = c.to_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = c.to_table_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = rt.schema_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "JOIN assets rr ON rr.id = x.asset_id AND rr.kind = 'DATABASE' " +
                "WHERE rr.database_id = rt.database_id AND x.classification_id = c.classification_id) " +
                "GROUP BY c.classification_id, c.from_id, c.to_id, c.from_table_id, c.to_table_id, e.id " +
                "HAVING bool_or(c.transformation IS DISTINCT FROM '${LinkTransformation.AGGREGATED.name}')",
        )
}

/**
 * The rule over the links [linkIds] alone and the classifications [classificationIds], at most one row past [limit], so that it is
 * known whether any was left out. A link that is not named is not judged, not even beside a named one of the same pair.
 */
internal fun checksOfLinksStatement(linkIds: Collection<UInt>, classificationIds: Collection<UInt>, limit: Int): SqlText =
    lineageCheckRule(
        narrow = { SqlText("l.id = ").bindAnyId(linkIds) },
        marks = { SqlText("m.classification_id = ").bindAnyId(classificationIds) },
    ).sql(" LIMIT ").bind(limit + 1L)

/** The rows of [checksOfLinksStatement], in the caller's transaction and in no particular order. */
internal suspend fun checksOfLinks(linkIds: Collection<UInt>, classificationIds: Collection<UInt>, limit: Int): List<CheckRow> =
    checksOfLinksStatement(linkIds, classificationIds, limit).rows { it.toCheckRow() }

/**
 * What the rule says of the flow from the column [fromId] to the column [toId] for one classification, in the caller's transaction;
 * null when there is nothing to check. A link is stored from the result to the source, so the result is its `source_id`.
 */
internal suspend fun checkOfFlow(fromId: UInt, toId: UInt, classificationId: UInt): CheckRow? =
    lineageCheckRule(
        narrow = { SqlText("l.source_id = ").bind(toId).sql(" AND l.target_id = ").bind(fromId) },
        marks = { SqlText("m.classification_id = ").bind(classificationId) },
    ).rows { it.toCheckRow() }.singleOrNull()

private fun Row.toCheckRow() = CheckRow(id("classification_id"), id("from_id"), id("to_id"), idOrNull("exemption_id"))
