package ch.nokillswit

import ch.nokillswit.plugins.uniqueViolationDetail
import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The central 23505 -> 409 wording (`plugins/ErrorHandling.kt`): Postgres names the violated unique
 * index in its message and the handler maps it to a user-facing detail. The indexes below are
 * practically unreachable through the API (a duplicated SHA-256 key hash, a service account reused
 * by a second client, a racing first SSO login), so the mapping is pinned directly, without a
 * database.
 */
class UniqueConstraintDetailsTest {
    private fun detailFor(index: String): String =
        R2dbcDataIntegrityViolationException(
            "duplicate key value violates unique constraint \"$index\"",
            "23505",
        ).uniqueViolationDetail()

    @Test
    fun `a duplicate SSO identity names the clash`() =
        assertEquals("This single sign-on identity is already linked to an account", detailFor("uq_users_sso_identity"))

    @Test
    fun `a duplicate integration key hash names the clash`() =
        assertEquals("An integration client with this key already exists", detailFor("uq_integration_clients_key_hash"))

    @Test
    fun `a service account reused by a second integration client names the clash`() =
        assertEquals(
            "This service account already belongs to an integration client",
            detailFor("uq_integration_clients_service_user"),
        )

    @Test
    fun `a second pending suggestion of one key for one fact names the clash`() =
        assertEquals("A suggestion of this key for the same fact is already waiting", detailFor("uq_suggestions_pending_fact"))

    @Test
    fun `a second identical reference to Toadie names the clash, by its names or by its id`() {
        assertEquals("This reference already exists", detailFor("uq_asset_toadie_references_names"))
        assertEquals("This reference already exists", detailFor("uq_asset_toadie_references_ids"))
        assertEquals("Another owner has this team", detailFor("uq_owners_toadie_team"))
    }

    @Test
    fun `a second decision about one flow names the clash`() =
        assertEquals("This result is already said not to need this classification", detailFor("uq_lineage_exemptions_flow"))

    @Test
    fun `a second saved filter of one name on one page names the clash`() =
        assertEquals("You already have saved filters with this name on this page", detailFor("uq_saved_filters_owner_view_name_active"))

    @Test
    fun `an existing mapping keeps its wording and an unmapped index falls back to the generic detail`() {
        assertEquals("A user with this email already exists", detailFor("uq_users_email_active"))
        assertEquals("Resource already exists", detailFor("uq_something_future"))
    }
}
