// This file is not MIT licensed
package dev.kviklet.kviklet.proxy

import dev.kviklet.kviklet.db.EventAdapter
import dev.kviklet.kviklet.db.ExecutionRequestAdapter
import dev.kviklet.kviklet.proxy.core.ProxyServer
import dev.kviklet.kviklet.proxy.helpers.ProxyServerHandle
import dev.kviklet.kviklet.proxy.helpers.directConnectionFactory
import dev.kviklet.kviklet.proxy.helpers.startPostgresProxy
import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

// End-to-end database routing behavior of the Postgres proxy (issue #271):
// - Unpinned connection (databaseName = ""): honors the StartupMessage `database` parameter so clients
//   can switch databases (`\c`, UI tool database trees) while Postgres enforces DB-level CONNECT grants.
// - Pinned connection (databaseName = "testdb"): rejects requests for a different database with a clear
//   Postgres error instead of silently routing queries to the configured database.
@SpringBootTest
@ActiveProfiles("test")
class PostgresProxyDatabaseRoutingTest {
    @Autowired
    lateinit var executionRequestAdapter: ExecutionRequestAdapter

    @Autowired
    lateinit var eventAdapter: EventAdapter

    private val startedProxies = mutableListOf<ProxyServer>()
    private val openedConnections = mutableListOf<Connection>()

