package ch.nokillswit.integration

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AddedToadieReference
import ch.nokillswit.catalog.AssetDetailResponse
import ch.nokillswit.catalog.AssetFilter
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetServiceKey
import ch.nokillswit.catalog.ClassificationServiceKey
import ch.nokillswit.catalog.CreatedDatabase
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.DuplicateCandidateServiceKey
import ch.nokillswit.catalog.LinkChange
import ch.nokillswit.catalog.LinkFilter
import ch.nokillswit.catalog.LinkListPage
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkServiceKey
import ch.nokillswit.catalog.MetadataEdit
import ch.nokillswit.catalog.OwnerServiceKey
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.catalog.ToadieReferenceServiceKey
import ch.nokillswit.catalog.ToadieReferenceToAdd
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.translatingFailures
import ch.nokillswit.plugins.isUniqueViolation
import ch.nokillswit.query.QueryServiceKey
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionServiceKey
import ch.nokillswit.sync.ImportContent
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncServiceKey
import io.ktor.server.application.Application

/**
 * What a tool may ask of the catalog, for one request: one method per need, in the words of the tools. It is a tool's only way to
 * the domain services, which are the same ones behind the REST API, so both obey the same rules. A tool that needs something new
 * adds a method here, so that what its key reaches ([McpToolContext.reach]) has one place to be judged: how each tool keeps to it
 * is in `integration-api.md` "What a key reaches".
 * Whose key asks, and under which account it writes, comes from the request, never from a tool's arguments.
 */
