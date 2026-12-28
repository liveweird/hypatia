package ch.nokillswit.query

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.ASSET_WITH_PARENTS
import ch.nokillswit.catalog.BY_PATH
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.classified
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.linkEndsSound
import ch.nokillswit.catalog.ownClassified
import ch.nokillswit.catalog.toadieReferenced
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.joined
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/*
 * The second half of the query language: a bound query as one SQL statement. Every node is an `assets` row, every single-step link a
 * row of `asset_links`, a variable-length link a bounded recursive walk and containment a comparison of the ids a row already
 * carries. All of them stand in one flat FROM list, so PostgreSQL picks the join order whatever order the query was written in. Text
 * from the query is only ever bound; the SQL around it comes from this file and `QueryVocabulary.kt`.
 *
 * A reach that hides databases (`catalog/Reach.kt`) answers as a catalog without them would: every node is in a database it sees, a
 * walk goes on only to assets it sees, and no condition that could be noticed is asked of a row it does not ([askedOfSeen]). For a
 * reach that sees every database each statement keeps the text it has without one.
 */

/** Selects the distinct ids (`id`) of the assets [query] returns to [reach], its LIMIT applied in path order. */
internal fun idsOf(query: BoundQuery, reach: Reach): SqlText {
    val ids = SqlText("SELECT DISTINCT r.id FROM ").add(query.block.from(reach))
        .sql(", LATERAL (VALUES ${query.returned.joinToString { "(${it.alias}.id)" }}) r(id) WHERE ")
        .add(query.block.conditions(reach))
    val limit = query.limit ?: return ids
    return SqlText("SELECT a.id FROM $ASSET_WITH_PARENTS WHERE a.id IN (").add(ids).sql(") ORDER BY $BY_PATH LIMIT ").bind(limit.toLong())
}

/** The FROM list. An `EXISTS` may bring nothing of its own: then a single empty row stands in. */
private fun BoundBlock.from(reach: Reach): SqlText {
    val items = nodes.map { SqlText("assets ${it.alias}") } + edges.filter { !it.contains }.map { source(it, reach) }
    if (items.isEmpty()) return SqlText("(SELECT 1) nothing")
    return items.drop(1).fold(SqlText().add(items.first())) { list, item -> list.sql(", ").add(item) }
}

private fun BoundBlock.conditions(reach: Reach): SqlText {
    val parts = nodes.map { it.isActive(reach) } + edges.map { SqlText(joins(it)) } + inline.map {
        SqlText(it.property.sql(it.node.alias)).sql(" = ").value(it.literal)
    } + where.map { condition(it, reach) }
    return parts.joined(" AND ")
}

/**
 * An asset of a database that is damaged is no node: it is not in the catalog (`catalog/DamagedDatabases.kt`). Nor, for [reach], is one
 * of a database it does not see. Every node of a query comes through here, named or not, inside an `EXISTS` or not.
 */
private fun BoundNode.isActive(reach: Reach): SqlText {
    val active = SqlText("$alias.state = 'ACTIVE' AND ${inSoundDatabase(alias)} AND $alias.kind IN (${kinds.joinToString { "'$it'" }})")
    reach.seen("$alias.database_id")?.let { active.sql(" AND ").add(it) }
    return active
}

// --- Relationships -----------------------------------------------------------------------------------------------------------------

/** Whether a walk along [edge] starts at its right end: it should start where the query leaves fewer assets to start from. */
private fun BoundBlock.startsAtRight(edge: BoundEdge): Boolean = weightOf(edge.right) > weightOf(edge.left)

private fun BoundBlock.weightOf(node: BoundNode): Int {
    if (node !in nodes) return Int.MAX_VALUE // from outside an EXISTS, so a single asset already
    val operands = where.flatMap { expr -> expr.walk().flatMap { it.operands() } }
    return 2 * inline.count { it.node === node } + operands.count { it is Operand.Property && scope[it.variable] === node }
}

