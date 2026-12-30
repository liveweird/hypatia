package ch.nokillswit

import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.mail.MailNotSentException
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.suggestions.MAIL_DATABASES
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionMail
import ch.nokillswit.suggestions.SuggestionMailKey
import ch.nokillswit.suggestions.SuggestionMailStore
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.WaitingInDatabase
import ch.nokillswit.suggestions.WaitingNow
import ch.nokillswit.suggestions.suggestionMailBody
import ch.nokillswit.suggestions.suggestionMailSubject
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

/**
 * The mail about suggestions that wait: who is due and when (24 hours, an hour of waiting, only what is new), that two instances never
 * write twice, what a failure puts back, and what the mail says. The catalog of the suite is shared, so what is judged is judged in a
 * time of its own: [base] lies a year beyond every suggestion any other test made, and a person starts from `told_until = base`
 * unless the test is about the start. What is told is compared with what the list shows at that moment, never with an absolute number.
 */
class SuggestionMailTest {
    private class Post : Mailer {
        val sent = CopyOnWriteArrayList<Triple<String, String, String>>()
        val attempts = AtomicInteger()

        /** What the mailer does next: take the message, certainly not take it, or take it and then fail, as a reply that never comes. */
        @Volatile
        var mode = Mode.TAKES

        enum class Mode { TAKES, REFUSES, TAKES_THEN_FAILS }

        override suspend fun send(to: String, subject: String, body: String) {
            attempts.incrementAndGet()
            if (mode == Mode.REFUSES) throw MailNotSentException(IllegalStateException("smtp says no to $to with a secret reason"))
            sent += Triple(to, subject, body)
            if (mode == Mode.TAKES_THEN_FAILS) throw java.io.IOException("the answer of $to never came, a secret reason")
        }
    }

    private class Person(val id: UInt, val email: String)

    private val database = sharedDatabaseForTests()
    private val store = SuggestionMailStore(database)
    private val post = Post()
    private val base = System.currentTimeMillis() + 400 * DAY

    /** The time of the schedules under test: each round reads it afresh, as it reads the clock. */
    @Volatile
    private var now = base
    private val schedule = SuggestionMail(store, fixedMail(post, "https://hypatia.example/")) { now }

    private suspend fun run(at: Long, round: SuggestionMail = schedule): Int {
        now = at
        return round.runDue()
    }

    private fun Post.to(person: Person) = sent.filter { it.first == person.email }

    /** A person who asked for the mail, as if they had had their last mail at [base] (nothing that waits yet is news), gone again after. */
    private suspend fun person(settled: Boolean = true, block: suspend (Person) -> Unit) {
        val email = uniqueEmail("digest")
        val id = TestUsers.seed(email, "pw", role = UserRole.USER, language = "en")
        try {
            TestUsers.service.setSuggestionMail(id, true)
            if (settled) state(id, nextAt = 0, toldUntil = base)
            block(Person(id, email))
        } finally {
            TestUsers.service.setSuggestionMail(id, false)
            TestUsers.softDelete(id)
        }
    }

    private suspend fun state(id: UInt, nextAt: Long, toldUntil: Long) = executeSql(
        "UPDATE users SET suggestion_mail_next_at = $nextAt, suggestion_mail_told_until = $toldUntil WHERE id = $id",
    )

    private suspend fun Person.nextAt() = scalar("suggestion_mail_next_at")

    private suspend fun Person.toldUntil() = scalar("suggestion_mail_told_until")

    private suspend fun Person.scalar(column: String): Long {
        val person = id
        return suspendTransaction(database) {
            SqlText("SELECT $column AS v FROM users WHERE id = ").bind(person).rows { it.long("v") }.single()
        }
    }

    /** The suggestions of the key as made at [at], whatever their real time. */
    private suspend fun SuggestingKey.madeAt(at: Long) = executeSql("UPDATE suggestions SET created_at = $at WHERE client_id = $clientId")

    private suspend fun shopWith(admin: HttpClient, block: suspend (DatabaseResponse) -> Unit) {
        val shop = admin.shopDatabase()
        try {
            block(shop)
        } finally {
            admin.delete("/api/v1/databases/${shop.id}")
        }
    }

    private suspend fun HttpClient.column(shop: DatabaseResponse, path: String) = assetAt(shop.id, "${shop.name}.public.$path").id

