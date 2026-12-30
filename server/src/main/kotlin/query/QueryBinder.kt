package ch.nokillswit.query

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.Reach
import java.util.IdentityHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** What a variable stands for. */
internal sealed interface Bound {
    val alias: String
}

/** A node of the query. [kinds] is what it may be, narrowed by its labels and by the relationships it takes part in. */
internal class BoundNode(override val alias: String, val name: String?, var kinds: Set<AssetKind>, val span: Span) : Bound

internal class BoundEdge(
    override val alias: String,
    val left: BoundNode,
    val right: BoundNode,
    /** The link kinds it may be; empty for containment. */
    val links: List<LinkKind>,
    val pattern: EdgePattern,
) : Bound {
    val contains: Boolean get() = links.isEmpty()
    val hops: IntRange get() = pattern.range ?: 1..1
}

/**
 * `MATCH … WHERE …` as a whole, or one `EXISTS { … }`: the [nodes] it introduces, its [edges] and its conditions. Without [teams] its
 * lists of entities of Toadie hold no team and no person.
 */
internal class BoundBlock(
    val scope: Map<String, Bound>,
    val nodes: List<BoundNode>,
    val edges: List<BoundEdge>,
    val inline: List<InlineCondition>,
    val where: List<Expr>,
    val exists: Map<Expr.Exists, BoundBlock>,
    val teams: Boolean,
)

internal class InlineCondition(val node: BoundNode, val property: QueryProperty, val literal: Literal)

internal class BoundQuery(val block: BoundBlock, val returned: List<BoundNode>, val limit: Int?)

/**
 * Gives a parsed query its meaning: which variable is which kind of asset, which link a relationship is, whether every property
 * exists and every comparison makes sense. Reports everything it finds wrong, in source order; [bind] answers null then. A [reach]
 * that hides databases is refused what would tell it more than it may know, by the text of the query alone.
 */
