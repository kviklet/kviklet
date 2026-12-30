// This file is not MIT licensed
package dev.kviklet.kviklet.proxy

import dev.kviklet.kviklet.db.EventAdapter
import dev.kviklet.kviklet.db.ExecutionRequestAdapter
import dev.kviklet.kviklet.proxy.helpers.ProxyServerHandle
import dev.kviklet.kviklet.proxy.helpers.directConnectionFactory
import dev.kviklet.kviklet.proxy.helpers.startPostgresProxy
import dev.kviklet.kviklet.proxy.postgres.TargetPostgresSocketFactory
import dev.kviklet.kviklet.service.AwsRdsIamTokenProvider
import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.testcontainers.containers.PostgreSQLContainer
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.sql.Connection

// The audit log must record the query Postgres actually runs. Postgres does not apply every message
// a client sends: it rejects a Parse or Bind that reuses a name, and after an error it discards
// everything up to the next Sync. The proxy must keep the statement Postgres kept.
@SpringBootTest
@ActiveProfiles("test")
class PostgresProxyStatementTrackingTest {
    @Autowired
    lateinit var executionRequestAdapter: ExecutionRequestAdapter

    @Autowired
    lateinit var eventAdapter: EventAdapter
    private lateinit var directConnection: Connection
    private lateinit var proxy: ProxyServerHandle
    private lateinit var postgresContainer: PostgreSQLContainer<Nothing>

    @BeforeEach
    fun setup() {
        postgresContainer = PostgreSQLContainer<Nothing>("postgres:13").apply {
            withDatabaseName("testdb")
            withUsername("test")
            withPassword("test")
        }
        postgresContainer.start()
        this.directConnection = directConnectionFactory(postgresContainer)
        this.proxy = startPostgresProxy(postgresContainer, executionRequestAdapter, eventAdapter)
        directConnection.createStatement().executeUpdate("CREATE TABLE secrets (value TEXT)")
        directConnection.createStatement().executeUpdate("INSERT INTO secrets VALUES ('top-secret')")
        directConnection.createStatement().executeUpdate("CREATE TABLE copied (value TEXT)")
    }

    @AfterEach
    fun tearDown() {
        this.proxy.proxy.shutdownServer()
        this.directConnection.close()
        this.postgresContainer.stop()
    }

    private class ServerMessage(val type: Char, val body: ByteArray) {
        val text: String get() = String(body)
    }

    // A client that speaks the extended protocol by hand. pgjdbc performs the startup and SCRAM
    // handshake against the proxy, then the socket is driven directly.
    private class RawClient(port: Int) : AutoCloseable {
        private val socket: Socket = TargetPostgresSocketFactory(
            AuthenticationDetails.UserPassword("proxyUser", "proxyPassword"),
            "testdb",
            "localhost",
            port,
            "sslmode=disable",
            AwsRdsIamTokenProvider(),
        ).createTargetPgConnection().getPGStream().socket
        private val input = DataInputStream(socket.getInputStream())
        private val output = socket.getOutputStream()

        init {
            socket.soTimeout = 10_000
        }

        private fun message(type: Char, writeBody: DataOutputStream.() -> Unit = {}): ByteArray {
            val body = ByteArrayOutputStream()
            DataOutputStream(body).writeBody()
            val framed = ByteArrayOutputStream()
            DataOutputStream(framed).apply {
                writeByte(type.code)
                writeInt(body.size() + 4)
                write(body.toByteArray())
            }
            return framed.toByteArray()
        }

        private fun DataOutputStream.writeCString(value: String) {
            write(value.toByteArray())
            writeByte(0)
        }

        fun parse(statementName: String, query: String) = message('P') {
            writeCString(statementName)
            writeCString(query)
            writeShort(0)
        }

        fun bind(portalName: String, statementName: String) = message('B') {
            writeCString(portalName)
            writeCString(statementName)
            writeShort(0)
            writeShort(0)
            writeShort(0)
        }

        fun execute(portalName: String) = message('E') {
            writeCString(portalName)
            writeInt(0)
        }

        fun query(sql: String) = message('Q') { writeCString(sql) }

        fun closeStatement(statementName: String) = message('C') {
            writeByte('S'.code)
            writeCString(statementName)
        }

        fun sync() = message('S')

        fun copyData(data: String) = message('d') { write(data.toByteArray()) }

        fun copyDone() = message('c')

        // Sends the messages in one write.
        fun send(vararg messages: ByteArray) {
            output.write(messages.reduce { all, next -> all + next })
            output.flush()
        }

        fun read(): ServerMessage {
            val type = input.readByte().toInt().toChar()
            val body = ByteArray(input.readInt() - 4)
            input.readFully(body)
            return ServerMessage(type, body)
        }

        // Returns the server's replies up to and including the given number of ReadyForQuery messages.
        fun readUntilReady(readyCount: Int = 1): List<ServerMessage> {
            val replies = mutableListOf<ServerMessage>()
            while (replies.count { it.type == 'Z' } < readyCount) {
                replies.add(read())
            }
            return replies
        }