    private suspend fun listedTotal() =
        TestSuggestions.service.list(SuggestionFilter(), PageRequest(1, 1, listOf(SortField("id", descending = false)))).total

    private fun scenario(block: suspend (admin: HttpClient, shop: DatabaseResponse, key: SuggestingKey) -> Unit) = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        shopWith(admin) { shop -> withSuggestingKey { key -> block(admin, shop, key) } }
    }

    @Test
    fun `a person is written to at most once a day, and only when something new has waited an hour`() = scenario { admin, shop, key ->
        person { me ->
            val email = admin.column(shop, "customers.email")
            key.suggest(SuggestedDescription(email, "The address"))
            key.madeAt(base + 10 * MINUTE)

            assertEquals(0, run(base + 20 * MINUTE), "ten minutes of waiting is not enough: a run may still be bringing more")
            assertEquals(0, run(base + 69 * MINUTE), "59 minutes")
            assertEquals(emptyList(), post.to(me))
            val first = base + 70 * MINUTE
            assertEquals(1, run(first))
            assertEquals(1, post.to(me).size)
            assertEquals(first + DAY, me.nextAt())
            assertEquals(first, me.toldUntil())

            // Something new waits at last, but the day is not over.
            key.suggest(SuggestedDescription(admin.column(shop, "customers.name"), "The name"))
            key.madeAt(base + 80 * MINUTE)
            assertEquals(0, run(first + DAY - 1))
            val second = first + DAY
            assertEquals(1, run(second))
            assertEquals(2, post.to(me).size)

            // What was told of is not news again, however long it waits.
            assertEquals(0, run(second + 5 * DAY))
            assertEquals(2, post.to(me).size)
        }
    }

    @Test
    fun `a rejected suggestion that a person reopens is not new`() = scenario { admin, shop, key ->
        person { me ->
            key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
            key.madeAt(base + 10 * MINUTE)
            val first = base + 2 * HOUR
            assertEquals(1, run(first))
            val id = key.ids().single()
            val rejection = admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(id)))
            assertEquals(HttpStatusCode.OK, rejection.status, rejection.bodyAsText())

            val reopening = admin.reopen(id)
            assertEquals(HttpStatusCode.NoContent, reopening.status, reopening.bodyAsText())

            // It keeps the time it was first made at, which the person was told of.
            assertEquals(0, run(first + 2 * DAY))
            assertEquals(1, post.to(me).size)
        }
    }

    @Test
    fun `the correction of a suggestion is not new`() = scenario { admin, shop, key ->
        person { me ->
            val email = admin.column(shop, "customers.email")
            key.suggest(SuggestedDescription(email, "First wording"))
            key.madeAt(base + 10 * MINUTE)
            val first = base + 2 * HOUR
            assertEquals(1, run(first))

            // A correction is a new row that keeps the time of the first suggestion.
            key.suggest(SuggestedDescription(email, "Better wording"))
            assertEquals(0, run(first + 2 * DAY))
            assertEquals(1, post.to(me).size)
        }
    }

    @Test
    fun `what already waits is new when the choice is turned on, and turning it off and on does not get around the day`() =
        scenario { admin, shop, key ->
            person(settled = false) { me ->
                key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
                key.madeAt(base + 10 * MINUTE)

                val first = base + 2 * HOUR
                assertEquals(1, run(first), "everything that waited counted as new at the start")
                assertEquals(first + DAY, me.nextAt())

                TestUsers.service.setSuggestionMail(me.id, false)
                assertEquals(0, run(first + 2 * DAY), "off is off")
                TestUsers.service.setSuggestionMail(me.id, true)
                assertEquals(0, me.toldUntil(), "turned on again, what waits is news again")
                assertEquals(first + DAY, me.nextAt(), "and the day stays")
                assertEquals(0, run(first + DAY - 1))
                assertEquals(1, run(first + DAY))
                assertEquals(2, post.to(me).size)
            }
        }

    @Test
    fun `a mail that cannot leave gives the claim back and is tried again after an hour, not every round`() = scenario { admin, shop, key ->
        person { me ->
            key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
            key.madeAt(base + 10 * MINUTE)
            val at = base + 2 * HOUR
            post.mode = Post.Mode.REFUSES

            withAuditCapture { capture ->
                assertEquals(0, run(at))
                assertEquals(1, post.attempts.get())
                assertEquals(at + HOUR, me.nextAt())
                assertEquals(base, me.toldUntil(), "what was news is news again")
                val failed = assertNotNull(capture.awaitEvent { it.message == "suggestion_mail.send_failed" })
                assertTrue(failed.hasKeyValue("userId", me.id.toLong()))
                assertTrue(failed.hasKeyValue("errorType", "IllegalStateException"))
                assertFalse("secret reason" in capture.text() || me.email in capture.text(), "no provider text and no address in the log")

                assertEquals(0, run(at + 59 * MINUTE))
                assertEquals(1, post.attempts.get(), "not tried on every round")
                post.mode = Post.Mode.TAKES
                assertEquals(1, run(at + HOUR))
                assertEquals(1, post.to(me).size)
                val sent = assertNotNull(
                    capture.awaitEvent { it.message == "suggestion_mail.sent" && it.hasKeyValue("userId", me.id.toLong()) },
                )
                assertTrue(sent.keyValuePairs.none { it.value is String && me.email in it.value.toString() })
            }
        }
    }

    @Test
    fun `a mail that may have been taken is never sent again, and says so apart from one that was not`() = scenario { admin, shop, key ->
        person { me ->
            key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
            key.madeAt(base + 10 * MINUTE)
            val at = base + 2 * HOUR
            post.mode = Post.Mode.TAKES_THEN_FAILS

            withAuditCapture { capture ->
                assertEquals(0, run(at), "nothing is counted as sent that is not known to have been")
                assertEquals(1, post.to(me).size, "the server had it")
                val uncertain = assertNotNull(capture.awaitEvent { it.message == "suggestion_mail.send_uncertain" })
                assertTrue(uncertain.hasKeyValue("userId", me.id.toLong()))
                assertTrue(uncertain.hasKeyValue("errorType", "IOException"))
                assertFalse("secret reason" in capture.text() || me.email in capture.text())
                assertEquals(0, capture.events.count { it.message == "suggestion_mail.send_failed" })
            }
            assertEquals(at + DAY, me.nextAt(), "the claim stays")
            assertEquals(at, me.toldUntil())
            post.mode = Post.Mode.TAKES
            for (later in listOf(at + HOUR, at + 2 * HOUR, at + DAY - 1)) assertEquals(0, run(later))
            assertEquals(1, post.to(me).size, "exactly once")
            assertEquals(1, post.attempts.get())
        }
    }

    @Test
    fun `a claim is given back only while it is still the person's last word`() = scenario { admin, shop, key ->
        person { me ->
            key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
            key.madeAt(base + 10 * MINUTE)
            val at = base + 2 * HOUR
            val claim = checkNotNull(store.claimNext(at, 0u))
            assertEquals(me.id, claim.userId)
            assertEquals(at, me.toldUntil())

            // The person turned the choice off and on again meanwhile: that is a fresh start, and what waits is news again.
            TestUsers.service.setSuggestionMail(me.id, false)
            TestUsers.service.setSuggestionMail(me.id, true)
            store.release(claim, nextAt = at + HOUR)
            assertEquals(0, me.toldUntil(), "the fresh start is kept")
            assertEquals(at + DAY, me.nextAt(), "and so is the day")

            // A claim that is still the last word is given back as it was, with the time asked for.
            val second = checkNotNull(store.claimNext(at + DAY, 0u))
            assertEquals(0, second.previousToldUntil)
            store.release(second, nextAt = at + DAY + HOUR)
            assertEquals(0, me.toldUntil())
            assertEquals(at + DAY + HOUR, me.nextAt())
        }
    }

    @Test
    fun `what was decided between the claim and the mail gives the claim back as it was, and a later suggestion is mailed`() =
        scenario { admin, shop, key ->
            class NothingWaits(database: org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase) : SuggestionMailStore(database) {
                override suspend fun waitingNow(limit: Int) = WaitingNow(0, emptyList(), 0)
            }
            person { me ->
                key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
                key.madeAt(base + 10 * MINUTE)
                val at = base + 2 * HOUR
                val decided = SuggestionMail(NothingWaits(database), fixedMail(post, publicUrl = null)) { at }
                assertEquals(0, decided.runDue())
                assertEquals(emptyList(), post.to(me))
                assertEquals(0, post.attempts.get())
                assertEquals(0, me.nextAt(), "as it was")
                assertEquals(base, me.toldUntil(), "as it was")

                key.suggest(SuggestedDescription(admin.column(shop, "customers.name"), "The name"))
                key.madeAt(base + 30 * MINUTE)
                assertEquals(1, run(at + 5 * MINUTE))
                assertEquals(1, post.to(me).size)
            }
        }

    @Test
    fun `a clock that was ahead once does not silence a person until the real time catches up`() = scenario { admin, shop, key ->
        person { me ->
            val column = admin.column(shop, "customers.email")
            key.suggest(SuggestedDescription(column, "The address"))
            // The last claim was made by a clock nine days ahead: its day and its time told of are far in the future.
            val ahead = base + 9 * DAY
            state(me.id, nextAt = ahead + DAY, toldUntil = ahead)
            val at = base + 3 * HOUR

            key.madeAt(base + 10 * MINUTE)
            assertEquals(0, run(at), "what waited long enough before the trouble is not made up for")
            assertEquals(ahead + DAY, me.nextAt(), "and nothing was claimed")

            key.madeAt(base + 90 * MINUTE)
            assertEquals(1, run(at), "news of the last hours counts, a day that lies past the next one is due")
            assertEquals(at + DAY, me.nextAt(), "the true time is back")
            assertEquals(at, me.toldUntil())
            assertEquals(0, run(at + DAY - 1))
        }
    }

    @Test
    fun `rounds that run at once write one mail`() = scenario { admin, shop, key ->
        person { me ->
            key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
            key.madeAt(base + 10 * MINUTE)
            val at = base + 2 * HOUR
            now = at
            val rivals = List(8) { SuggestionMail(SuggestionMailStore(database), fixedMail(post, publicUrl = null)) { at } }
            withTimeout(60_000) {
                coroutineScope { rivals.map { async(Dispatchers.Default) { it.runDue() } }.awaitAll() }
            }
            assertEquals(1, post.to(me).size)
            assertEquals(at + DAY, me.nextAt())
        }
    }

    @Test
    fun `an instance whose clock is a little behind does not write again`() = scenario { admin, shop, key ->
        person { me ->
            key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
            key.madeAt(base + 10 * MINUTE)
            val at = base + 100 * MINUTE
            assertEquals(1, run(at))
            // The claim lies a little after what these instances call now: that is no clock that went wrong.
            listOf(1L, 50L, 5 * MINUTE).forEach { behind -> assertEquals(0, run(at - behind), "$behind ms behind") }
            assertEquals(1, post.to(me).size)
            assertEquals(at + DAY, me.nextAt())
        }
    }

    @Test
    fun `nobody is written to who turned it off, was deleted or is no person`() = scenario { admin, shop, key ->
        key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
        key.madeAt(base + 10 * MINUTE)
        val at = base + 2 * HOUR
        person { off ->
            TestUsers.service.setSuggestionMail(off.id, false)
            person { gone ->
                TestUsers.softDelete(gone.id)
                val account = TestUsers.seedServiceAccount("digest-bot", uniqueEmail("digest-bot").replace("@test", "@hypatia.invalid"))
                // The table refuses a service account that has chosen it, so that no code path can sign one up.
                val refused = assertFailsWith<Exception> { executeSql("UPDATE users SET suggestion_mail = TRUE WHERE id = $account") }
                val chain = generateSequence<Throwable>(refused) { it.cause }
                assertTrue(chain.any { "ck_users_suggestion_mail_human" in it.message.orEmpty() })

                run(at)
                assertEquals(emptyList(), post.to(off))
                assertEquals(emptyList(), post.to(gone))
            }
        }
    }

    @Test
    fun `the mail says what the list shows, leaves out what the list leaves out, never a suggested text`() = scenario { admin, shop, key ->
        val marker = "TOPSECRET-${System.nanoTime()}"
        val email = admin.column(shop, "customers.email")
        val name = admin.column(shop, "customers.name")
        key.suggest(SuggestedDescription(email, "The address, $marker"), SuggestedDescription(name, "The name, $marker"))
        key.madeAt(base + 10 * MINUTE)
        val second = admin.shopDatabase()
        try {
            val elsewhere = admin.column(second, "customers.email")
            key.suggest(SuggestedDescription(elsewhere, "Elsewhere, $marker"))
            key.madeAt(base + 10 * MINUTE)
            val damaged = suspendTransaction(database) {
                SqlText("SELECT min(id) AS v FROM suggestions WHERE client_id = ").bind(key.clientId)
                    .sql(" AND asset_id = ").bind(name).rows { it.long("v") }.single()
            }

            person { me ->
                // The same number as the list: a damaged row and a deleted database are out of both.
                suspend fun waited() = store.waitingNow(limit = 10_000)
                assertEquals(listedTotal(), waited().total)
                val whole = waited()
                assertEquals(2, whole.largest.single { it.name == shop.name }.count)
                assertEquals(1, whole.largest.single { it.name == second.name }.count)

                try {
                    executeSql("UPDATE suggestions SET kind = 'BOGUS' WHERE id = $damaged")
                    DamagedRows.forget()
                    assertEquals(listedTotal(), waited().total)
                    assertEquals(whole.total - 1, waited().total)
                    admin.delete("/api/v1/databases/${second.id}")
                    assertEquals(listedTotal(), waited().total)
                    assertEquals(whole.total - 2, waited().total)
                    assertTrue(waited().largest.none { it.name == second.name })
                } finally {
                    executeSql("UPDATE suggestions SET kind = 'DESCRIPTION' WHERE id = $damaged")
                    DamagedRows.forget()
                }

                val total = listedTotal()
                assertEquals(1, run(base + 2 * HOUR))
                val (to, subject, body) = post.to(me).single()
                assertEquals(me.email, to)
                assertEquals("Hypatia: $total suggestions wait for a decision", subject)
                assertContains(body, "$total suggestions wait for a decision.")
                assertContains(body, "https://hypatia.example/suggestions")
                assertContains(body, "at most once a day")
                val everything = "$subject\n$body"
                for (secret in listOf(marker, key.name, "customers.email", "customers.name", "The address", "The name")) {
                    assertFalse(secret in everything, "the mail must not carry $secret")
                }
            }
        } finally {
            admin.delete("/api/v1/databases/${second.id}")
        }
    }

    @Test
    fun `a mail names the databases with the most, at most twenty`() = scenario { admin, shop, key ->
        key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
        val named = store.waitingNow()
        assertTrue(named.largest.size <= MAIL_DATABASES)
        assertTrue(named.databases >= named.largest.size)
        assertEquals(named.largest.sortedByDescending { it.count }.map { it.count }, named.largest.map { it.count })
        assertEquals(named.total, store.waitingNow(limit = 10_000).total)
    }

    @Test
    fun `the clock writes to whoever is due`() = testApplication {
        configureApp("suggestions.mailTickSeconds" to "1")
        startApplication()
        assertNotNull(application.attributes.getOrNull(SuggestionMailKey))
        val admin = catalogAdmin()
        shopWith(admin) { shop ->
            withSuggestingKey { key ->
                key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
                key.madeAt(System.currentTimeMillis() - 2 * HOUR)
                person(settled = false) { me ->
                    withTimeout(30_000) { while (me.nextAt() == 0L) delay(100) }
                    assertTrue(me.nextAt() > System.currentTimeMillis())
                }
            }
        }
    }

    @Test
    fun `while mail is off a round claims nothing, and the running clock writes once it is on`() = testApplication {
        val rounds = AtomicInteger()
        val gate = AtomicReference<MailNow?>(null)
        configureApp("suggestions.mailTickSeconds" to "1")
        mailGate {
            rounds.incrementAndGet()
            gate.get()
        }
        startApplication()
        val admin = catalogAdmin()
        shopWith(admin) { shop ->
            withSuggestingKey { key ->
                key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
                key.madeAt(System.currentTimeMillis() - 2 * HOUR)
                person(settled = false) { me ->
                    // Two more rounds ask: the first of them began after the person was due, and has ended when the second asks.
                    val before = rounds.get()
                    withTimeout(30_000) { while (rounds.get() < before + 2) delay(100) }
                    assertEquals(0, me.nextAt(), "nobody was claimed")
                    assertEquals(0, me.toldUntil())

                    gate.set(MailNow(post, "https://hypatia.example"))
                    withTimeout(30_000) { while (post.to(me).isEmpty()) delay(100) }
                    assertContains(post.to(me).single().third, "https://hypatia.example/suggestions")
                }
            }
        }
    }

    @Test
    fun `a switch-off in the middle of a round counts before the next claim`() = scenario { admin, shop, key ->
        person { first ->
            person { second ->
                key.suggest(SuggestedDescription(admin.column(shop, "customers.email"), "The address"))
                key.madeAt(base + MINUTE)
                // Off as soon as one of the two has been written to.
                val switchedOff = SuggestionMail(
                    store,
                    { if (post.to(first).size + post.to(second).size > 0) null else MailNow(post, null) },
                ) { now }
                run(base + 2 * HOUR, switchedOff)
                assertEquals(1, post.to(first).size + post.to(second).size)
                val other = if (post.to(first).isEmpty()) first else second
                assertEquals(0, other.nextAt(), "not claimed")
                assertEquals(base, other.toldUntil())
            }
        }
    }

    @Test
    fun `a subject says the total only, in the person's language with the forms of Polish`() {
        assertEquals("Hypatia: 1 suggestion waits for a decision", suggestionMailSubject(1, "en"))
        assertEquals("Hypatia: 2 suggestions wait for a decision", suggestionMailSubject(2, "en"))
        assertEquals("Hypatia: na decyzję czeka 1 propozycja", suggestionMailSubject(1, "pl"))
        assertEquals("Hypatia: na decyzję czekają 2 propozycje", suggestionMailSubject(2, "pl"))
        assertEquals("Hypatia: na decyzję czeka 5 propozycji", suggestionMailSubject(5, "pl"))
        assertEquals("Hypatia: na decyzję czekają 22 propozycje", suggestionMailSubject(22, "pl"))
        assertEquals("Hypatia: na decyzję czeka 12 propozycji", suggestionMailSubject(12, "pl"))
        assertEquals("Hypatia: na decyzję czeka 112 propozycji", suggestionMailSubject(112, "pl"))
        assertEquals("Hypatia: na decyzję czekają 104 propozycje", suggestionMailSubject(104, "pl"))
        assertEquals("Hypatia: na decyzję czeka 25 propozycji", suggestionMailSubject(25, "pl"))
        assertEquals("Hypatia: 3 suggestions wait for a decision", suggestionMailSubject(3, "de"), "English for what is not known")
    }

    @Test
    fun `a body lists the databases, counts the rest and keeps a name on its line`() {
        val twenty = List(20) { WaitingInDatabase("db$it", 20L - it) }
        val waiting = WaitingNow(total = 500, largest = twenty, databases = 23)
        val english = suggestionMailBody("Ola", waiting, "https://hypatia.example", "en")
        assertContains(english, "500 suggestions wait for a decision.")
        assertContains(english, "- db0: 20\n")
        assertContains(english, "- db19: 1\n")
        assertContains(english, "and 3 more databases\n")
        assertContains(english, "https://hypatia.example/suggestions\n")
        assertEquals(20, english.lines().count { it.startsWith("- ") })

        val forms = listOf(1 to "i jeszcze 1 baza", 2 to "i jeszcze 2 bazy", 5 to "i jeszcze 5 baz", 22 to "i jeszcze 22 bazy")
        for ((rest, expected) in forms) {
            val polish = suggestionMailBody("Ola", WaitingNow(500, twenty, 20L + rest), null, "pl")
            assertContains(polish, "$expected\n")
            assertContains(polish, "Na decyzję czeka 500 propozycji.")
            assertFalse("/suggestions" in polish, "no link without an address of the deployment")
        }
        val single = suggestionMailBody("Ola", WaitingNow(1, listOf(WaitingInDatabase("a", 1)), 1), null, "en")
        assertContains(single, "1 suggestion waits for a decision.")
        assertContains(single, "- a: 1\n")
        assertFalse("more" in single, "nothing is left over")

        // A database's name is somebody's own text: no line break, no header, no carriage return gets through.
        val hostile = WaitingNow(2, listOf(WaitingInDatabase("x\r\nBcc: boss@example.com\u0000", 2)), 1)
        val body = suggestionMailBody("Ola\nAndrzej", hostile, null, "en")
        assertContains(body, "- xBcc: boss@example.com: 2\n")
        assertFalse(body.lines().any { it.startsWith("Bcc:") })
        assertFalse('\r' in body || '\u0000' in body)
    }
}
