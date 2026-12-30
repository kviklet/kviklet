// This file is not MIT licensed
package dev.kviklet.kviklet.proxy.postgres

import dev.kviklet.kviklet.proxy.postgres.messages.Statement
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class Portal(val statement: Statement) {
    var audited: Boolean = false
}

class UnknownStatementException(val name: String) :
    Exception("Client referenced the statement or portal '$name' which the proxy has not seen before")

// The proxy can no longer tell which statements and portals Postgres holds, so it cannot audit an
// Execute reliably and the session has to end.
class StatementTrackingException(message: String) : Exception(message)

class TrackerClosedException : Exception("The session is closing")

// Mirrors the prepared statements and portals Postgres holds for one session, so an Execute, which
// carries only a portal name, is audited with the query Postgres will actually run.
//
// Postgres does not apply every message a client sends: it rejects a Parse or Bind that reuses a
// name, and after any error in an extended-protocol message it discards everything up to the next
// Sync. A message therefore only changes the mirrored state once Postgres has acknowledged it. Until
// then it waits in `pending`, in the order it was sent, which is also the order Postgres answers in.
//
// The client-to-server thread calls the client methods immediately before forwarding a message. The
// server-to-client thread calls serverMessage before forwarding a reply, so by the time a client can
// react to a reply the tracker has already processed it.
class ExtendedQueryTracker {
    private sealed interface Pending
    private class PendingParse(val name: String, val statement: Statement) : Pending
    private class PendingBind(val name: String, val portal: Portal) : Pending
    private class PendingClose(val closeType: Char, val name: String) : Pending
    private object PendingDescribe : Pending
    private object PendingExecute : Pending

    // Answered with exactly one ReadyForQuery each.
    private object PendingQuery : Pending
    private object PendingSync : Pending

    // A CopyDone or CopyFail sent before the proxy saw the CopyInResponse it belongs to.
    private object PendingCopyEnd : Pending

    private val lock = ReentrantLock()
    private val stateChanged = lock.newCondition()
    private val statements = mutableMapOf<String, Statement>()
    private val portals = mutableMapOf<String, Portal>()
    private val pending = ArrayDeque<Pending>()

    // Postgres reported an error and the Sync that ends its skipping has not been sent yet, so
    // everything the client sends until then is discarded by Postgres and must not be tracked.
    private var discardingUntilSync = false

    // Postgres is reading COPY data and ignores Sync until the client ends the copy.
    private var copyInActive = false
    private var closed = false

    fun parse(statementName: String, statement: Statement) = track(PendingParse(statementName, statement))

    fun bind(portalName: String, statementName: String, parameterFormatCodes: List<Int>, parameters: List<ByteArray?>) =
        lock.withLock {
            awaitEarlierBatches()
            if (!reachesServer()) return
            val statement = currentStatement(statementName) ?: throw UnknownStatementException(statementName)
            val bound = Statement(statement.query, parameterFormatCodes, statement.parameterTypes, parameters)
            pending.addLast(PendingBind(portalName, Portal(bound)))
        }

    // Returns the portal the Execute will run, or null if Postgres is discarding messages and the
    // Execute will not run at all.
    fun execute(portalName: String): Portal? = lock.withLock {
        awaitEarlierBatches()
        if (!reachesServer()) return null
        val portal = currentPortal(portalName) ?: throw UnknownStatementException(portalName)
        pending.addLast(PendingExecute)
        portal
    }

    fun close(closeType: Char, name: String) = track(PendingClose(closeType, name))

    fun describe() = track(PendingDescribe)

    fun query() = track(PendingQuery)

    fun sync() = lock.withLock {
        if (closed) throw TrackerClosedException()
        if (copyInActive) return
        discardingUntilSync = false
        pending.addLast(PendingSync)
    }

    // CopyDone or CopyFail.
    fun copyEnd() = lock.withLock {
        if (closed) throw TrackerClosedException()
        if (copyInActive) {
            copyInActive = false
        } else if (pending.any { it === PendingExecute || it === PendingQuery }) {
            pending.addLast(PendingCopyEnd)
        }
    }