        fun roundTrip(vararg messages: ByteArray): List<ServerMessage> {
            send(*messages)
            return readUntilReady()
        }

        fun selectOne(): List<ServerMessage> = roundTrip(parse("", "SELECT 1"), bind("", ""), execute(""), sync())

        override fun close() {
            runCatching {
                output.write(message('X'))
                output.flush()
            }
            socket.close()
        }
    }

    private fun List<ServerMessage>.types() = map { it.type }

    // pgjdbc's connection setup statements and the transaction control statements are audited too.
    private fun auditedSelects() = proxy.eventService.rawQueries.filter { it.startsWith("SELECT") }

    @Test
    fun `a rejected Parse that reuses a statement name does not replace the audited query`() {
        RawClient(proxy.port).use { client ->
            val first = client.roundTrip(client.parse("s1", "SELECT value FROM secrets"), client.sync())
            assertEquals(listOf('1', 'Z'), first.types(), "The first Parse should succeed")

            val second = client.roundTrip(client.parse("s1", "SELECT 1"), client.sync())
            assertEquals(listOf('E', 'Z'), second.types(), "Postgres should reject the reused statement name")
            assertTrue(second.first().text.contains("prepared statement \"s1\" already exists"), second.first().text)

            val result = client.roundTrip(client.bind("", "s1"), client.execute(""), client.sync())
            assertEquals(listOf('2', 'D', 'C', 'Z'), result.types())
            assertTrue(result[1].text.contains("top-secret"), "Postgres should run the original statement")
        }

        assertEquals(listOf("SELECT value FROM secrets"), auditedSelects())
    }

    @Test
    fun `a rejected Bind that reuses a portal name does not replace the audited query`() {
        RawClient(proxy.port).use { client ->
            client.roundTrip(client.parse("secret", "SELECT value FROM secrets"), client.sync())
            client.roundTrip(client.parse("decoy", "SELECT 1"), client.sync())
            // Named portals only outlive a Sync inside a transaction, and the savepoint lets the
            // transaction continue after the rejected Bind.
            client.roundTrip(client.query("BEGIN"))
            val first = client.roundTrip(client.bind("p1", "secret"), client.sync())
            assertEquals(listOf('2', 'Z'), first.types(), "The first Bind should succeed")
            client.roundTrip(client.query("SAVEPOINT before_rebind"))

            val second = client.roundTrip(client.bind("p1", "decoy"), client.sync())
            assertEquals(listOf('E', 'Z'), second.types(), "Postgres should reject the reused portal name")
            assertTrue(second.first().text.contains("\"p1\" already exists"), second.first().text)
            client.roundTrip(client.query("ROLLBACK TO before_rebind"))

            val result = client.roundTrip(client.execute("p1"), client.sync())
            assertEquals(listOf('D', 'C', 'Z'), result.types(), result.joinToString { "${it.type}:${it.text}" })
            assertTrue(result[0].text.contains("top-secret"), "Postgres should run the original portal")
        }

        assertEquals(listOf("SELECT value FROM secrets"), auditedSelects())
    }

    // After an error Postgres discards every message up to the next Sync, so it never sees the
    // second Parse. The unnamed statement is what every driver reuses for each query.
    @Test
    fun `a Parse that Postgres skips after an error does not replace the unnamed statement`() {
        RawClient(proxy.port).use { client ->
            client.roundTrip(client.parse("", "SELECT value FROM secrets"), client.sync())

            val skipped = client.roundTrip(
                client.parse("broken", "SELEC"),
                client.parse("", "SELECT 1"),
                client.sync(),
            )
            assertEquals(listOf('E', 'Z'), skipped.types(), "Postgres should skip everything after the error")

            val result = client.roundTrip(client.bind("", ""), client.execute(""), client.sync())
            assertEquals(listOf('2', 'D', 'C', 'Z'), result.types(), result.joinToString { "${it.type}:${it.text}" })
            assertTrue(result[1].text.contains("top-secret"), "Postgres should run the original statement")
        }

        assertEquals(listOf("SELECT value FROM secrets"), auditedSelects())
    }

    @Test
    fun `a Close and Parse that Postgres skips after an error do not replace a named statement`() {
        RawClient(proxy.port).use { client ->
            client.roundTrip(client.parse("s1", "SELECT value FROM secrets"), client.sync())

            val skipped = client.roundTrip(
                client.parse("broken", "SELEC"),
                client.closeStatement("s1"),
                client.parse("s1", "SELECT 1"),
                client.sync(),
            )
            assertEquals(listOf('E', 'Z'), skipped.types(), "Postgres should skip everything after the error")

            val result = client.roundTrip(client.bind("", "s1"), client.execute(""), client.sync())
            assertEquals(listOf('2', 'D', 'C', 'Z'), result.types(), result.joinToString { "${it.type}:${it.text}" })
            assertTrue(result[1].text.contains("top-secret"), "Postgres should run the original statement")
        }

        assertEquals(listOf("SELECT value FROM secrets"), auditedSelects())
    }

