package ch.nokillswit.sync

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPath
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.countOf
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.connectors.Unseen
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.infra.db.Leaf
import ch.nokillswit.infra.db.changeFor
import ch.nokillswit.infra.db.encodeChanges
import ch.nokillswit.infra.db.listChange
import kotlinx.serialization.json.Json

/** A link the last import stored. */
internal class StoredLink(
    val id: UInt,
    val kind: LinkKind,
    val sourceId: UInt,
    val targetId: UInt,
    val constraintName: String,
    val transformation: LinkTransformation?,
    val sourceTableId: UInt,
)

/** The catalog's picture of one database, the state an import is compared with. */
internal class StoredCatalog(
    val root: StoredAsset,
    /** Everything under the root, removed assets included. */
    val assets: List<StoredAsset>,
    val keys: Map<UInt, List<KeySnapshot>>,
    val links: List<StoredLink>,
    /** Every DERIVED_FROM link as (source, target), whoever entered it; loaded only for an import that compares lineage with it. */
    val lineage: Set<Pair<UInt, UInt>> = emptySet(),
)

/**
 * What was done to an asset that has a history. A change is kept as the [changes] it is made of, whose texts are those the stored and
 * the new structure hold already, and [params] is made when asked for (the writer asks one statement at a time): a plan with a
 * hundred thousand changed comments would otherwise hold each of them in a map, a JSON text and a row besides.
 */
internal class PlannedEvent(
    val assetId: UInt,
    val action: SyncAction,
    private val details: Map<String, String> = emptyMap(),
    private val changes: List<FieldChange> = emptyList(),
) {
    val params: Map<String, String> get() = if (changes.isEmpty()) details else encodeChanges(changes)
}

/**
 * Everything an import will change, computed without touching the database. The lists say what to write (`SyncWrites.kt`);
 * [changes] and [summary] say it to people.
 */
internal class SyncPlan {
    val removed = ArrayList<StoredAsset>()
    val renamed = ArrayList<Node>()
    val updated = ArrayList<Node>()
    val inserted = ArrayList<Node>()
    val rekeyed = ArrayList<Node>()
    val linksAdded = ArrayList<NodeLink>()
    val linksRemoved = ArrayList<UInt>()
    val events = ArrayList<PlannedEvent>()
    val changes = ArrayList<SyncChange>()
    var changesTotal = 0
        private set
    var summary = SyncSummary()

    /** What the import did not bring; not part of the summary, which is stored. */
    var leftOut = LeftOut()

    fun report(change: SyncChange) {
        changesTotal++
        if (changes.size < MAX_STORED_CHANGES) changes += change
    }

    companion object {
        const val MAX_STORED_CHANGES = 1_000
    }
}

/**
 * Compares the [schemas] of an import with the [stored] catalog. `SyncMatch.kt` says which asset continues which; what nothing
 * continues is gone, which marks it REMOVED and loses nothing.
 *
 * [complete] says that the import describes the whole database. Otherwise a schema it does not mention is left as it is.
 * [brings] says what it may change besides the structure: with [ImportContent.STRUCTURE] the stored comment of every asset and the
 * stored DERIVED_FROM links stay as they are, as if the document did not speak of them, and the plan counts what it left out.
 * Throws a [ch.nokillswit.connectors.ConnectorException] when a reference leads nowhere.
 */
internal fun planSync(
    stored: StoredCatalog,
    schemas: List<SchemaSnapshot>,
    complete: Boolean,
    engine: DatabaseEngine,
    brings: ImportContent,
    unseen: Unseen = Unseen.REMOVE,
): SyncPlan = SyncPlanner(stored, complete, engine, brings, unseen).plan(schemas)