    companion object {
        private val postgresContainer = PostgreSQLContainer<Nothing>("postgres:13").apply {
            withDatabaseName("testdb")
            withUsername("test")
            withPassword("test")
        }

        @JvmStatic
        @BeforeAll
        fun startContainer() {
            postgresContainer.start()
            directConnectionFactory(postgresContainer).use { conn ->
                conn.createStatement().use { stmt ->
                    // Create a second database, a default database named after the upstream user ("test"),
                    // and a restricted database with CONNECT revoked from PUBLIC for DB-layer authz tests.
                    stmt.execute("CREATE DATABASE second_db")
                    stmt.execute("CREATE DATABASE test")
                    stmt.execute("CREATE DATABASE restricted_db")
                    stmt.execute("CREATE ROLE limited_user LOGIN PASSWORD 'limited_pass'")
                    stmt.execute("REVOKE CONNECT ON DATABASE restricted_db FROM PUBLIC")
                    stmt.execute("GRANT CONNECT ON DATABASE testdb TO limited_user")
                    stmt.execute("GRANT CONNECT ON DATABASE second_db TO limited_user")
                    stmt.execute("CREATE TABLE only_in_testdb (label TEXT)")
                    stmt.execute("INSERT INTO only_in_testdb VALUES ('from_testdb')")
                }
            }
            val secondProps = Properties().apply {
                setProperty("user", "test")
                setProperty("password", "test")
            }
            val host = postgresContainer.host
            val port = postgresContainer.getMappedPort(5432)
            val secondUrl = "jdbc:postgresql://$host:$port/second_db"
            DriverManager.getConnection(secondUrl, secondProps).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE TABLE only_in_second_db (label TEXT)")
                    stmt.execute("INSERT INTO only_in_second_db VALUES ('from_second_db')")
                }
            }
        }

        @JvmStatic
        @AfterAll
        fun stopContainer() {
            postgresContainer.stop()
        }
    }

    @AfterEach
    fun tearDown() {
        openedConnections.forEach { runCatching { it.close() } }
        openedConnections.clear()
        startedProxies.forEach { it.shutdownServer() }
        startedProxies.clear()
    }

    private fun startProxy(
        databaseName: String,
        connAuth: AuthenticationDetails = AuthenticationDetails.UserPassword("test", "test"),
    ): ProxyServerHandle {
        val handle = startPostgresProxy(
            postgresContainer,
            executionRequestAdapter,
            eventAdapter,
            connAuth = connAuth,
            databaseName = databaseName,
        )
        startedProxies.add(handle.proxy)
        return handle
    }

    private fun currentDatabase(conn: Connection): String = conn.createStatement().use { stmt ->
        stmt.executeQuery("SELECT current_database()").use { rs ->
            assertTrue(rs.next())
            rs.getString(1)
        }
    }

    private fun awaitConnectionCount(proxy: ProxyServer, expected: Int, timeoutMillis: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline && proxy.currentConnections != expected) {
            Thread.sleep(50)
        }
        assertEquals(expected, proxy.currentConnections)
    }

    @Test
    fun `unpinned session routes each client connection to its requested database`() {
        val handle = startProxy(databaseName = "")

        val connSecond = handle.connectToDatabase("second_db").also { openedConnections.add(it) }
        assertEquals("second_db", currentDatabase(connSecond))
        connSecond.createStatement().use { stmt ->
            stmt.executeQuery("SELECT label FROM only_in_second_db").use { rs ->
                assertTrue(rs.next())
                assertEquals("from_second_db", rs.getString("label"))
            }
        }

        // Simulates `\c testdb` in psql or expanding another database in DataGrip/DBeaver on the same session.
        val connFirst = handle.connectToDatabase("testdb").also { openedConnections.add(it) }
        assertEquals("testdb", currentDatabase(connFirst))
        connFirst.createStatement().use { stmt ->
            stmt.executeQuery("SELECT label FROM only_in_testdb").use { rs ->
                assertTrue(rs.next())
                assertEquals("from_testdb", rs.getString("label"))
            }
        }

        handle.eventService.assertQueryIsAuditedOnDatabase("SELECT label FROM only_in_second_db", "second_db")
        handle.eventService.assertQueryIsAuditedOnDatabase("SELECT label FROM only_in_testdb", "testdb")
        handle.eventService.assertQueryIsAuditedOnDatabase("SELECT current_database()", "second_db")
        handle.eventService.assertQueryIsAuditedOnDatabase("SELECT current_database()", "testdb")
    }

    @Test
    fun `unpinned session with omitted database falls back to upstream user default database`() {
        val handle = startProxy(databaseName = "")

        // pgjdbc sends `database = proxyUser` when the URL has no database segment; the proxy must treat
        // that as unspecified and fall back to the upstream DB user's default database ("test").
        val conn = handle.connectToDatabase("").also { openedConnections.add(it) }
        assertEquals("test", currentDatabase(conn))
        handle.eventService.assertQueryIsAuditedOnDatabase("SELECT current_database()", "test")
    }

    @Test
    fun `unpinned session surfaces Postgres error when requested database does not exist`() {
        val handle = startProxy(databaseName = "")

        val ex = assertThrows(PSQLException::class.java) {
            handle.connectToDatabase("does_not_exist")
        }
        assertEquals("3D000", ex.sqlState)
        assertTrue(ex.message!!.contains("does_not_exist"))
        awaitConnectionCount(handle.proxy, 0)
    }

    @Test
    fun `unpinned session enforces database-level CONNECT privileges via Postgres`() {
        val handle = startProxy(
            databaseName = "",
            connAuth = AuthenticationDetails.UserPassword("limited_user", "limited_pass"),
        )

        val allowedConn = handle.connectToDatabase("second_db").also { openedConnections.add(it) }
        assertEquals("second_db", currentDatabase(allowedConn))

        val ex = assertThrows(PSQLException::class.java) {
            handle.connectToDatabase("restricted_db")
        }
        assertEquals("42501", ex.sqlState)
        assertTrue(ex.message!!.contains("restricted_db"))
    }

    @Test
    fun `pinned session accepts matching database and omitted database`() {
        val handle = startProxy(databaseName = "testdb")

        val explicitConn = handle.connectToDatabase("testdb").also { openedConnections.add(it) }
        assertEquals("testdb", currentDatabase(explicitConn))

        val defaultConn = handle.connectToDatabase("").also { openedConnections.add(it) }
        assertEquals("testdb", currentDatabase(defaultConn))
    }

    @Test
    fun `pinned session rejects switching to a different database with a clear error`() {
        val handle = startProxy(databaseName = "testdb")

        val ex = assertThrows(PSQLException::class.java) {
            handle.connectToDatabase("second_db")
        }
        assertEquals("42501", ex.sqlState)
        assertTrue(ex.message!!.contains("testdb"))
        assertTrue(ex.message!!.contains("second_db"))
        awaitConnectionCount(handle.proxy, 0)
    }

    @Test
    fun `pinned session rejects wrong password with auth error even when database does not match`() {
        // Ensures database validation runs only after SASL auth so unauthenticated probes cannot learn
        // whether a session exists or which database it is pinned to.
        val handle = startProxy(databaseName = "testdb")

        val ex = assertThrows(PSQLException::class.java) {
            handle.connectToDatabase("second_db", password = "wrong-password")
        }
        assertEquals("28P01", ex.sqlState)
    }
}