private fun BoundBlock.source(edge: BoundEdge, reach: Reach): SqlText {
    val direction = edge.pattern.direction
    if (edge.pattern.range == null) return SqlText("(${edge.links(direction)}) ${edge.alias}")
    val reversed = startsAtRight(edge)
    val start = if (reversed) edge.right else edge.left
    val directed = if (reversed) direction.reversed() else direction
    val end = start.end()
    // A column has a few links, found one asset at a time through the indexes. A table stands for the links of all its columns,
    // so a few steps reach a large part of the catalog, and then one pass over the links in a join beats a lookup per table.
    val step = if (end == "id") "SELECT s.next, w.depth + 1 FROM walk w, LATERAL (${edge.steps(directed)}) s"
    else "SELECT s.to_$end, w.depth + 1 FROM walk w JOIN (${edge.links(directed)}) s ON s.from_$end = w.id"
    // (asset, depth) pairs are distinct, so a cycle costs at most one round per step and never loops.
    val walk = SqlText("LATERAL (WITH RECURSIVE walk(id, depth) AS (SELECT ${start.alias}.id, 0 UNION $step WHERE ")
    // The walk starts at a node, which is seen, and goes on only to assets that are: no path runs through a hidden one.
    reach.seenAsset(if (end == "id") "s.next" else "s.to_$end")?.let { walk.add(it).sql(" AND ") }
    return walk.sql("w.depth < ${edge.hops.last}) SELECT DISTINCT walk.id FROM walk WHERE walk.depth >= ${edge.hops.first}) ")
        .sql("${edge.alias}(id)")
}

private fun EdgeDirection.reversed() = when (this) {
    EdgeDirection.OUT -> EdgeDirection.IN
    EdgeDirection.IN -> EdgeDirection.OUT
    EdgeDirection.UNDIRECTED -> EdgeDirection.UNDIRECTED
}

/** Which of a link's two ids a node compares with: a table stands for its columns. */
private fun BoundNode.end() = if (kinds.single() == AssetKind.TABLE) "table_id" else "id"

/** The kinds of [BoundEdge.links] read from a link's source to its target, and from its target to its source, along [direction]. */
private fun BoundEdge.readings(direction: EdgeDirection): Pair<List<LinkKind>, List<LinkKind>> =
    links.filter { direction != EdgeDirection.IN || it == LinkKind.DUPLICATES } to
        links.filter { direction != EdgeDirection.OUT || it == LinkKind.DUPLICATES }

/** The links of one relationship read from left (`from_`) to right (`to_`); a link without a direction is there both ways. */
private fun BoundEdge.links(direction: EdgeDirection): String {
    fun read(kinds: List<LinkKind>, from: String, to: String) =
        "SELECT l.provenance, l.transformation, l.constraint_name, l.note, l.${from}_id AS from_id, l.${from}_table_id AS from_table_id, " +
            "l.${to}_id AS to_id, l.${to}_table_id AS to_table_id FROM asset_links l " +
            "WHERE l.active AND ${linkEndsSound("l")} AND l.kind IN (${kinds.joinToString { "'$it'" }})"
    val (forward, backward) = readings(direction)
    return listOfNotNull(
        forward.takeIf { it.isNotEmpty() }?.let { read(it, "source", "target") },
        backward.takeIf { it.isNotEmpty() }?.let { read(it, "target", "source") },
    ).joinToString(" UNION ALL ")
}

/**
 * The assets (`next`) one step of a walk over columns leads to from the walk's current asset `w.id`, as the body of a `LATERAL`: the
 * same links as [links], but each branch asks for the current asset itself, so PostgreSQL reads its few links through an index. A
 * join with all of [links] would read and hash every link in every round, whatever the walk has reached so far.
 */
private fun BoundEdge.steps(direction: EdgeDirection): String {
    fun step(kinds: List<LinkKind>, from: String, to: String) =
        "SELECT l.${to}_id AS next FROM asset_links l " +
            "WHERE l.active AND ${linkEndsSound("l")} AND l.kind IN (${kinds.joinToString { "'$it'" }}) AND l.${from}_id = w.id"
    val (forward, backward) = readings(direction)
    return listOfNotNull(
        forward.takeIf { it.isNotEmpty() }?.let { step(it, "source", "target") },
        backward.takeIf { it.isNotEmpty() }?.let { step(it, "target", "source") },
    ).joinToString(" UNION ALL ")
}

