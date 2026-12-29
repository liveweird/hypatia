package ch.nokillswit

import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionReopenRequest
import ch.nokillswit.suggestions.linkContentHash
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import java.util.UUID
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * What the tests that approve suggestions share: an agent's key, a person who reviews, the helpers that read an asset's revision
 * and history, and the clock.
 */

/** A write key and its service account, as an agent suggests with them. */
internal class SuggestingKey(val clientId: UInt, val serviceUserId: UInt, val name: String)

/** A person (a plain USER) signed in, who decides. */
internal class ReviewerUser(val client: HttpClient, val id: UInt, val name: String)

/** Runs [block] with a fresh key and revokes it afterwards. */
internal suspend fun withSuggestingKey(block: suspend (SuggestingKey) -> Unit) {
    val owner = TestUsers.seed(uniqueEmail("suggesting-owner"), "pw", role = UserRole.ADMIN)
    val name = "suggesting-${UUID.randomUUID().toString().take(8)}"
    val created = TestIntegrationClients.service.create(name, owner, IntegrationScope.WRITE)
    try {
        block(SuggestingKey(created.id, created.serviceUserId, name))
    } finally {
        TestIntegrationClients.service.revoke(created.id)
    }
}

internal suspend fun ApplicationTestBuilder.reviewer(): ReviewerUser {
    val email = uniqueEmail("approver")
    val name = "Reviewer ${UUID.randomUUID().toString().take(8)}"
    val id = TestUsers.seed(email, "pw", name = name, role = UserRole.USER)
    return ReviewerUser(authedClient(email, "pw"), id, name)
}

internal suspend fun SuggestingKey.suggest(vararg facts: SuggestedFact) =
    TestSuggestions.service.suggest(clientId, serviceUserId, facts.toList(), Reach.EVERYTHING)

/**
 * A correction of [link] as the key has it waiting, inserted by SQL apart from `update_links`, with what such a row carries (a
 * LINK with the action CHANGE, the subject of a removal of the link, and the note and transformation the link would have). Returns its
 * id. It remembers what the link says now (`base_hash`), so it reads as changed once the link says something else.
 */
internal suspend fun SuggestingKey.correct(link: LinkResponse, note: String?, transformation: LinkTransformation? = null): UInt =
    suspendTransaction(sharedDatabaseForTests()) {
        val sql = SqlText(
            "INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, link_id, link_kind, " +
                "target_id, target_path, status, created_at, base_hash, text_value, transformation) VALUES (",
        ).bind(clientId).sql(", ").bind(serviceUserId).sql(", ").bind(link.source.id).sql(", ").bind(link.source.path)
            .sql(", 'LINK', 'CHANGE', ").bind("unlink:${link.id}").sql(", ").bind(link.id).sql(", ").bind(link.kind.name)
            .sql(", ").bind(link.target.id).sql(", ").bind(link.target.path).sql(", 'PENDING', ").bind(System.currentTimeMillis())
            // What the link says now, as the app remembers it of the reading its correction is made of.
            .sql(", (SELECT ${linkContentHash("l")} FROM asset_links l WHERE l.id = ").bind(link.id).sql("), ")
        note?.let { sql.bind(it) } ?: sql.sql("NULL")
        sql.sql(", ")
        transformation?.let { sql.bind(it.name) } ?: sql.sql("NULL")
        sql.sql(") RETURNING id").rows { it.id("id") }.single()
    }

/**
 * The `conditionStamp` of suggestion [id] as a person reads it in the list now; null where the list does not have it (no such
 * row, one that cannot be read, a deleted asset).
 */
internal suspend fun HttpClient.listedStamp(id: UInt): String? {
    val asset = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT asset_id FROM suggestions WHERE id = ").bind(id).rows { it.id("asset_id") }.singleOrNull()
    } ?: return null
    val response = get("/api/v1/suggestions?assetId=$asset&pageSize=100")
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return response.body<SuggestionPage>().items.singleOrNull { it.id == id }?.conditionStamp
}

/**
 * [request] as a person sends it who has just read suggestion [id] in the list: a forced one without a stamp gets the row's. One
 * the list does not have gets a stamp that is no row's, for a request that is refused before the stamp is looked at.
 */