internal class QueryBinder(
    private val classificationKeys: List<String>,
    private val ownerKeys: List<String>,
    private val teams: Boolean,
    private val reach: Reach,
) {
    private val found = mutableListOf<QueryDiagnostic>()
    private var aliases = 0

    val diagnostics: List<QueryDiagnostic>
        get() = found.distinct().sortedWith(compareBy({ it.line ?: 0 }, { it.column ?: 0 }))

    fun bind(query: Query): BoundQuery? {
        checkCaps(query)
        val block = bindBlock(query.matches.flatMap { it.patterns }, query.matches.mapNotNull { it.where }, emptyMap())
        val returned = bindReturns(query.returns, block)
        return BoundQuery(block, returned, query.limit).takeIf { found.isEmpty() }
    }

    private fun report(code: QueryCode, span: Span?, message: String) {
        found += code.at(span, message)
    }

    private fun checkCaps(query: Query) {
        val patterns = query.matches.flatMap { clause -> clause.patterns + clause.where?.patterns().orEmpty() }
        if (patterns.sumOf { it.nodes.size } > MAX_QUERY_NODE_PATTERNS) {
            report(QueryCode.TOO_MANY_PATTERNS, null, "The query has more than $MAX_QUERY_NODE_PATTERNS nodes")
        }
        val names = patterns.flatMapTo(mutableSetOf()) { p -> p.nodes.mapNotNull { it.variable } + p.edges.mapNotNull { it.variable } }
        if (names.size > MAX_QUERY_VARIABLES) {
            report(QueryCode.TOO_MANY_VARIABLES, null, "The query has more than $MAX_QUERY_VARIABLES variables")
        }
    }

    private fun Expr.patterns(): List<Pattern> =
        walk().filterIsInstance<Expr.Exists>().flatMap { it.patterns + it.where?.patterns().orEmpty() }.toList()

    private fun bindBlock(patterns: List<Pattern>, where: List<Expr>, outer: Map<String, Bound>): BoundBlock {
        val scope = LinkedHashMap(outer)
        val nodes = mutableListOf<BoundNode>()
        val edges = mutableListOf<BoundEdge>()
        val mentions = mutableListOf<Pair<NodePattern, BoundNode>>()
        patterns.forEach { pattern ->
            val ends = pattern.nodes.map { node ->
                bindNode(node, scope, outer, nodes).also { mentions += node to it }
            }
            pattern.edges.forEachIndexed { index, edge -> bindEdge(edge, ends[index], ends[index + 1], scope)?.let { edges += it } }
        }
        narrow(edges, nodes.toSet())
        val inline = mentions.flatMap { (pattern, node) -> bindInline(pattern, node) }
        checkConnected(patterns, where, outer)
        val exists = IdentityHashMap<Expr.Exists, BoundBlock>()
        where.forEach { checkExpression(it, scope, exists) }
        return BoundBlock(scope, nodes, edges, inline, where, exists, teams)
    }

    // --- Patterns -------------------------------------------------------------------------------------------------------------------

    private fun bindNode(
        pattern: NodePattern,
        scope: MutableMap<String, Bound>,
        outer: Map<String, Bound>,
        nodes: MutableList<BoundNode>,
    ): BoundNode {
        val labels = pattern.labels.mapNotNullTo(linkedSetOf()) { label ->
            kindOf(label).also {
                if (it == null) report(QueryCode.UNKNOWN_LABEL, pattern.span, "Unknown label `$label`${didYouMean(label, LABELS)}")
            }
        }
        val kinds = labels.ifEmpty { AssetKind.entries.toSet() }
        when (val known = pattern.variable?.let(scope::get)) {
            is BoundNode -> {
                val common = known.kinds intersect kinds
                // An outer variable keeps its kinds whatever an EXISTS block says about it: the block only tests it.
                val conflict = if (outer.containsKey(pattern.variable)) common != known.kinds else common.isEmpty()
                if (conflict) {
                    val message = "`${known.name}` is already ${known.kinds.joinToString(" or ") { ":${label(it)}" }}"
                    report(QueryCode.DUPLICATE_VARIABLE, pattern.span, message)
                } else {
                    known.kinds = common
                }
                return known
            }
            is BoundEdge -> report(QueryCode.DUPLICATE_VARIABLE, pattern.span, "`${pattern.variable}` already names a relationship")
            null -> Unit
        }
        val node = BoundNode("n${aliases++}", pattern.variable, kinds, pattern.span)
        nodes += node
        if (pattern.variable != null) scope.putIfAbsent(pattern.variable, node)
        return node
    }

    private fun bindEdge(pattern: EdgePattern, left: BoundNode, right: BoundNode, scope: MutableMap<String, Bound>): BoundEdge? {
        if (pattern.types.isEmpty()) {
            report(QueryCode.UNSUPPORTED, pattern.span, "Name the relationship: ${RELATIONSHIPS.joinToString { "[:$it]" }}")
            return null
        }
        val types = pattern.types.mapNotNull { type ->
            RELATIONSHIPS.firstOrNull { it.equals(type, ignoreCase = true) }.also {
                if (it == null) {
                    val hint = didYouMean(type, RELATIONSHIPS)
                    report(QueryCode.UNKNOWN_RELATIONSHIP, pattern.span, "Unknown relationship `$type`$hint")
                }
            }
        }.distinct()
        if (types.size < pattern.types.distinctBy { it.uppercase() }.size) return null
        if (HAS in types && types.size > 1) {
            report(QueryCode.UNSUPPORTED, pattern.span, "[:$HAS] cannot be an alternative to the other relationships")
            return null
        }
        val links = types.filter { it != HAS }.map(LinkKind::valueOf)
        val edge = BoundEdge("e${aliases++}", left, right, links, pattern)
        if (pattern.variable != null) {
            if (scope.putIfAbsent(pattern.variable, edge) != null) {
                report(QueryCode.DUPLICATE_VARIABLE, pattern.span, "`${pattern.variable}` is already in use")
            }
        }
        return edge
    }

    /** Which kinds can stand at the two ends of an edge, as pairs of left and right. */
    private fun BoundEdge.possible(): List<Pair<AssetKind, AssetKind>> =
        left.kinds.flatMap { a -> right.kinds.map { b -> a to b } }.filter { (a, b) -> fits(a, b) }

    private fun BoundEdge.fits(a: AssetKind, b: AssetKind): Boolean {
        if (!contains) return a >= AssetKind.TABLE && b >= AssetKind.TABLE && (pattern.range == null || a == b)
        val down = b.ordinal - a.ordinal in hops
        val up = a.ordinal - b.ordinal in hops
        return when (pattern.direction) {
            EdgeDirection.OUT -> down
            EdgeDirection.IN -> up
            EdgeDirection.UNDIRECTED -> down || up
        }
    }

    /** Narrows the kinds of this block's [own] nodes until no edge can narrow them further, then reports what is left open. */
    private fun narrow(edges: List<BoundEdge>, own: Set<BoundNode>) {
        do {
            var changed = false
            edges.forEach { edge ->
                val possible = edge.possible()
                if (possible.isEmpty()) return@forEach
                listOf(edge.left to possible.mapTo(linkedSetOf()) { it.first }, edge.right to possible.mapTo(linkedSetOf()) { it.second })
                    .filter { (node, kinds) -> node in own && kinds != node.kinds }
                    .forEach { (node, kinds) ->
                        node.kinds = kinds
                        changed = true
                    }
            }
        } while (changed)
        edges.forEach(::checkEnds)
    }

    private fun checkEnds(edge: BoundEdge) {
        if (edge.possible().isEmpty()) {
            val message = if (edge.contains) {
                "Nothing fits: a database has schemas, a schema has tables, a table has columns; [:HAS*] skips levels"
            } else {
                // A chain goes on from where it arrived, so it cannot change between the two halfway.
                val chain = if (edge.hops.last > 1) ", and a chain only runs from table to table or from column to column" else ""
                "Nothing fits: ${edge.links.joinToString(" and ")} connects tables and columns only$chain"
            }
            report(QueryCode.KIND_MISMATCH, edge.pattern.span, message)
            return
        }
        if (edge.contains) return
        listOf(edge.left, edge.right).filter { it.kinds.size > 1 }.forEach { node ->
            val name = node.name?.let { "`$it`" } ?: "this node"
            report(QueryCode.AMBIGUOUS_KIND, node.span, "Say whether $name is a :Table or a :Column")
        }
    }

    private fun bindInline(pattern: NodePattern, node: BoundNode): List<InlineCondition> = pattern.properties.mapNotNull { (key, literal) ->
        val property = findProperty(node, key, pattern.span) ?: return@mapNotNull null
        when {
            property.type == PropertyType.LIST ->
                report(QueryCode.TYPE_MISMATCH, pattern.span, "`$key` is a list: write 'key' IN ${node.name ?: "n"}.$key")
            literal.value is JsonNull -> report(QueryCode.TYPE_MISMATCH, literal.span, "Nothing equals null: use IS NULL")
            typeOf(literal.value) != property.type -> reportTypes(literal.span, property.type, typeOf(literal.value))
            else -> {
                checkValue(property, literal.value, literal.span)
                return@mapNotNull InlineCondition(node, property, literal)
            }
        }
        null
    }

    /**
     * Patterns have to hang together: by a shared variable, or by an equality between properties in the WHERE (which is a join).
     * Anything else would pair every match of one with every match of the other.
     */
    private fun checkConnected(patterns: List<Pattern>, where: List<Expr>, outer: Map<String, Bound>) {
        var groups: List<Set<Any>> = patterns.map { pattern ->
            pattern.nodes.mapTo(mutableSetOf<Any>()) { node -> node.variable?.let { if (it in outer) OUTER else it } ?: node }
        }
        if (outer.isNotEmpty()) groups = groups + setOf<Set<Any>>(setOf(OUTER))
        val joins = where.flatMap(::conjuncts).filterIsInstance<Expr.Compare>().filter { it.op == ComparisonOp.EQUAL }
            .map { it.operands().filterIsInstance<Operand.Property>() }
            .map { ends -> ends.map { if (it.variable in outer) OUTER else it.variable } }
            .filter { it.size == 2 }.map { it.toSet() }
        do {
            val before = groups.size
            groups = groups.fold(emptyList()) { merged, group -> merge(merged, group, joins) }
        } while (groups.size < before)
        if (groups.size > 1) {
            val message = "Nothing connects these patterns: share a variable, or compare two properties with ="
            report(QueryCode.DISCONNECTED_PATTERN, patterns.last().span, message)
        }
    }

    private fun merge(groups: List<Set<Any>>, group: Set<Any>, joins: List<Set<Any>>): List<Set<Any>> {
        val reach = group + joins.filter { join -> join.any(group::contains) }.flatten()
        val (touching, others) = groups.partition { other -> other.any(reach::contains) }
        return others.plusElement(touching.fold(reach) { all, other -> all + other })
    }

    private fun conjuncts(expr: Expr): List<Expr> =
        if (expr is Expr.And) conjuncts(expr.left) + conjuncts(expr.right) else listOf(expr)

    // --- Conditions ----------------------------------------------------------------------------------------------------------------

    private fun checkExpression(expr: Expr, scope: Map<String, Bound>, exists: MutableMap<Expr.Exists, BoundBlock>) {
        when (expr) {
            is Expr.Compare -> checkCompare(expr, scope)
            is Expr.In -> checkIn(expr, scope)
            is Expr.StringOp -> checkStringOp(expr, scope)
            is Expr.IsNull -> if (expr.operand is Operand.Value) {
                report(QueryCode.TYPE_MISMATCH, expr.span, "IS NULL asks about a property")
            } else {
                resolve(expr.operand, scope)
            }
            is Expr.Truthy -> resolve(expr.operand, scope)?.let { operand ->
                if (operand.type != PropertyType.BOOLEAN) reportTypes(expr.span, PropertyType.BOOLEAN, operand.type)
            }
            is Expr.Exists -> exists[expr] = bindBlock(expr.patterns, listOfNotNull(expr.where), scope)
            is Expr.And, is Expr.Or, is Expr.Not -> expr.children().forEach { checkExpression(it, scope, exists) }
        }
    }

    /** An operand's type, with the property behind it. A [type] of null is a literal `null`. */
    private class Typed(val type: PropertyType?, val property: QueryProperty?)

    private fun resolve(operand: Operand, scope: Map<String, Bound>): Typed? = when (operand) {
        is Operand.Value -> Typed(typeOf(operand.literal.value), null)
        is Operand.Property -> when (val bound = scope[operand.variable]) {
            null -> null.also {
                val hint = didYouMean(operand.variable, scope.keys)
                report(QueryCode.UNKNOWN_VARIABLE, operand.span, "Unknown variable `${operand.variable}`$hint")
            }
            is BoundNode -> findProperty(bound, operand.key, operand.span)
            is BoundEdge -> findLinkProperty(bound, operand)
        }?.let { Typed(it.type, it) }
    }

    private fun findProperty(node: BoundNode, key: String, span: Span): QueryProperty? =
        property(node.kinds, key).also {
            if (it == null) {
                val known = propertyNames(node.kinds)
                val kinds = node.kinds.joinToString(" or ") { kind -> ":${label(kind)}" }
                report(QueryCode.UNKNOWN_PROPERTY, span, "$kinds has no property `$key`${didYouMean(key, known)}")
            }
        }

    private fun findLinkProperty(edge: BoundEdge, operand: Operand.Property): QueryProperty? {
        val name = operand.variable
        val message = when {
            edge.contains -> "[:$HAS] has no properties"
            edge.pattern.range != null -> "`$name` spans several links: only a single step has properties"
            else -> null
        }
        if (message != null) {
            report(QueryCode.RELATIONSHIP_VARIABLE, operand.span, message)
            return null
        }
        return LINK_PROPERTIES.firstOrNull { it.name == operand.key }.also {
            if (it == null) {
                val hint = didYouMean(operand.key, LINK_PROPERTIES.map { property -> property.name })
                report(QueryCode.UNKNOWN_PROPERTY, operand.span, "A relationship has no property `${operand.key}`$hint")
            }
        }
    }

    private fun checkCompare(expr: Expr.Compare, scope: Map<String, Bound>) {
        val left = resolve(expr.left, scope)
        val right = resolve(expr.right, scope)
        if (left == null || right == null) return
        val ordered = expr.op != ComparisonOp.EQUAL && expr.op != ComparisonOp.NOT_EQUAL
        when {
            left.type == null || right.type == null ->
                report(QueryCode.TYPE_MISMATCH, expr.span, "A comparison with null is never true: use IS NULL or IS NOT NULL")
            left.type == PropertyType.LIST || right.type == PropertyType.LIST ->
                report(QueryCode.TYPE_MISMATCH, expr.span, "A list cannot be compared: write 'key' IN list, or list STARTS WITH 'key'")
            left.type != right.type -> reportTypes(expr.span, left.type, right.type)
            ordered && left.type == PropertyType.BOOLEAN ->
                report(QueryCode.TYPE_MISMATCH, expr.span, "${expr.op.sql} compares numbers or text")
            else -> {
                // An owner's key is text with an order, so a range may start at a key nobody has.
                fun check(property: QueryProperty?, value: Operand.Value) {
                    if (!ordered || property?.ofOwners != true) checkValue(property, value.literal.value, value.span)
                }
                (expr.right as? Operand.Value)?.let { check(left.property, it) }
                (expr.left as? Operand.Value)?.let { check(right.property, it) }
            }
        }
    }

    private fun checkIn(expr: Expr.In, scope: Map<String, Bound>) {
        val left = resolve(expr.left, scope)
        val right = resolve(expr.right, scope)
        if (left == null || right == null) return
        val list = (expr.right as? Operand.Value)?.literal?.value as? JsonArray
        when {
            right.type != PropertyType.LIST ->
                report(QueryCode.TYPE_MISMATCH, expr.right.span, "IN needs a list on its right: ['a', 'b'] or a list property")
            left.type == PropertyType.LIST || left.type == PropertyType.BOOLEAN || left.type == null ->
                report(QueryCode.TYPE_MISMATCH, expr.left.span, "IN looks for one text or number")
            list == null -> {
                checkMember(expr.left, left, right.property)
                if (right.property?.lookedUp == true) checkWrittenOut(expr.left)
            }
            else -> list.forEach { item ->
                val type = typeOf(item)
                if (type != left.type) reportTypes(expr.right.span, left.type, type) else checkValue(left.property, item, expr.right.span)
            }
        }
    }

    /** `'gdpr' IN c.classifications`: a key no classification has is a typo, not an empty answer. The items of other lists are open. */
    private fun checkMember(operand: Operand, typed: Typed, list: QueryProperty?) {
        if (typed.type != PropertyType.STRING) return reportTypes(operand.span, PropertyType.STRING, typed.type)
        if (list?.items != null || list?.toadie != null) return
        val key = ((operand as? Operand.Value)?.literal?.value as? JsonPrimitive)?.content ?: return
        if (key !in classificationKeys) {
            report(QueryCode.UNKNOWN_VALUE, operand.span, "There is no classification '$key'${didYouMean(key, classificationKeys)}")
        }
    }

    private fun checkStringOp(expr: Expr.StringOp, scope: Map<String, Bound>) {
        val left = resolve(expr.left, scope)
        val right = resolve(expr.right, scope)
        if (left == null || right == null) return
        // Such a key is told how many use an asset, not who (the entities may stand for databases it does not see), and a search by
        // parts would spell the names out. A whole name, by IN, stays.
        if (left.property?.name == TOADIE_USERS && !reach.seesEverything) {
            val variable = (expr.left as Operand.Property).variable
            report(
                QueryCode.UNSUPPORTED, expr.span,
                "A key that does not see every database looks in $TOADIE_USERS for a whole name only, not by ${expr.op.text}: " +
                    "write 'service checkout' IN $variable.$TOADIE_USERS",
            )
            return
        }
        // A list property on the left is fine: one of its keys has to match.
        listOf(expr.left to left, expr.right to right)
            .filterNot { (operand, typed) ->
                typed.type == PropertyType.STRING ||
                    operand === expr.left && operand is Operand.Property && typed.type == PropertyType.LIST
            }
            .forEach { (operand, typed) -> reportTypes(operand.span, PropertyType.STRING, typed.type) }
        if (left.property?.lookedUp == true && expr.op != StringOperator.MATCHES) checkWrittenOut(expr.right)
        if (expr.op == StringOperator.MATCHES && expr.right !is Operand.Value) {
            report(QueryCode.TYPE_MISMATCH, expr.right.span, "=~ needs its pattern written out, in quotes")
        }
    }

    /** A list whose items are rows of their own, looked up among all who carry them: classifications and references to Toadie. */
    private val QueryProperty.lookedUp: Boolean get() = type == PropertyType.LIST && items == null

    /**
     * Against a list that is [lookedUp] only a text written out is compared. Its carriers are then read once for the whole query. A
     * property on the other side would have them all read again for every row, those of hidden databases too, so that the time told how
     * many there are. Nor would it be of use: an item of Toadie is `blueprint identifier`, which no property equals or contains.
     */
    private fun checkWrittenOut(other: Operand) {
        if (other is Operand.Property) {
            report(
                QueryCode.TYPE_MISMATCH, other.span,
                "Classifications and references to Toadie are compared with a key written out in quotes " +
                    "('key', or 'blueprint identifier' for Toadie), not with a property",
            )
        }
    }

    /** A value a closed property can never have would silently match nothing. */
    private fun checkValue(property: QueryProperty?, value: JsonElement, span: Span) {
        if (property?.ofOwners == true) return checkOwner((value as JsonPrimitive).content, span)
        val known = property?.values ?: return
        val text = (value as JsonPrimitive).content
        if (text !in known) {
            val hint = didYouMean(text, known).ifEmpty { ". It is one of ${known.joinToString()}" }
            report(QueryCode.UNKNOWN_VALUE, span, "`${property.name}` is never '$text'$hint")
        }
    }

    /** As a classification's key: one no owner has is a typo, not an empty answer. */
    private fun checkOwner(key: String, span: Span) {
        if (key !in ownerKeys) report(QueryCode.UNKNOWN_VALUE, span, "There is no owner '$key'${didYouMean(key, ownerKeys)}")
    }

    private fun reportTypes(span: Span, expected: PropertyType?, actual: PropertyType?) {
        fun PropertyType?.text() = when (this) {
            PropertyType.STRING -> "text"
            PropertyType.NUMBER -> "a number"
            PropertyType.BOOLEAN -> "true or false"
            PropertyType.LIST -> "a list"
            null -> "null"
        }
        report(QueryCode.TYPE_MISMATCH, span, "Expected ${expected.text()}, found ${actual.text()}")
    }

    private fun typeOf(value: JsonElement): PropertyType? = when {
        value is JsonNull -> null
        value is JsonArray -> PropertyType.LIST
        value is JsonPrimitive && value.isString -> PropertyType.STRING
        value is JsonPrimitive && value.booleanOrNull != null -> PropertyType.BOOLEAN
        else -> PropertyType.NUMBER
    }

    // --- RETURN --------------------------------------------------------------------------------------------------------------------

    private fun bindReturns(returns: Returns, block: BoundBlock): List<BoundNode> = when (returns) {
        is Returns.All -> block.nodes.filter { it.name != null }.also {
            if (it.isEmpty()) report(QueryCode.UNKNOWN_VARIABLE, returns.span, "RETURN * returns named nodes, and none has a name")
        }
        is Returns.Variables -> returns.names.distinct().mapNotNull { name ->
            when (val bound = block.scope[name]) {
                is BoundNode -> bound
                is BoundEdge -> null.also {
                    report(QueryCode.RELATIONSHIP_VARIABLE, returns.span, "`$name` is a relationship: RETURN gives assets")
                }
                null -> null.also {
                    val hint = didYouMean(name, block.scope.keys)
                    report(QueryCode.UNKNOWN_VARIABLE, returns.span, "Unknown variable `$name`$hint")
                }
            }
        }
    }

    private fun didYouMean(name: String, known: Collection<String>): String =
        suggest(name, known)?.let { ". Did you mean `$it`?" }.orEmpty()

    private companion object {
        /** Stands for every outer variable: inside an `EXISTS` they are all connected, by the row being tested. */
        val OUTER = Any()
    }
}
