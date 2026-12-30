package ch.nokillswit.suggestions

import ch.nokillswit.catalog.Assets
import ch.nokillswit.catalog.Classifications
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.Owners
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.integration.IntegrationClientService
import ch.nokillswit.users.UserService
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable

/** Only the columns the writes of this package use (V11 has more, for the steps that decide and list). */
internal object Suggestions : UIntIdTable("suggestions") {
    val clientId = reference("client_id", IntegrationClientService.IntegrationClients)
    val suggestedBy = reference("suggested_by", UserService.Users)
    val assetId = reference("asset_id", Assets)
    val assetPath = text("asset_path")
    val kind = enumerationByName<SuggestionKind>("kind", 20)
    val action = enumerationByName<SuggestionAction>("action", 10)
    val subject = varchar("subject", 100)
    val textValue = text("text_value").nullable()
    val origin = enumerationByName<DataOrigin>("origin", 20).nullable()
    val classificationId = reference("classification_id", Classifications).nullable()
    val ownerId = reference("owner_id", Owners).nullable()
    val linkKind = enumerationByName<LinkKind>("link_kind", 20).nullable()
    val targetId = reference("target_id", Assets).nullable()
    val targetPath = text("target_path").nullable()
    val transformation = enumerationByName<LinkTransformation>("transformation", 20).nullable()
    val linkId = uinteger("link_id").nullable()
    val toadieKind = enumerationByName<ToadieReferenceKind>("toadie_kind", 10).nullable()
    val toadieBlueprint = varchar("toadie_blueprint", 100).nullable()
    val toadieIdentifier = varchar("toadie_identifier", 200).nullable()
    val referenceId = uinteger("reference_id").nullable()
    val toadieId = long("toadie_id").nullable()
    val toadieIdsEra = integer("toadie_ids_era").nullable()
    val baseHash = varchar("base_hash", 32).nullable()
    val status = enumerationByName<SuggestionStatus>("status", 10)
    val createdAt = long("created_at")
}
