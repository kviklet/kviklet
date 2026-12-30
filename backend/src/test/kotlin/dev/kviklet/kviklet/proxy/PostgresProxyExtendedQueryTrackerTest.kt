// This file is not MIT licensed
package dev.kviklet.kviklet.proxy

import dev.kviklet.kviklet.proxy.postgres.ExtendedQueryTracker
import dev.kviklet.kviklet.proxy.postgres.StatementTrackingException
import dev.kviklet.kviklet.proxy.postgres.TrackerClosedException
import dev.kviklet.kviklet.proxy.postgres.UnknownStatementException
import dev.kviklet.kviklet.proxy.postgres.messages.InvalidServerMessageException
import dev.kviklet.kviklet.proxy.postgres.messages.ServerMessageScanner
import dev.kviklet.kviklet.proxy.postgres.messages.Statement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class PostgresProxyExtendedQueryTrackerTest {
    private val tracker = ExtendedQueryTracker()

    private fun ExtendedQueryTracker.parse(name: String, query: String) = parse(name, Statement(query))

    private fun ExtendedQueryTracker.bind(portal: String, statement: String) =
        bind(portal, statement, emptyList(), emptyList())

    private fun ExtendedQueryTracker.server(types: String) = types.forEach { serverMessage(it) }

    private fun executedQuery(portal: String = ""): String? = tracker.execute(portal)?.statement?.query

    // Parses and binds in one answered batch, then returns what an Execute of the portal would run.
    private fun queryBehind(statement: String): String? {
        tracker.bind("", statement)
        val query = executedQuery()
        tracker.sync()
        tracker.server("2CZ")
        return query
    }

    @Test
    fun `an execution in the same batch as its Parse and Bind uses them before they are answered`() {
        tracker.parse("", "SELECT 1")
        tracker.bind("", "")

        assertEquals("SELECT 1", executedQuery())
    }

    @Test
    fun `a rejected Parse keeps the statement Postgres kept`() {
        tracker.parse("s1", "SELECT secret")
        tracker.sync()
        tracker.server("1Z")

        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("EZ")

        assertEquals("SELECT secret", queryBehind("s1"))
    }

    @Test
    fun `a rejected Bind keeps the portal Postgres kept`() {
        tracker.parse("secret", "SELECT secret")
        tracker.parse("decoy", "SELECT 1")
        tracker.bind("p1", "secret")
        tracker.sync()
        tracker.server("112Z")

        tracker.bind("p1", "decoy")
        tracker.sync()
        tracker.server("EZ")

        assertEquals("SELECT secret", executedQuery("p1"))
    }

    @Test
    fun `messages after an error are discarded up to the Sync`() {
        tracker.parse("s1", "SELECT secret")
        tracker.sync()
        tracker.server("1Z")

        tracker.parse("broken", "SELEC")
        tracker.close('S', "s1")
        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("EZ")

        assertEquals("SELECT secret", queryBehind("s1"))
    }

    @Test
    fun `messages sent after the error arrived are discarded up to the Sync`() {
        tracker.parse("s1", "SELECT secret")
        tracker.sync()
        tracker.server("1Z")

        tracker.parse("broken", "SELEC")
        tracker.server("E")
        tracker.parse("s1", "SELECT 1")
        // Postgres discards these, so an unknown name is not an error and nothing will run
        tracker.bind("", "broken")
        assertNull(tracker.execute(""))
        tracker.sync()
        tracker.server("Z")

        assertEquals("SELECT secret", queryBehind("s1"))
    }

    @Test
    fun `a simple Query after an error is discarded with the rest of the batch`() {
        tracker.parse("broken", "SELEC")
        tracker.query()
        tracker.sync()
        tracker.server("EZ")

        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("1Z")
        assertEquals("SELECT 1", queryBehind("s1"))
    }

    @Test
    fun `an error in a simple Query discards nothing`() {
        tracker.query()
        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("EZ1Z")

        assertEquals("SELECT 1", queryBehind("s1"))
    }

    @Test
    fun `the replies to a simple Query are not mistaken for replies to other messages`() {
        tracker.query()
        tracker.parse("s1", "SELECT 1")
        tracker.describe()
        tracker.sync()
        // Two result sets and an empty statement, then the answers to Parse, Describe and Sync
        tracker.server("TDCTDCIZ1tTZ")

        assertEquals("SELECT 1", queryBehind("s1"))
    }

    @Test
    fun `a closed statement is unknown`() {
        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("1Z")
        tracker.close('S', "s1")

        assertThrows(UnknownStatementException::class.java) { tracker.bind("", "s1") }
    }

    @Test
    fun `a portal that was never bound is unknown`() {
        assertThrows(UnknownStatementException::class.java) { tracker.execute("p1") }
    }

    @Test
    fun `an execution waits for the outcome of the previous batch`() {
        tracker.parse("s1", "SELECT secret")
        tracker.sync()
        tracker.server("1Z")
        tracker.parse("s1", "SELECT 1")
        tracker.sync()

        var query: String? = null
        val bound = CountDownLatch(1)
        val client = thread {
            tracker.bind("", "s1")
            query = executedQuery()
            bound.countDown()
        }
        assertFalse(bound.await(200, TimeUnit.MILLISECONDS), "The Bind must wait for the first batch")

        tracker.server("EZ")
        client.join(5000)
        assertEquals("SELECT secret", query)
    }

    @Test
    fun `closing the tracker releases a waiting client`() {
        tracker.sync()
        var failure: Throwable? = null
        val client = thread {
            failure = runCatching { tracker.execute("") }.exceptionOrNull()
        }

        tracker.close()
        client.join(5000)
        assertTrue(failure is TrackerClosedException)
    }

    @Test
    fun `a reply that matches no client message ends the tracking`() {
        tracker.parse("s1", "SELECT 1")

        assertThrows(StatementTrackingException::class.java) { tracker.server("2") }
        assertThrows(TrackerClosedException::class.java) { tracker.query() }
    }

    @Test
    fun `a ReadyForQuery nobody asked for ends the tracking`() {
        assertThrows(StatementTrackingException::class.java) { tracker.server("Z") }
    }

    @Test
    fun `a Sync sent before the copy data is ignored like Postgres ignores it`() {
        tracker.parse("", "COPY t FROM STDIN")
        tracker.bind("", "")
        tracker.execute("")
        tracker.sync()
        tracker.server("12G")
        tracker.copyEnd()
        tracker.sync()
        tracker.server("CZ")

        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("1Z")
        assertEquals("SELECT 1", queryBehind("s1"))
    }

    @Test
    fun `a copy that was ended before Postgres announced it is tracked the same way`() {
        tracker.parse("", "COPY t FROM STDIN")
        tracker.bind("", "")
        tracker.execute("")
        tracker.sync()
        tracker.copyEnd()
        tracker.sync()
        tracker.server("12GCZ")

        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("1Z")
        assertEquals("SELECT 1", queryBehind("s1"))
    }

    @Test
    fun `a failed copy discards up to the Sync after the copy`() {
        tracker.parse("", "COPY t FROM STDIN")
        tracker.bind("", "")
        tracker.execute("")
        tracker.sync()
        tracker.server("12G")
        tracker.server("E")
        tracker.copyEnd()
        tracker.sync()
        tracker.server("Z")

        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("1Z")
        assertEquals("SELECT 1", queryBehind("s1"))
    }

    @Test
    fun `a command sent during a copy ends the tracking`() {
        tracker.query()
        tracker.server("G")

        assertThrows(StatementTrackingException::class.java) { tracker.parse("s1", "SELECT 1") }
    }

    @Test
    fun `a CopyDone outside of a copy is ignored`() {
        tracker.query()
        tracker.copyEnd()
        tracker.parse("s1", "SELECT 1")
        tracker.sync()
        tracker.server("CZ1Z")

        assertEquals("SELECT 1", queryBehind("s1"))
    }

    private fun serverBytes(type: Char, bodySize: Int): ByteArray =
        ByteBuffer.allocate(5 + bodySize).put(type.code.toByte()).putInt(4 + bodySize).array()

    @Test
    fun `the scanner reports message types across arbitrary chunk boundaries`() {
        val stream = serverBytes('1', 0) + serverBytes('D', 20000) + serverBytes('C', 9) + serverBytes('Z', 1)
        for (chunkSize in listOf(1, 2, 3, 5, 7, 4096, stream.size)) {
            val scanner = ServerMessageScanner()
            val types = StringBuilder()
            stream.toList().chunked(chunkSize).forEach { chunk ->
                scanner.scan(chunk.toByteArray()) { types.append(it) }
            }
            assertEquals("1DCZ", types.toString(), "chunk size $chunkSize")
        }
    }

    @Test
    fun `the scanner rejects a message shorter than its own length field`() {
        val broken = ByteBuffer.allocate(5).put('Z'.code.toByte()).putInt(3).array()

        assertThrows(InvalidServerMessageException::class.java) { ServerMessageScanner().scan(broken) {} }
    }
}
