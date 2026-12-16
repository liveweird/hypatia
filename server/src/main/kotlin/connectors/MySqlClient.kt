package ch.nokillswit.connectors

import java.sql.Connection
import java.sql.SQLException
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.Statement
import org.mariadb.jdbc.client.Completion
import org.mariadb.jdbc.client.impl.StandardClient
import org.mariadb.jdbc.client.result.StreamingResult
import org.mariadb.jdbc.client.util.ClosableLock
import org.mariadb.jdbc.message.ClientMessage
import org.mariadb.jdbc.util.constants.ServerStatus

/**
 * MariaDB's client for a server nobody vouches for. What the driver builds of an answer takes many times the bytes that were sent, so
 * the limit on those ([MeteredSocket]) does not protect the heap alone: a statement gets one result, and one that did not ask for its
 * rows in portions gets [MAX_UNASKED_ROWS] at most.
 */
internal class MySqlClient private constructor(configuration: Configuration, lock: ClosableLock) :
    StandardClient(configuration, configuration.addresses().single(), lock, false) {

    @Suppress("LongParameterList") // the driver's
    override fun readPacket(
        stmt: Statement?,
        message: ClientMessage,
        fetchSize: Int,
        maxRows: Long,
        resultSetConcurrency: Int,
        resultSetType: Int,
        closeOnCompletion: Boolean,
    ): Completion {
        // The end of the last result announced another one.
        if (context != null && context.serverStatus and ServerStatus.MORE_RESULTS_EXISTS.toInt() != 0) tooMuch("a second result")
        val rows = if (fetchSize == 0) MAX_UNASKED_ROWS else fetchSize
        val answer = super.readPacket(stmt, message, rows, maxRows, resultSetConcurrency, resultSetType, closeOnCompletion)
        if (fetchSize == 0 && answer is StreamingResult && !answer.loaded()) tooMuch("more than $MAX_UNASKED_ROWS rows")
        return answer
    }

    private fun tooMuch(what: String): Nothing = throw SQLException("Too much", TooMuchReceivedException("It sent $what"))

    companion object {
        private const val MAX_UNASKED_ROWS = 100

        fun connect(configuration: Configuration): Connection {
            val lock = ClosableLock()
            return org.mariadb.jdbc.Connection(configuration, lock, MySqlClient(configuration, lock))
        }
    }
}