private class SyncPlanner(
    private val stored: StoredCatalog,
    private val complete: Boolean,
    private val engine: DatabaseEngine,
    private val brings: ImportContent,
    private val unseen: Unseen,
) {
    private val plan = SyncPlan()

    /** Fail closed: whatever is not asked for outright as everything brings the structure only. */
    private val structureOnly = brings != ImportContent.EVERYTHING
    private val root = Node(AssetKind.DATABASE, stored.root.name, null, stored.root.structure).also {
        it.stored = stored.root
        it.id = stored.root.id
    }
    private val matcher = AssetMatcher(stored, root, complete)

    /** How the links read from the database changed, by the table they start from. */
    private lateinit var linkChanges: Map<UInt?, List<FieldChange>>

    fun plan(schemas: List<SchemaSnapshot>): SyncPlan {
        schemas.mapTo(root.children) { it.toNode(root, engine) }
        matcher.match()
        // Before anything compares or writes a comment: the comparison, the history, the summary, the preview and the UPDATE all see
        // the same.
        if (structureOnly) plan.leftOut = LeftOut(comments = root.children.sumOf { it.keepStoredComment() })
        linkChanges = LinkPlanner().plan(schemas)
        planChildren(root)
        return plan
    }

    /**
     * Gives [this] and everything under it the comment the catalog has, none for what is new, and returns how many comments of the
     * document that left out: those that say something else than the stored comment and the description do.
     */
    private fun Node.keepStoredComment(): Int {
        val said = structure.comment
        val before = stored
        val left = if (said != null && !said.sameAs(before?.structure?.comment) && !said.sameAs(before?.description)) 1 else 0
        structure = structure.copy(comment = before?.structure?.comment)
        return left + children.sumOf { it.keepStoredComment() }
    }

    private fun String.sameAs(other: String?): Boolean = other != null && trim() == other.trim()

    private fun planChildren(parent: Node) {
        matcher.goneUnder(parent.id).filter { complete || it.kind != AssetKind.SCHEMA }.filter(::mayBeGone).forEach(::remove)
        parent.children.forEach(::visit)
    }

    /** What an import that only sampled does not see is not gone: a column of a sample, and when it stopped early, a table as well. */
    private fun mayBeGone(asset: StoredAsset): Boolean = when (unseen) {
        Unseen.REMOVE -> true
        Unseen.KEEP_COLUMNS -> asset.kind != AssetKind.COLUMN
        Unseen.KEEP_ALL -> asset.kind != AssetKind.COLUMN && asset.kind != AssetKind.TABLE
    }

    private fun visit(node: Node) {
        val before = node.stored
        if (before == null) {
            insert(node)
            return
        }
        val restored = before.state == AssetState.REMOVED
        val renamed = before.name != node.name || node.hasMoved()
        if (renamed) rename(node, before)
        if (restored) restore(node)
        // The columns of a table that moved carry the schema they are in.
        if (compare(node, before) || restored || renamed || node.parent?.hasMoved() == true) plan.updated += node
        planChildren(node)
    }

    private fun rename(node: Node, before: StoredAsset) {
        plan.renamed += node
        val details = if (node.hasMoved()) {
            val schemas = byId[before.parentId]?.name.orEmpty() to node.parent?.name.orEmpty()
            mapOf(
                "name.from" to AssetPath.format(listOf(schemas.first, before.name)),
                "name.to" to AssetPath.format(listOf(schemas.second, node.name)),
            )
        } else {
            mapOf("name.from" to before.name, "name.to" to node.name)
        }
        plan.summary = plan.summary.run { copy(renamed = renamed + countOf(node.kind)) }
        plan.report(SyncChange(SyncAction.RENAMED, node.kind, node.path(), details))
        plan.events += PlannedEvent(before.id, SyncAction.RENAMED, details)
    }

    private fun restore(node: Node) {
        plan.summary = plan.summary.run { copy(restored = restored + countOf(node.kind)) }
        // Under a parent that came back too, the parent's line says it.
        if (node.parent?.stored?.state == AssetState.REMOVED) return
        plan.report(SyncChange(SyncAction.RESTORED, node.kind, node.path(), node.children.size.details(node.kind)))
        plan.events += PlannedEvent(checkNotNull(node.id), SyncAction.RESTORED)
    }

    /** Reports what people would call a change; returns whether the row must be rewritten at all. */
    private fun compare(node: Node, before: StoredAsset): Boolean {
        val keysBefore = stored.keys[before.id].orEmpty()
        val rekeyed = node.kind == AssetKind.TABLE && keysBefore.toSet() != node.keys.toSet()
        if (rekeyed) plan.rekeyed += node
        val differences = structuralChanges(before.structure, node.structure) + listOfNotNull(
            if (rekeyed) changeFor("keys", keysBefore.described(), node.keys.described()) ?: FieldChange("keys") else null,
        ) + linkChanges[before.id].orEmpty()
        if (differences.isNotEmpty()) {
            val params = encodeChanges(differences)
            plan.summary = plan.summary.run { copy(changed = changed + countOf(node.kind)) }
            plan.report(SyncChange(SyncAction.CHANGED, node.kind, node.path(), params))
            plan.events += PlannedEvent(before.id, SyncAction.CHANGED, changes = differences)
        }
        return before.structure != node.structure
    }

    private fun insert(node: Node) {
        val counts = countsUnder(node)
        plan.summary = plan.summary.run { copy(added = added + counts + countOf(node.kind)) }
        plan.report(SyncChange(SyncAction.ADDED, node.kind, node.path(), counts.details()))
        insertAll(node)
    }

    /** A new schema can hold tables that moved into it. */
    private fun insertAll(node: Node) {
        plan.inserted += node
        if (node.keys.isNotEmpty()) plan.rekeyed += node
        val (new, moved) = node.children.partition { it.stored == null }
        new.forEach(::insertAll)
        moved.forEach(::visit)
    }

    private fun countsUnder(node: Node): AssetCounts =
        node.children.filter { it.stored == null }
            .fold(AssetCounts()) { counts, child -> counts + countOf(child.kind) + countsUnder(child) }

    private fun remove(asset: StoredAsset) {
        val under = AssetTally()
        markRemoved(asset, under)
        plan.summary = plan.summary.run { copy(removed = removed + under.counts + countOf(asset.kind)) }
        plan.report(SyncChange(SyncAction.REMOVED, asset.kind, pathOf(asset), under.counts.details()))
        plan.events += PlannedEvent(asset.id, SyncAction.REMOVED)
    }

    private class AssetTally(var counts: AssetCounts = AssetCounts())

    private fun markRemoved(asset: StoredAsset, under: AssetTally) {
        plan.removed += asset
        matcher.goneUnder(asset.id).forEach { child ->
            under.counts += countOf(child.kind)
            markRemoved(child, under)
        }
    }

    private val byId by lazy { stored.assets.associateBy { it.id } }

    private fun pathOf(asset: StoredAsset): String =
        AssetPath.format(listOf(stored.root.name) + generateSequence(asset) { byId[it.parentId] }.map { it.name }.toList().asReversed())

    private fun Node.path(): String = AssetPath.format(names())

    /** Compares the links the import declares with those the last one stored. */
    private inner class LinkPlanner {
        private val resolver = TableResolver()

        /** Plans the links and returns how they changed, by the id of the table they start from. */
        fun plan(schemas: List<SchemaSnapshot>): Map<UInt?, List<FieldChange>> {
            val wanted = LinkedHashMap<List<Any>, NodeLink>()
            val notBrought = LinkedHashMap<List<Any>, NodeLink>()
            for ((schema, schemaNode) in schemas.zip(root.children)) {
                for ((table, node) in schema.tables.zip(schemaNode.children)) {
                    // The lineage is resolved either way: one that leads nowhere is the document's mistake, not a thing to leave out.
                    val references = node.references(table, schema.name)
                    val lineage = node.origins(table, schema.name) + node.columnOrigins(table, schema.name)
                    // A key from a column to itself is legal SQL and says nothing.
                    (references + lineage).filter { it.source !== it.target }
                        .forEach { link -> link.into(wanted, notBrought).putIfAbsent(link.key(), link) }
                }
            }
            if (structureOnly) {
                plan.leftOut = plan.leftOut.copy(derivedFrom = notBrought.values.count { !it.existsInCatalog() })
            }
            return diff(wanted.values)
        }

        private fun NodeLink.into(wanted: MutableMap<List<Any>, NodeLink>, notBrought: MutableMap<List<Any>, NodeLink>) =
            if (kind == LinkKind.DERIVED_FROM && structureOnly) notBrought else wanted

        private fun NodeLink.key(): List<Any> = listOf(kind, source, target, constraintName)

        /** Whether the catalog has this edge already, entered by whoever. */
        private fun NodeLink.existsInCatalog(): Boolean {
            val from = source.id
            val to = target.id
            return from != null && to != null && (from to to) in stored.lineage
        }

        /** The foreign keys of this table, one link per pair of columns. */
        private fun Node.references(table: TableSnapshot, schema: String): List<NodeLink> = table.references.flatMap { reference ->
            val target = resolver.table(reference.targetSchema ?: schema, reference.targetTable)
                ?: invalid("${path()} refers to an unknown table: ${reference.targetTable}")
            reference.columns.zip(reference.targetColumns).mapIndexed { index, (name, targetName) ->
                val column = target.childByName[targetName]
                    ?: invalid("${path()} refers to an unknown column: ${target.path()}.$targetName")
                NodeLink(LinkKind.REFERENCES, childByName.getValue(name), column, reference.name.orEmpty(), index)
            }
        }

        /** What this view reads. */
        private fun Node.origins(table: TableSnapshot, schema: String): List<NodeLink> = table.derivedFrom.map { origin ->
            val target = resolver.table(origin.schema ?: schema, origin.table)
                ?: invalid("${path()} reads an unknown table: ${origin.table}")
            NodeLink(LinkKind.DERIVED_FROM, this, target)
        }

        /** What the columns of this table are copied or computed from. */
        private fun Node.columnOrigins(table: TableSnapshot, schema: String): List<NodeLink> = table.columns.flatMap { column ->
            column.derivedFrom.map { origin ->
                val from = "${path()}.${column.name}"
                val target = resolver.table(origin.schema ?: schema, origin.table)
                    ?: invalid("$from comes from an unknown table: ${origin.table}")
                val source = target.childByName[origin.column]
                    ?: invalid("$from comes from an unknown column: ${target.path()}.${origin.column}")
                NodeLink(LinkKind.DERIVED_FROM, childByName.getValue(column.name), source, transformation = origin.transformation)
            }
        }

        private fun diff(wanted: Collection<NodeLink>): Map<UInt?, List<FieldChange>> {
            // A table that is gone, or in a schema this import does not speak of, keeps its links.
            val present = root.children.flatMapTo(HashSet()) { schema -> schema.children.mapNotNull { it.id } }
            // Lineage that is not brought is not removed either, whoever's import declared it.
            val kept = { link: StoredLink -> !structureOnly || link.kind != LinkKind.DERIVED_FROM }
            val before = stored.links.filter { it.sourceTableId in present && kept(it) }
                .associateByTo(LinkedHashMap()) { listOf(it.kind, it.sourceId, it.targetId, it.constraintName, it.transformation) }
            for (link in wanted) {
                val known = link.source.id != null && link.target.id != null &&
                    before.remove(listOf(link.kind, link.source.id, link.target.id, link.constraintName, link.transformation)) != null
                if (!known) plan.linksAdded += link
            }
            plan.linksRemoved += before.values.map { it.id }
            plan.summary = plan.summary.copy(linksAdded = plan.linksAdded.size, linksRemoved = plan.linksRemoved.size)
            // The first sources of a view's columns are something an import learned, as after an update of Hypatia, and no change.
            val traced = stored.links.filter { it.sourceId != it.sourceTableId && it.kind == LinkKind.DERIVED_FROM }
                .mapTo(HashSet()) { it.sourceTableId }
            fun learned(link: NodeLink) =
                link.kind == LinkKind.DERIVED_FROM && link.source.kind == AssetKind.COLUMN && link.source.table.id !in traced
            val added = plan.linksAdded.filter { it.source.table.id != null && !learned(it) }
                .groupBy({ it.source.table.id to it.kind }) { it.described() }
            val removed = before.values.groupBy({ it.sourceTableId to it.kind }) { it.described() }
            return (added.keys + removed.keys).groupBy({ it.first }) { table ->
                val field = if (table.second == LinkKind.REFERENCES) "references" else "derivedFrom"
                val (new, old) = added[table].orEmpty().toSet() to removed[table].orEmpty().toSet()
                // What is in both was one thing before and is another now: copied, and then computed.
                listChange(field, (new - old).toList(), (old - new).toList())
            }
        }

        private fun NodeLink.described(): String =
            describe(source.kind, kind, constraintName, source.name, AssetPath.format(target.names().drop(1)))

        private fun StoredLink.described(): String = describe(
            byId[sourceId]?.kind, kind, constraintName, byId[sourceId]?.name.orEmpty(),
            // The other end may be in another database, which is not loaded.
            AssetPath.format(generateSequence(byId[targetId]) { byId[it.parentId] }.map { it.name }.toList().asReversed()),
        )

        private fun describe(of: AssetKind?, kind: LinkKind, constraint: String, source: String, target: String): String = when {
            kind == LinkKind.DERIVED_FROM && of == AssetKind.TABLE -> target
            constraint.isNotEmpty() -> constraint
            else -> "$source → $target"
        }
    }

    /** Finds a table the import describes or, outside its schemas, one the catalog already has. */
    private inner class TableResolver {
        private val kept = HashMap<Pair<String, String>, Node?>()

        fun table(schema: String, table: String): Node? {
            root.childByName[schema]?.let { return it.childByName[table] }
            return if (complete) null else kept.getOrPut(schema to table) { storedTable(schema, table) }
        }

        private fun storedTable(schema: String, table: String): Node? {
            val schemaAsset = matcher.activeChildrenOf(root.id).firstOrNull { it.name == schema } ?: return null
            val tableAsset = matcher.activeChildrenOf(schemaAsset.id).firstOrNull { it.name == table } ?: return null
            val node = tableAsset.toNode(schemaAsset.toNode(root))
            matcher.activeChildrenOf(tableAsset.id).mapTo(node.children) { it.toNode(node) }
            return node
        }

        private fun StoredAsset.toNode(parent: Node) = Node(kind, name, parent, structure).also {
            it.stored = this
            it.id = id
        }
    }
}

