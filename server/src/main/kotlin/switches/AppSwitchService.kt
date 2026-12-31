package ch.nokillswit.switches

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.isLockNotAvailable
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.R2dbcException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** How long a save waits for another one of the same switch. */
private const val SAVE_WAIT_MILLIS = 5_000

val AppSwitchServiceKey = AttributeKey<AppSwitchService>("AppSwitchService")

/**
 * The rows of `app_switches`. Nothing read here is kept: each use reads the row, so every instance follows a change at its next
 * use. A switch with no row is off.
 */
class AppSwitchService(private val database: R2dbcDatabase) : AppSwitchGate {
    private suspend fun <T> transaction(block: suspend R2dbcTransaction.() -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) { block() }

    private suspend fun stored(switch: AppSwitch, forUpdate: Boolean = false): Boolean? =
        SqlText("SELECT enabled FROM app_switches WHERE name = ").bind(switch.name).sql(if (forUpdate) " FOR UPDATE" else "")
            .rows { it.bool("enabled") }.singleOrNull()

    override suspend fun isOn(switch: AppSwitch): Boolean = transaction { stored(switch) ?: false }

    override suspend fun current(switch: AppSwitch): AppSwitchNow = transaction {
        SqlText("SELECT enabled, updated_at FROM app_switches WHERE name = ").bind(switch.name)
            .rows { AppSwitchNow(it.bool("enabled"), it.longOrNull("updated_at")) }.singleOrNull()
            ?: AppSwitchNow(on = false, changedAt = null)
    }

    /** Every switch, in the order of [AppSwitch]. */
    suspend fun states(): List<AppSwitchState> = transaction {
        val stored = SqlText(
            "SELECT s.name, s.enabled, s.updated_at, u.name AS updated_by_name FROM app_switches s " +
                "LEFT JOIN users u ON u.id = s.updated_by",
        ).rows { row ->
            row.text("name") to Triple(row.bool("enabled"), row.longOrNull("updated_at"), row.textOrNull("updated_by_name"))
        }.toMap()
        AppSwitch.entries.map { switch ->
            val (enabled, updatedAt, updatedByName) = stored[switch.name] ?: Triple(false, null, null)
            AppSwitchState(switch, enabled, updatedAt, updatedByName)
        }
    }

    /**
     * Sets [switch] and answers what it was. A switch that is [enabled] already is not changed, neither who nor when. The row is
     * locked first, so that of two saves at once the second is told what the first one made of it; a lock that is not had in time
     * is a `409`, and nothing is written.
     */
    suspend fun set(switch: AppSwitch, enabled: Boolean, actingUserId: UInt?): Boolean = transaction {
        SqlText("SET LOCAL lock_timeout = $SAVE_WAIT_MILLIS").execute()
        try {
            write(switch, enabled, actingUserId)
        } catch (failure: R2dbcException) {
            if (!failure.isLockNotAvailable()) throw failure
            throw DatabaseBusyException("The switch is being changed. Nothing was changed; try again shortly", emptyList())
        }
    }

    private suspend fun write(switch: AppSwitch, enabled: Boolean, actingUserId: UInt?): Boolean {
        val previous = stored(switch, forUpdate = true) ?: restored(switch)
        if (previous != enabled) {
            SqlText("UPDATE app_switches SET enabled = ").bind(enabled)
                .sql(", updated_at = ").bind(System.currentTimeMillis())
                .sql(", updated_by = ").sql(actingUserId?.toString() ?: "NULL")
                .sql(" WHERE name = ").bind(switch.name)
                .execute()
        }
        return previous
    }

    /** Makes the row that was removed outside the application again, off as it reads, and locks it. */
    private suspend fun restored(switch: AppSwitch): Boolean {
        SqlText("INSERT INTO app_switches (name, enabled) VALUES (").bind(switch.name).sql(", FALSE) ON CONFLICT (name) DO NOTHING")
            .execute()
        return checkNotNull(stored(switch, forUpdate = true)) { "the row of ${switch.name} is gone" }
    }
}