private fun BoundBlock.joins(edge: BoundEdge): String = with(edge) {
    when {
        contains -> containment()
        pattern.range == null -> "$alias.from_${left.end()} = ${left.alias}.id AND $alias.to_${right.end()} = ${right.alias}.id"
        else -> "$alias.id = ${(if (startsAtRight(edge)) left else right).alias}.id"
    }
}

/** One comparison per pair of kinds the two ends can be: an asset carries the ids of everything above it. */
private fun BoundEdge.containment(): String {
    fun inside(upper: BoundNode, lower: BoundNode): List<String> = upper.kinds.flatMap { up ->
        lower.kinds.filter { it.ordinal - up.ordinal in hops }.map { down ->
            val ids = when {
                up == down -> "${upper.alias}.id = ${lower.alias}.id"
                up == AssetKind.DATABASE -> "${lower.alias}.database_id = ${upper.alias}.database_id"
                up == AssetKind.SCHEMA -> "${lower.alias}.schema_id = ${upper.alias}.id"
                else -> "${lower.alias}.table_id = ${upper.alias}.id"
            }
            "$ids AND ${upper.alias}.kind = '$up' AND ${lower.alias}.kind = '$down'"
        }
    }
    val pairs = when (pattern.direction) {
        EdgeDirection.OUT -> inside(left, right)
        EdgeDirection.IN -> inside(right, left)
        EdgeDirection.UNDIRECTED -> inside(left, right) + inside(right, left)
    }
    return pairs.distinct().joinToString(" OR ") { "($it)" }
}

// --- Conditions --------------------------------------------------------------------------------------------------------------------

private fun BoundBlock.condition(expr: Expr, reach: Reach): SqlText = when (expr) {
    is Expr.And -> listOf(condition(expr.left, reach), condition(expr.right, reach)).joined(" AND ")
    is Expr.Or -> listOf(condition(expr.left, reach), condition(expr.right, reach)).joined(" OR ")
    is Expr.Not -> SqlText("NOT (").add(condition(expr.operand, reach)).sql(")")
    is Expr.Compare -> operand(expr.left).sql(" ${expr.op.sql} ").add(operand(expr.right))
    is Expr.In -> askedOfSeen(expr, membership(expr), reach)
    is Expr.StringOp -> askedOfSeen(expr, stringCondition(expr, reach), reach)
    is Expr.IsNull -> askedOfSeen(expr, nullCondition(expr), reach)
    is Expr.Truthy -> operand(expr.operand)
    is Expr.Exists -> exists.getValue(expr).let { block ->
        SqlText("EXISTS (SELECT 1 FROM ").add(block.from(reach)).sql(" WHERE ").add(block.conditions(reach)).sql(")")
    }
}

/**
 * [condition] (what [expr] compiled to), for a reach that hides databases asked only of rows it sees, when asking it of a hidden one
 * could be noticed. PostgreSQL orders the conditions on a row by what it takes them to cost, and would ask a regular expression, which
 * it takes for cheap, before it looked at the row's database: the time a pattern that backtracks takes would then tell what a hidden
 * name holds. CASE fixes the order, and keeps the planner from trying the pattern on its statistics of the column.
 *
 * Asked this way: every text operator, whose time depends on the text it reads, and whatever reads a list of values, whose stored
 * JSON is cast and could fail on a hidden row. Equality, ranges, `IN` and `IS NULL` of a plain value cannot fail and tell next to
 * nothing by their time; they stay bare, so that indexes and hash joins still serve them.
 */
private fun BoundBlock.askedOfSeen(expr: Expr, condition: SqlText, reach: Reach): SqlText {
    if (reach.seesEverything) return condition
    val read = expr.operands().filterIsInstance<Operand.Property>()
    if (expr !is Expr.StringOp && read.none { propertyOf(it).second.items != null }) return condition
    val seen = read.map { scope.getValue(it.variable) }.distinct().mapNotNull { seenRow(it, reach) }
    return if (seen.isEmpty()) condition else onlyWhen(seen.joined(" AND "), condition)
}