internal suspend fun HttpClient.asRead(id: UInt, request: SuggestionApproveOneRequest): SuggestionApproveOneRequest =
    if (request.force && request.conditionStamp == null) {
        request.copy(conditionStamp = listedStamp(id) ?: "no-row")
    } else {
        request
    }

/** The ids of the key's suggestions, oldest first, whatever their status. */
internal suspend fun SuggestingKey.ids(): List<UInt> = suspendTransaction(sharedDatabaseForTests()) {
    SqlText("SELECT id FROM suggestions WHERE client_id = ").bind(clientId).sql(" ORDER BY id").rows { it.id("id") }
}

internal suspend fun executeSql(sql: String) = suspendTransaction(sharedDatabaseForTests()) { SqlText(sql).execute() }

/** The `decided_at` of the row of suggestion [id], which the list shows as `decidedAt`; 0 where there is no row or no decision. */
internal suspend fun decidedAtOf(id: UInt): Long = suspendTransaction(sharedDatabaseForTests()) {
    SqlText("SELECT COALESCE(decided_at, 0) AS decided_at FROM suggestions WHERE id = ").bind(id).rows { it.long("decided_at") }
        .singleOrNull() ?: 0L
}

/** Reopens suggestion [id], naming [decidedAt] as the rejection that was seen: unless a test says otherwise, the one that stands. */
internal suspend fun HttpClient.reopen(id: UInt, decidedAt: Long? = null): HttpResponse =
    postJson("/api/v1/suggestions/$id/reopen", SuggestionReopenRequest(decidedAt ?: decidedAtOf(id)))

internal suspend fun HttpClient.revision(asset: UInt) = assetDetail(asset).asset.revision

internal suspend fun HttpClient.eventCount(asset: UInt) = assetEvents(asset).size

/** The newest history line of [asset]. */
internal suspend fun HttpClient.lastEvent(asset: UInt) = assetEvents(asset).first()

/**
 * Waits until the clock has passed the millisecond of the newest history event and of the newest link, so that what is done next is
 * strictly later. A classification or link suggestion is judged by the events (and, for a removal, the links a database declared) at
 * or after it (same millisecond included, to fail closed), so a test that edits by hand and then suggests must not do both within
 * one millisecond. Polls the clock; nothing is slept for a fixed time.
 */
internal suspend fun settle() {
    val newest = suspendTransaction(sharedDatabaseForTests()) {
        SqlText(
            "SELECT GREATEST((SELECT COALESCE(max(created_at), 0) FROM asset_events), " +
                "(SELECT COALESCE(max(created_at), 0) FROM asset_links)) AS newest",
        ).rows { it.long("newest") }.single()
    }
    while (System.currentTimeMillis() <= newest) delay(1)
}

/**
 * [count] classifications inserted by SQL, so that the registry of a hundred, which every test of the suite shares, is not used
 * up through the route, with keys [keyLength] characters long (a long key makes a short list of them too long for a history
 * line). They are removed again with everything that names them, which no route does for a suggestion.
 */
internal suspend fun <T> withFillers(count: Int, keyLength: Int = 20, block: suspend (List<UInt>) -> T): T {
    val prefix = "appr-${UUID.randomUUID().toString().take(8)}-"
    try {
        suspendTransaction(sharedDatabaseForTests()) {
            for (n in 0 until count) {
                val key = (prefix + "n$n").padEnd(keyLength, 'x')
                SqlText("INSERT INTO classifications (key, name, category, color) VALUES (").bind(key).sql(", ")
                    .bind("Filler $n").sql(", 'OTHER', 'gray')").execute()
            }
        }
        val ids = suspendTransaction(sharedDatabaseForTests()) {
            SqlText("SELECT id FROM classifications WHERE key LIKE ").bind("$prefix%").sql(" ORDER BY id").rows { it.id("id") }
        }
        return block(ids)
    } finally {
        suspendTransaction(sharedDatabaseForTests()) {
            val named = SqlText("SELECT id FROM classifications WHERE key LIKE ").bind("$prefix%").rows { it.id("id") }
            if (named.isNotEmpty()) {
                SqlText("DELETE FROM suggestions WHERE classification_id = ").bindAnyId(named).execute()
                SqlText("DELETE FROM asset_classifications WHERE classification_id = ").bindAnyId(named).execute()
                SqlText("DELETE FROM classifications WHERE id = ").bindAnyId(named).execute()
            }
        }
    }
}
