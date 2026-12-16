package ch.nokillswit.sync

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState

/**
 * Finds the stored asset that each asset of an import continues, for all of them before anything is planned: a table can only be
 * seen to have moved once every schema has taken its own. What continues an asset keeps its id, and with it all metadata, links and
 * history; what finds nothing is new.
 *
 * The evidence is tried in this order, and it differs on purpose:
 * - **a schema or a table:** an active one of that name; an active one with the same identity in the engine, for a table in any
 *   schema (it was renamed or moved); a removed one of that name (it came back). The name goes first because people document "the
 *   orders table": after `orders_new` took the place of `orders`, the documentation belongs to what is called `orders` now.
 * - **a column:** the identity goes first, because `RENAME email TO email_old; ADD email` must leave "personal data" on the column that
 *   holds it. Then the name, active before removed.
 */
internal class AssetMatcher(stored: StoredCatalog, private val root: Node, private val complete: Boolean) {
    private val childrenOf = stored.assets.groupBy { it.parentId }
    private val continued = HashSet<UInt>()

    fun match() {
        matchByName(root)
        matchByIdentity(root.children, activeUnder(root))
        comeBack(root)
        root.children.forEach(::matchByName)
        root.children.forEach { matchByIdentity(it.children, activeUnder(it)) }
        matchByIdentity(root.children.flatMap { it.children }, tablesInScope())
        root.children.forEach(::comeBack)
        root.children.flatMap { it.children }.filter { it.stored != null }.forEach { table ->
            matchColumnsByIdentity(table)
            matchByName(table)
            comeBack(table)
        }
    }

    fun childrenOf(assetId: UInt?): List<StoredAsset> = childrenOf[assetId].orEmpty()

    fun activeChildrenOf(assetId: UInt?): List<StoredAsset> = childrenOf(assetId).filter { it.state == AssetState.ACTIVE }

    /** The active assets under [assetId] that nothing in the import continues. */
    fun goneUnder(assetId: UInt?): List<StoredAsset> = activeChildrenOf(assetId).filter { it.id !in continued }

    private fun activeUnder(node: Node): List<StoredAsset> = node.id?.let(::goneUnder).orEmpty()

    /** An import that does not describe the whole database says nothing about the schemas it leaves out. */
    private fun tablesInScope(): List<StoredAsset> =
        activeChildrenOf(root.id).filter { complete || it.id in continued }.flatMap { goneUnder(it.id) }

    private fun Node.continues(asset: StoredAsset) {
        stored = asset
        id = asset.id
        continued += asset.id
        // A document has no identities. Forgetting the known one would make the next rename look like a loss.
        if (structure.externalId == null) structure = structure.copy(externalId = asset.structure.externalId)
    }

    private fun open(nodes: List<Node>): List<Node> = nodes.filter { it.stored == null }

    private fun matchByName(parent: Node) {
        val active = activeUnder(parent).associateBy { it.name }
        open(parent.children).forEach { node -> active[node.name]?.let { node.continues(it) } }
    }

    private fun comeBack(parent: Node) {
        val id = parent.id ?: return
        val removed = childrenOf(id).filter { it.state == AssetState.REMOVED }.sortedBy { it.stateChangedAt }.associateBy { it.name }
        open(parent.children).forEach { node -> removed[node.name]?.let { node.continues(it) } }
    }

    private fun matchByIdentity(nodes: List<Node>, candidates: List<StoredAsset>) {
        val byIdentity = candidates.byIdentity()
        for (node in open(nodes)) {
            val candidate = node.structure.externalId?.let(byIdentity::get) ?: continue
            if (candidate.id !in continued && looksTheSame(candidate, node)) node.continues(candidate)
        }
    }

    /**
     * The engine's identity alone is weak evidence: after a restore from a dump or a move to another server the same number names
     * something else. So a renamed or moved asset must also have kept half of its children.
     */
    private fun looksTheSame(before: StoredAsset, after: Node): Boolean {
        val old = activeChildrenOf(before.id).mapTo(HashSet()) { it.name }
        val new = after.children.mapTo(HashSet()) { it.name }
        return new.count { it in old } * 2 >= maxOf(old.size, new.size)
    }

    /** A column's identity counts only inside the same table: elsewhere the same number is another column. */
    private fun matchColumnsByIdentity(table: Node) {
        val tableIdentity = table.stored?.structure?.externalId ?: return
        if (tableIdentity != table.structure.externalId) return
        val active = activeUnder(table)
        val byIdentity = active.byIdentity()
        val byName = active.associateBy { it.name }
        val wanted = table.children.mapNotNullTo(HashSet()) { it.structure.externalId }
        val pairs = table.children.mapNotNull { node -> node.structure.externalId?.let(byIdentity::get)?.let { node to it } }
        for ((node, asset) in pairs) {
            // The column that had this name is gone for good: this one was made to replace it, and takes over what is known of it.
            val replaced = byName[node.name]?.takeIf { it.id != asset.id && it.structure.externalId !in wanted }
            node.continues(replaced ?: asset)
        }
    }

    private fun List<StoredAsset>.byIdentity(): Map<String, StoredAsset> =
        filter { it.structure.externalId != null }.associateBy { it.structure.externalId.orEmpty() }
}

/** Whether the asset sits under another parent than before. */
internal fun Node.hasMoved(): Boolean = kind == AssetKind.TABLE && stored?.let { it.parentId != parent?.id } == true