    // Nothing has been answered yet when the proxy sees the Bind and Execute, so it has to wait for
    // the outcome of the first batch before it can know what "s1" is.
    @Test
    fun `a rejected Parse is not audited when the execution is sent before the rejection arrives`() {
        RawClient(proxy.port).use { client ->
            client.roundTrip(client.parse("s1", "SELECT value FROM secrets"), client.sync())

            client.send(
                client.parse("s1", "SELECT 1"),
                client.sync(),
                client.bind("", "s1"),
                client.execute(""),
                client.sync(),
            )
            val replies = client.readUntilReady(readyCount = 2)
            assertEquals(listOf('E', 'Z', '2', 'D', 'C', 'Z'), replies.types())
            assertTrue(replies[3].text.contains("top-secret"), "Postgres should run the original statement")
        }

        assertEquals(listOf("SELECT value FROM secrets"), auditedSelects())
    }

    @Test
    fun `messages Postgres discards after an error do not end the session`() {
        RawClient(proxy.port).use { client ->
            client.send(client.parse("broken", "SELEC"))
            assertEquals('E', client.read().type)

            // Postgres discards these, so the statement not existing is not a reason to close the session
            val skipped = client.roundTrip(client.bind("", "broken"), client.execute(""), client.sync())
            assertEquals(listOf('Z'), skipped.types())

            assertEquals(listOf('1', '2', 'D', 'C', 'Z'), client.selectOne().types())
        }

        assertEquals(listOf("SELECT 1"), auditedSelects())
    }

    @Test
    fun `a simple Query that Postgres discards after an error does not confuse the tracking`() {
        RawClient(proxy.port).use { client ->
            val skipped = client.roundTrip(
                client.parse("broken", "SELEC"),
                client.query("SELECT 2"),
                client.sync(),
            )
            assertEquals(listOf('E', 'Z'), skipped.types(), "Postgres should discard the Query as well")

            assertEquals(listOf('1', '2', 'D', 'C', 'Z'), client.selectOne().types())
        }
    }

    // Libpq sends a Sync right after the Execute without knowing that the statement is a COPY, and
    // Postgres ignores it while it reads the copy data.
    @Test
    fun `COPY FROM STDIN over the extended protocol works and is audited`() {
        RawClient(proxy.port).use { client ->
            client.send(
                client.parse("", "COPY copied FROM STDIN"),
                client.bind("", ""),
                client.execute(""),
                client.sync(),
            )
            assertEquals(listOf('1', '2', 'G'), List(3) { client.read().type })

            val finished = client.roundTrip(client.copyData("first\nsecond\n"), client.copyDone(), client.sync())
            assertEquals(listOf('C', 'Z'), finished.types())

            assertEquals(listOf('1', '2', 'D', 'C', 'Z'), client.selectOne().types())
        }

        val copied = directConnection.createStatement().executeQuery("SELECT count(*) FROM copied")
        assertTrue(copied.next())
        assertEquals(2, copied.getInt(1))
        proxy.eventService.assertAuditedQueryContains("COPY copied FROM STDIN")
    }

    @Test
    fun `a failed COPY FROM STDIN over the extended protocol does not confuse the tracking`() {
        RawClient(proxy.port).use { client ->
            client.send(
                client.parse("", "COPY copied FROM STDIN"),
                client.bind("", ""),
                client.execute(""),
                client.sync(),
            )
            assertEquals(listOf('1', '2', 'G'), List(3) { client.read().type })

            // Two columns for a one column table
            val failed = client.roundTrip(client.copyData("first\tsecond\n"), client.copyDone(), client.sync())
            assertEquals(listOf('E', 'Z'), failed.types())

            assertEquals(listOf('1', '2', 'D', 'C', 'Z'), client.selectOne().types())
        }
    }

    // Known limitation: SQL-level PREPARE and DEALLOCATE share their namespace with protocol-level
    // statements. Postgres accepts every step here, so its replies do not reveal that "s1" changed,
    // and the proxy would have to understand the SQL in the Query messages to notice.
    @Test
    @Disabled("Known limitation: a statement redefined through SQL PREPARE is audited with its original Parse text")
    fun `a statement redefined with SQL PREPARE is audited with the query it now holds`() {
        RawClient(proxy.port).use { client ->
            client.roundTrip(client.parse("s1", "SELECT 1"), client.sync())
            client.roundTrip(client.query("DEALLOCATE s1"))
            client.roundTrip(client.query("PREPARE s1 AS SELECT value FROM secrets"))

            val result = client.roundTrip(client.bind("", "s1"), client.execute(""), client.sync())
            assertEquals(listOf('2', 'D', 'C', 'Z'), result.types(), result.joinToString { "${it.type}:${it.text}" })
            assertTrue(result[1].text.contains("top-secret"), "Postgres should run the redefined statement")
        }

        assertEquals(listOf("SELECT value FROM secrets"), auditedSelects())
    }
}