/** The row [bound] stands for is one that is seen; a link's is when it joins its two nodes and both of them are. */
private fun BoundBlock.seenRow(bound: Bound, reach: Reach): SqlText? = when (bound) {
    is BoundNode -> reach.seen("${bound.alias}.database_id")
    is BoundEdge -> listOfNotNull(seenRow(bound.left, reach), seenRow(bound.right, reach), SqlText(joins(bound))).joined(" AND ")
}

/** [then] is not asked of a row unless [seen] holds; NULL for one it does not, which no result has anyway. */
private fun onlyWhen(seen: SqlText, then: SqlText) = SqlText("CASE WHEN ").add(seen).sql(" THEN ").add(then).sql(" END")

private fun BoundBlock.propertyOf(operand: Operand.Property): Pair<String, QueryProperty> {
    val bound = scope.getValue(operand.variable)
    val property = if (bound is BoundNode) property(bound.kinds, operand.key) else LINK_PROPERTIES.first { it.name == operand.key }
    return bound.alias to checkNotNull(property)
}

private fun BoundBlock.operand(operand: Operand): SqlText = when (operand) {
    is Operand.Value -> SqlText().value(operand.literal)
    is Operand.Property -> propertyOf(operand).let { (alias, property) -> SqlText("(${property.sql(alias)})") }
}

private fun SqlText.value(literal: Literal): SqlText {
    val value = literal.value as JsonPrimitive
    return when {
        value.isString -> bind(value.content)
        value.content == "true" || value.content == "false" -> bind(value.content.toBooleanStrict())
        else -> bindNumber(value.content)
    }
}

private fun BoundBlock.membership(expr: Expr.In): SqlText {
    val right = expr.right
    if (right is Operand.Property) {
        return anyItem(right) { item, folded ->
            if (folded) SqlText("LOWER(").add(item).sql(") = LOWER(").add(operand(expr.left)).sql(")")
            else item.sql(" = ").add(operand(expr.left))
        }
    }
    val items = ((right as Operand.Value).literal.value as JsonArray).map { it as JsonPrimitive }
    return when {
        items.isEmpty() -> SqlText("FALSE")
        items.first().isString -> operand(expr.left).sql(" = ").bindAnyText(items.map { it.content })
        else -> items.map { item -> operand(expr.left).sql(" = ").bindNumber(item.content) }.joined(" OR ")
    }
}

/**
 * Whether [matching] is true of any item of [list]: given the item's text and whether the list ignores case (the references to
 * Toadie do, as the catalog's own comparison of them does: `LOWER` in PostgreSQL), which [matching] has to honour.
 */
private fun BoundBlock.anyItem(list: Operand.Property, matching: (item: SqlText, folded: Boolean) -> SqlText): SqlText {
    val (alias, property) = propertyOf(list)
    fun ofKey() = matching(SqlText("c.key"), false)
    return when {
        property.toadie != null -> toadieReferenced(alias, property.toadie) { matching(it, true) }
        property.items != null ->
            SqlText("EXISTS (SELECT 1 FROM ${property.items(alias)} WHERE ").add(matching(SqlText("v.item"), false)).sql(")")
        property.name == OWN_CLASSIFICATIONS -> SqlText("$alias.id IN (").add(ownClassified(::ofKey)).sql(")")
        else -> classified(alias, ::ofKey)
    }
}

/** A list is null when nothing is in it. */
private fun BoundBlock.nullCondition(expr: Expr.IsNull): SqlText {
    val operand = expr.operand as Operand.Property
    val (alias, property) = propertyOf(operand)
    if (property.type == PropertyType.LIST) {
        // Whether there is a reference at all asks nothing of its names, so one whose name another entity took counts too.
        val any = property.toadie?.let { toadieReferenced(alias, it) } ?: anyItem(operand) { _, _ -> SqlText("TRUE") }
        return if (expr.negated) any else SqlText("NOT (").add(any).sql(")")
    }
    return operand(operand).sql(if (expr.negated) " IS NOT NULL" else " IS NULL")
}

