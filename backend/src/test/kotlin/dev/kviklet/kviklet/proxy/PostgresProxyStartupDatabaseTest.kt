// This file is not MIT licensed
package dev.kviklet.kviklet.proxy

import dev.kviklet.kviklet.helper.ExecutionRequestFactory
import dev.kviklet.kviklet.proxy.core.ProxySession
import dev.kviklet.kviklet.proxy.postgres.DatabaseNotAllowedException
import dev.kviklet.kviklet.proxy.postgres.messages.startupMessageDatabase
import dev.kviklet.kviklet.proxy.postgres.resolveTargetDatabase
import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import dev.kviklet.kviklet.service.dto.DatasourceType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class PostgresProxyStartupDatabaseTest {

    private fun startupMessage(vararg params: Pair<String, String>): ByteArray {
        val body = ByteArrayOutputStream()
        for ((key, value) in params) {
            body.write(key.toByteArray(Charsets.UTF_8))
            body.write(0)
            body.write(value.toByteArray(Charsets.UTF_8))
            body.write(0)
        }
        body.write(0)
        val payload = body.toByteArray()
        val buffer = ByteBuffer.allocate(8 + payload.size)
        buffer.putInt(8 + payload.size)
        buffer.putInt(196608) // protocol version 3.0
        buffer.put(payload)
        return buffer.array()
    }

    private fun session(databaseName: String, username: String = "kviklet_abc123def456"): ProxySession = ProxySession(
        username = username,
        password = "secret",
        executionRequest = ExecutionRequestFactory().createDatasourceExecutionRequest(),
        userId = "user-1",
        targetHost = "localhost",
        targetPort = 5432,
        databaseName = databaseName,
        datasourceType = DatasourceType.POSTGRESQL,
        authenticationDetails = AuthenticationDetails.UserPassword("pguser", "pgpass"),
    )

    @Test
    fun `startupMessageDatabase extracts the database parameter`() {
        val frame = startupMessage("user" to "proxyUser", "database" to "analytics")

        assertEquals("analytics", startupMessageDatabase(frame, frame.size))
    }

    @Test
    fun `startupMessageDatabase returns null when database parameter is absent`() {
        val frame = startupMessage("user" to "proxyUser", "application_name" to "psql")

        assertNull(startupMessageDatabase(frame, frame.size))
    }

    @Test
    fun `startupMessageDatabase ignores a parameter value equal to database`() {
        val frame = startupMessage("application_name" to "database", "fake" to "x", "database" to "real_db")

        assertEquals("real_db", startupMessageDatabase(frame, frame.size))
    }

    @Test
    fun `startupMessageDatabase survives an empty-valued parameter before database`() {
        val frame = startupMessage("application_name" to "", "database" to "real_db")

        assertEquals("real_db", startupMessageDatabase(frame, frame.size))
    }

    @Test
    fun `pinned session accepts matching requested database`() {
        val s = session(databaseName = "prod_app")

        assertEquals("prod_app", resolveTargetDatabase(s, "prod_app"))
    }

    @Test
    fun `pinned session defaults to configured database when client omits database or sends proxy username`() {
        val s = session(databaseName = "prod_app", username = "kviklet_abc123def456")

        assertEquals("prod_app", resolveTargetDatabase(s, null))
        assertEquals("prod_app", resolveTargetDatabase(s, ""))
        assertEquals("prod_app", resolveTargetDatabase(s, "kviklet_abc123def456"))
    }

    @Test
    fun `pinned session rejects a different requested database`() {
        val s = session(databaseName = "prod_app")

        val ex = assertThrows(DatabaseNotAllowedException::class.java) {
            resolveTargetDatabase(s, "other_db")
        }
        assertEquals("other_db", ex.requestedDatabase)
        assertEquals("prod_app", ex.allowedDatabase)
        assertTrue(ex.message!!.contains("prod_app"))
        assertTrue(ex.message!!.contains("other_db"))
    }

    @Test
    fun `unpinned session routes to whatever database the client requested`() {
        val s = session(databaseName = "")

        assertEquals("analytics", resolveTargetDatabase(s, "analytics"))
        assertEquals("billing", resolveTargetDatabase(s, "billing"))
    }

    @Test
    fun `unpinned session falls back to empty database when client omits database or sends proxy username`() {
        val s = session(databaseName = "", username = "kviklet_abc123def456")

        assertEquals("", resolveTargetDatabase(s, null))
        assertEquals("", resolveTargetDatabase(s, ""))
        assertEquals("", resolveTargetDatabase(s, "kviklet_abc123def456"))
    }
}