    fun serverMessage(type: Char) = lock.withLock {
        if (closed) return
        try {
            when (type) {
                '1' -> acknowledged<PendingParse>(type).let { statements[it.name] = it.statement }

                '2' -> acknowledged<PendingBind>(type).let { portals[it.name] = it.portal }

                '3' -> acknowledged<PendingClose>(type).let {
                    when (it.closeType) {
                        'S' -> statements.remove(it.name)
                        'P' -> portals.remove(it.name)
                    }
                }

                // RowDescription and NoData answer a Describe, CommandComplete and EmptyQueryResponse
                // an Execute. A simple Query produces them too, any number of times.
                'T', 'n' -> if (head() !== PendingQuery) acknowledged<PendingDescribe>(type)

                'C', 'I' -> if (head() !== PendingQuery) acknowledged<PendingExecute>(type)

                's' -> acknowledged<PendingExecute>(type)

                'Z' -> {
                    val head = head()
                    if (head !== PendingSync && head !== PendingQuery) throw unexpected(type)
                    pending.removeFirst()
                }

                'E' -> errorReported()

                'G' -> copyInStarted()
            }
        } catch (e: StatementTrackingException) {
            closed = true
            throw e
        } finally {
            stateChanged.signalAll()
        }
    }

    fun close() = lock.withLock {
        closed = true
        stateChanged.signalAll()
    }

    private fun track(entry: Pending) = lock.withLock {
        if (reachesServer()) pending.addLast(entry)
    }

    // False if Postgres is known to discard the message the client is about to send.
    private fun reachesServer(): Boolean {
        if (closed) throw TrackerClosedException()
        if (copyInActive) {
            throw StatementTrackingException("The client sent a command while a COPY FROM STDIN was in progress.")
        }
        return !discardingUntilSync
    }

    // A Bind or Execute is audited before Postgres has answered the messages ahead of it. Within one
    // batch that is safe: if an earlier message fails, Postgres discards the rest of the batch, so
    // whatever does run ran against exactly the state the pending messages describe. That reasoning
    // ends at a Sync. A Parse that fails in an earlier batch leaves the old statement in place for
    // this one, so the outcome of earlier batches has to be known first.
    private fun awaitEarlierBatches() {
        while (!closed && pending.any { it === PendingSync }) {
            stateChanged.await()
        }
    }

    private fun currentStatement(name: String): Statement? {
        for (entry in pending.asReversed()) {
            if (entry is PendingParse && entry.name == name) return entry.statement
            if (entry is PendingClose && entry.closeType == 'S' && entry.name == name) return null
        }
        return statements[name]
    }

    private fun currentPortal(name: String): Portal? {
        for (entry in pending.asReversed()) {
            if (entry is PendingBind && entry.name == name) return entry.portal
            if (entry is PendingClose && entry.closeType == 'P' && entry.name == name) return null
        }
        return portals[name]
    }

    private fun head(): Pending? {
        // A copy end marker at the front belongs to no copy: Postgres ignored that message.
        while (pending.firstOrNull() === PendingCopyEnd) pending.removeFirst()
        return pending.firstOrNull()
    }

    private inline fun <reified T : Pending> acknowledged(type: Char): T {
        val head = head() as? T ?: throw unexpected(type)
        pending.removeFirst()
        return head
    }

    private fun unexpected(type: Char) =
        StatementTrackingException("The database sent a '$type' message that matches no message of the client.")

    private fun errorReported() {
        copyInActive = false
        val head = head()
        // An error in a simple Query or while committing at a Sync discards nothing.
        if (head == null || head === PendingSync || head === PendingQuery) return
        while (pending.isNotEmpty() && pending.first() !== PendingSync) pending.removeFirst()
        if (pending.isEmpty()) discardingUntilSync = true
    }

    private fun copyInStarted() {
        val head = head()
        if (head !== PendingExecute && head !== PendingQuery) throw unexpected('G')
        // Postgres ignores every Sync it receives before the copy ends. Libpq sends one right after
        // the Execute without knowing the statement is a COPY.
        val sentDuringCopy = pending.listIterator(1)
        while (sentDuringCopy.hasNext()) {
            when (sentDuringCopy.next()) {
                PendingSync -> sentDuringCopy.remove()

                PendingCopyEnd -> {
                    sentDuringCopy.remove()
                    return
                }

                else -> throw StatementTrackingException(
                    "The client sent a command while a COPY FROM STDIN was in progress.",
                )
            }
        }
        copyInActive = true
    }
}