private fun structuralChanges(before: Structure, after: Structure): List<FieldChange> = listOfNotNull(
    changeFor("comment", before.comment.leaf(), after.comment.leaf()),
    changeFor("tableType", before.tableType?.name.leaf(), after.tableType?.name.leaf()),
    changeFor("dataType", before.dataType.leaf(), after.dataType.leaf()),
    changeFor("nullable", before.nullable?.toString().leaf(), after.nullable?.toString().leaf()),
    changeFor("defaultExpression", before.defaultExpression.leaf(), after.defaultExpression.leaf()),
    allowedValuesChange(before, after),
    changeFor("generated", before.generated.toString().leaf(), after.generated.toString().leaf()),
)

private fun String?.leaf(): Leaf? = this?.let(Leaf::Scalar)

/**
 * The values that came and went; a new order alone says nothing. Values first seen on a type that stayed the same are something an
 * import learned, as after an update of Hypatia, and not something that changed in the database.
 */
private fun allowedValuesChange(before: Structure, after: Structure): FieldChange? {
    if (before.allowedValues == null && before.dataType == after.dataType) return null
    val change = changeFor("allowedValues", before.allowedValues.items(), after.allowedValues.items()) ?: return null
    // History joins the items of a list with commas; values that would read as others are left to the asset itself.
    val unclear = (change.added + change.removed).any { it.isBlank() || ',' in it }
    return if (unclear) FieldChange(change.field) else change
}

private fun String?.items(): Leaf? = this?.let { Leaf.Items(Json.decodeFromString<List<String>>(it)) }

private fun List<KeySnapshot>.described(): Leaf = Leaf.Items(map { "${it.kind} ${it.name}" })

private fun AssetCounts.details(): Map<String, String> = buildMap {
    if (tables > 0) put("tables", tables.toString())
    if (columns > 0) put("columns", columns.toString())
}

private fun Int.details(parent: AssetKind): Map<String, String> = when {
    this == 0 || parent == AssetKind.COLUMN -> emptyMap()
    parent == AssetKind.TABLE -> mapOf("columns" to toString())
    else -> mapOf("tables" to toString())
}