internal class KeyCatalog private constructor(
    private val services: IntegrationServices,
    private val context: McpToolContext,
) {
    private class IntegrationServices(application: Application) {
        val databases = application.attributes[DatabaseServiceKey]
        val assets = application.attributes[AssetServiceKey]
        val links = application.attributes[LinkServiceKey]
        val references = application.attributes[ToadieReferenceServiceKey]
        val classifications = application.attributes[ClassificationServiceKey]
        val owners = application.attributes[OwnerServiceKey]
        val duplicates = application.attributes[DuplicateCandidateServiceKey]
        val queries = application.attributes[QueryServiceKey]
        val sync = application.attributes[SyncServiceKey]
        val suggestionService = application.attributes[SuggestionServiceKey]
    }

    /** Made once, when the application starts; each request asks it for its own [KeyCatalog]. */
    class Source(application: Application) {
        private val services = IntegrationServices(application)

        fun of(context: McpToolContext) = KeyCatalog(services, context)
    }

    private val principal get() = context.principal

    private val reach get() = context.reach

    // --- Databases -------------------------------------------------------------------------------------------------------------

    suspend fun databases(paging: PageRequest): DatabasePage = services.databases.list(null, null, paging, reach)

    /** The database called [name] that the key sees; an `OutOfSightException` when one that it does not see has the name. */
    suspend fun databaseNamed(name: String): DatabaseResponse? = services.databases.findByName(name, reach)

    /** `403` naming [database] as the call did when the key may not change it; the import asks again under the database's lock. */
    fun requireChangeOf(database: DatabaseResponse, named: String) = reach.requireChangeOf(database.id, named)

    /**
     * Makes a database for this key: its chosen lists take it, and so does what this request reaches. A name that another database
     * has, seen or not, is a `409` here and nowhere earlier: the one place a key learns that a hidden name is taken.
     */
    suspend fun createDatabase(request: DatabaseRequest): CreatedDatabase {
        val created = translatingFailures({ if (it.isUniqueViolation()) nameTaken(request.name) else null }) {
            services.databases.create(request, principal.accountId(), principal.clientId)
        }
        context.reachCreated(created.id)
        return created
    }

    private fun nameTaken(name: String) =
        ConflictException("The name '$name' is taken. If another call of yours has just created it, call again")

    fun requireImportable(document: SchemaDocumentRequest, name: String, engine: DatabaseEngine, brings: ImportContent) =
        services.sync.requireImportable(document, name, engine, brings)

    /** [target] names the database, or creates it. A tool never imports over a connection, so a database that has one is refused. */
    suspend fun importDocument(document: SchemaDocumentRequest, brings: ImportContent, target: suspend () -> UInt) =
        // The reach is asked for after [target], which widens it when it makes the database.
        services.sync.importDocument(document, principal.accountId(), brings, { reach }, refuseConnection = true, target = target)

    // --- Assets ----------------------------------------------------------------------------------------------------------------

    /** The id of the asset at [path]; `404` when there is none the key sees. */
    suspend fun assetId(path: String): UInt = assetIds(listOf(path)).single()

    /** The ids of the assets at [paths], in order; `404` names the first that does not exist for the key. */
    suspend fun assetIds(paths: List<String>): List<UInt> = services.assets.resolve(paths, reach)

    /** As [assetIds], for assets the call changes: `403` naming the first, as it was asked for, that the key may not change. */
    suspend fun assetIdsToChange(paths: List<String>): List<UInt> {
        val ids = assetIds(paths)
        services.assets.requireChange(ids, paths, reach)
        return ids
    }

    /** The asset at [path]; `404` when the path leads nowhere, null when the asset left the catalog right after that. */
    suspend fun assetAt(path: String): AssetResponse? = asset(assetId(path))?.asset

    suspend fun asset(id: UInt): AssetDetailResponse? = services.assets.read(id, reach)

    suspend fun assets(filter: AssetFilter, paging: PageRequest): AssetPage = services.assets.list(filter, paging, reach)

    suspend fun assetKinds(ids: List<UInt>): Map<UInt, AssetKind> = services.assets.kindsOf(ids)

    suspend fun editAssets(edits: List<MetadataEdit>): Int = services.assets.editMetadata(edits, principal.accountId(), reach)

    // --- Links -----------------------------------------------------------------------------------------------------------------

    suspend fun linksOf(assetId: UInt) = services.links.listFor(assetId, reach)

    suspend fun links(filter: LinkFilter, paging: PageRequest): LinkListPage = services.links.list(filter, paging, reach)

    /**
     * The link [id], for a call that removes it: `404` when there is none or the key does not see an end of it, then `403` when
     * the key may not change it. That the database declares it is left to the write (`409`), which judges all of this again.
     */
    suspend fun linkToRemove(id: UInt): LinkResponse {
        val link = services.links.read(id, reach) ?: throw NotFoundException("Link not found")
        reach.requireLinkChange(link.kind, link.source, link.target)
        return link
    }

    /** `403` for the first of [links] the key may not add; [paths] spelled their ends, source then target of each. */
    suspend fun requireLinkChanges(links: List<LinkRequest>, paths: List<String>) = services.links.requireChange(links, paths, reach)

    /** Adds [links] as an agent's; one that is already there is left as it is. Returns the ids of those added. */
    suspend fun addLinks(links: List<LinkRequest>): List<UInt> =
        services.links.create(links, LinkProvenance.AGENT, principal.accountId(), reach, skipExisting = true)

    suspend fun removeLink(id: UInt) {
        services.links.delete(id, principal.accountId(), reach)
    }

    /**
     * The links [ids], for a call that suggests corrections of them: `404` for the first that is not there or has an end the key does
     * not see, then `403` for the first it may not change, then `409` for a database's. Before any value is judged; the write judges
     * all of it again.
     */
    suspend fun linksToChange(ids: List<UInt>): List<LinkResponse> = services.links.linksToChange(ids, reach)

    /** Makes [changes] at once, all or none, and returns the ids of the links that changed. */
    suspend fun updateLinks(changes: List<LinkChange>): List<UInt> = services.links.updateMany(changes, principal.accountId(), reach)

    // --- References to Toadie --------------------------------------------------------------------------------------------------

    /** What is said the asset is in Toadie, as a key is told it, with at most [users] who use an entity; none for no such asset. */
    suspend fun toadieReferences(assetId: UInt, users: Int): List<ToadieReferenceResponse> =
        services.references.listForKey(assetId, reach, users)

    /** Adds [references] at once, all or none, and returns each as it is then; null for one that its asset has already. */
    suspend fun addToadieReferences(references: List<ToadieReferenceToAdd>): List<AddedToadieReference?> =
        services.references.createForKey(references, principal.accountId(), reach)

    /**
     * The asset of the reference [id], for a call that suggests to remove it: `404` when there is none, when the key does not see the
     * asset and when the reference means a team or a person of Toadie, all alike; then `403` when the key may not change the asset.
     * The write judges all of it again.
     */
    suspend fun assetOfToadieReference(id: UInt): AssetRef = services.references.assetToRemoveFrom(id, reach)

    /** Removes the reference [id] at once and returns the id of the asset it was said of. */
    suspend fun removeToadieReference(id: UInt): UInt = services.references.deleteForKey(id, principal.accountId(), reach)

    // --- Registries, duplicates and queries ------------------------------------------------------------------------------------

    suspend fun classifications() = services.classifications.list(reach)

    suspend fun classificationIds(keys: Collection<String>): Map<String, UInt> = services.classifications.idsByKey(keys)

    suspend fun owners() = services.owners.list(reach)

    suspend fun ownerIds(keys: Collection<String>): Map<String, UInt> = services.owners.idsByKey(keys)

    suspend fun duplicateCandidates(search: String?, paging: PageRequest) = services.duplicates.list(search, null, paging, reach)

    /** A key is told of no team and no person of Toadie, so its query finds nothing by them either. */
    suspend fun runQuery(text: String, paging: PageRequest): AssetPage =
        services.queries.run(text, paging, principal.accountId(), reach, teams = false)

    /** Without the keys of the owners: an agent has `list_owners` for those. */
    suspend fun queryVocabulary() = services.queries.vocabulary(withOwnerKeys = false)

    // --- The key's own suggestions ---------------------------------------------------------------------------------------------

    /** Stores [facts] as this key's suggestions, all or none. */
    suspend fun suggest(facts: List<SuggestedFact>) =
        services.suggestionService.suggest(principal.clientId, principal.accountId(), facts, reach)

    suspend fun mySuggestions(filter: SuggestionFilter, paging: PageRequest) =
        services.suggestionService.listOwn(principal.clientId, filter, paging, reach)

    /** This key's waiting ones about the asset and its links, at most [limit], and the number only of other keys'. */
    suspend fun mySuggestionsAbout(assetId: UInt, limit: Int) =
        services.suggestionService.aboutAsset(principal.clientId, assetId, limit, reach)

    suspend fun withdrawSuggestions(ids: List<UInt>) = services.suggestionService.withdraw(principal.clientId, ids, reach)
}