private fun BoundBlock.stringCondition(expr: Expr.StringOp, reach: Reach): SqlText {
    val left = expr.left
    if (left is Operand.Property && propertyOf(left).second.type == PropertyType.LIST) {
        return anyItemText(left, expr, reach)
    }
    return matches(operand(left), expr, folded = false)
}

/**
 * A text operator over the items of [list]. Two of the lists are looked through beyond the rows the query asks about, so that a reach
 * that hides databases has to be heeded inside: every reference to Toadie is read, whosever it is, and a classification's key once for
 * every asset that carries it.
 */
private fun BoundBlock.anyItemText(list: Operand.Property, expr: Expr.StringOp, reach: Reach): SqlText {
    val property = propertyOf(list).second
    fun plain() = anyItem(list) { item, folded -> matches(item, expr, folded) }
    return when {
        reach.seesEverything || property.items != null -> plain()
        property.toadie != null -> anyItem(list) { item, folded ->
            val match = matches(item, expr, folded)
            reach.seenAsset("x.asset_id")?.let { onlyWhen(it, match) } ?: match
        }
        // The keys are the registry's, which everybody reads. A pattern is matched once a key, in the registry alone, so that one that
        // backtracks does not cost its time over again for each hidden asset that carries the key. All carriers are still read, here as
        // by `IN` and the other operators: how long that takes grows with how many hidden assets carry a key that was written out.
        expr.op == StringOperator.MATCHES -> anyItem(list) { _, _ ->
            SqlText("c.id = ANY(ARRAY(SELECT y.id FROM classifications y WHERE ")
                .add(matches(SqlText("y.key"), expr, folded = false)).sql("))")
        }
        else -> plain()
    }
}

private fun BoundBlock.matches(text: SqlText, expr: Expr.StringOp, folded: Boolean): SqlText {
    fun part() = operand(expr.right)
    // Without case: both sides through LOWER, in PostgreSQL. A regular expression is not lowered (that would change `\D` into `\d`):
    // it is matched by the operator that ignores case.
    fun lowered(inner: SqlText) = if (folded) SqlText("LOWER(").add(inner).sql(")") else inner
    return when (expr.op) {
        StringOperator.CONTAINS -> SqlText("strpos(").add(lowered(text)).sql(", ").add(lowered(part())).sql(") > 0")
        StringOperator.STARTS_WITH -> SqlText("starts_with(").add(lowered(text)).sql(", ").add(lowered(part())).sql(")")
        StringOperator.ENDS_WITH ->
            SqlText("right(").add(lowered(text)).sql(", length(").add(lowered(part())).sql(")) = ").add(lowered(part()))
        StringOperator.MATCHES -> {
            val regex = RegexPattern.of(expr)
            text.sql(if (folded) " ~* " else regex.operator).bind(regex.pattern)
        }
    }
}

/** A `=~` pattern as PostgreSQL takes it: matching the whole text, `(?i)` at its start turned into the operator that ignores case. */
internal class RegexPattern private constructor(val pattern: String, ignoreCase: Boolean, val span: Span) {
    val operator = if (ignoreCase) " ~* " else " ~ "

    companion object {
        private const val IGNORE_CASE = "(?i)"

        fun of(expr: Expr.StringOp): RegexPattern {
            val literal = (expr.right as Operand.Value).literal
            val text = (literal.value as JsonPrimitive).content
            return RegexPattern("^(?:${text.removePrefix(IGNORE_CASE)})$", text.startsWith(IGNORE_CASE), literal.span)
        }

        /** Every pattern in [block] and the blocks inside it. */
        fun allIn(block: BoundBlock): List<RegexPattern> = block.where.flatMap { expr ->
            expr.walk().filterIsInstance<Expr.StringOp>().filter { it.op == StringOperator.MATCHES }.map(::of).toList()
        } + block.exists.values.flatMap(::allIn)
    }
}
