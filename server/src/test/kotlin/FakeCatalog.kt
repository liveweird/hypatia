package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.sync.ImportContent
import ch.nokillswit.sync.StoredAsset
import ch.nokillswit.sync.StoredCatalog
import ch.nokillswit.sync.StoredLink
import ch.nokillswit.sync.Structure
import ch.nokillswit.sync.SyncPlan
import ch.nokillswit.sync.planSync

/** The catalog of one database in memory, changed by applying plans the way `SyncWriter` does. */
internal class FakeCatalog(private val engine: DatabaseEngine = DatabaseEngine.POSTGRESQL) {
    private var nextId = 1u
    private var nextLinkId = 1u
    private var clock = 1L
    val root = StoredAsset(nextId++, AssetKind.DATABASE, null, "shop", AssetState.ACTIVE, 0, Structure())
    var assets = listOf<StoredAsset>()
    private var keys = mapOf<UInt, List<KeySnapshot>>()
    private var links = listOf<StoredLink>()

    /** Lineage a person or an agent entered: it is in the catalog, and no import's. */
    private var enteredLineage = setOf<Pair<UInt, UInt>>()

    fun state(): StoredCatalog {
        val declared = links.filter { it.kind == LinkKind.DERIVED_FROM }.map { it.sourceId to it.targetId }
        return StoredCatalog(root, assets, keys, links, declared.toSet() + enteredLineage)
    }

    fun plan(schemas: List<SchemaSnapshot>, complete: Boolean = true, brings: ImportContent = ImportContent.EVERYTHING): SyncPlan =
        planSync(state(), schemas, complete, engine, brings)

    fun import(vararg schemas: SchemaSnapshot, complete: Boolean = true, brings: ImportContent = ImportContent.EVERYTHING): SyncPlan =
        plan(schemas.toList(), complete, brings).also(::apply)

    /** What somebody wrote as the description of the asset at [path]. */
    fun describe(path: String, text: String) {
        val before = checkNotNull(find(path)) { "no asset $path" }
        assets = assets.map {
            if (it.id != before.id) it else
                StoredAsset(it.id, it.kind, it.parentId, it.name, it.state, it.stateChangedAt,
                    it.structure, text)
        }
    }

    /** A DERIVED_FROM link somebody entered, from [source] to [target], both paths. */
    fun enterLineage(source: String, target: String) {
        enteredLineage = enteredLineage + (id(source) to id(target))
    }

    fun id(path: String): UInt = checkNotNull(find(path)) { "no asset $path" }.id

    fun find(path: String, state: AssetState = AssetState.ACTIVE): StoredAsset? {
        val names = path.split('.')
        var parent: StoredAsset? = root
        for (name in names) {
            parent = assets.filter { it.parentId == parent?.id && it.name == name && it.state == state }
                .maxByOrNull { it.stateChangedAt } ?: return null
        }
        return parent
    }

    fun linkCount(): Int = links.size

    private fun apply(plan: SyncPlan) {
        val now = clock++
        val byId = assets.associateBy { it.id }.toMutableMap()
        plan.removed.forEach {
            byId[it.id] = StoredAsset(it.id, it.kind, it.parentId, it.name, AssetState.REMOVED, now, it.structure, it.description)
        }
        plan.inserted.forEach { it.id = nextId++ }
        plan.inserted.forEach { node ->
            val id = checkNotNull(node.id)
            byId[id] = StoredAsset(id, node.kind, node.parent?.id, node.name, AssetState.ACTIVE, now, node.structure)
        }
        plan.updated.forEach { node ->
            val before = byId.getValue(checkNotNull(node.id))
            val changedAt = if (before.state == AssetState.ACTIVE) before.stateChangedAt else now
            byId[before.id] = StoredAsset(
                before.id, before.kind, node.parent?.id, node.name, AssetState.ACTIVE, changedAt, node.structure, before.description,
            )
        }
        assets = byId.values.sortedBy { it.id }
        val siblings = assets.filter { it.state == AssetState.ACTIVE }.groupingBy { it.parentId to it.name }.eachCount()
        check(siblings.values.all { it == 1 }) { "two active assets share a name, which the database's unique index refuses" }
        keys = keys + plan.rekeyed.associate { checkNotNull(it.id) to it.keys }
        val removedLinks = plan.linksRemoved.toSet()
        links = links.filter { it.id !in removedLinks } + plan.linksAdded.map {
            val sourceTable = checkNotNull(it.source.table.id)
            val (source, target) = checkNotNull(it.source.id) to checkNotNull(it.target.id)
            StoredLink(nextLinkId++, it.kind, source, target, it.constraintName, it.transformation, sourceTable)
        }
    }
}

/** This table as a connector reads it, with the engine's id of itself and of its [columns], in order. */
internal fun TableSnapshot.withIds(table: String, vararg columns: String): TableSnapshot =
    copy(columns = this.columns.mapIndexed { i, c -> c.copy().also { it.externalId = columns.getOrNull(i) } })
        .also { it.externalId = table }
