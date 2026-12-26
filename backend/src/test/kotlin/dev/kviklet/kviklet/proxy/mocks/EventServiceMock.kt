// This file is not MIT licensed
package dev.kviklet.kviklet.proxy.mocks

import dev.kviklet.kviklet.db.EventAdapter
import dev.kviklet.kviklet.db.ExecutePayload
import dev.kviklet.kviklet.db.ExecutionRequestAdapter
import dev.kviklet.kviklet.db.Payload
import dev.kviklet.kviklet.service.EventService
import dev.kviklet.kviklet.service.RequestNotExecutableException
import dev.kviklet.kviklet.service.dto.Event
import dev.kviklet.kviklet.service.dto.EventType
import dev.kviklet.kviklet.service.dto.ExecutionRequest
import dev.kviklet.kviklet.service.dto.ExecutionRequestId
import dev.kviklet.kviklet.service.dto.RequestSource
import org.junit.jupiter.api.Assertions.assertTrue
import java.util.ArrayList
import java.util.concurrent.ConcurrentHashMap

open class EventServiceMock(
    executionRequestAdapter: ExecutionRequestAdapter,
    eventAdapter: EventAdapter,
    var executionRequest: ExecutionRequest,
) : EventService(executionRequestAdapter, eventAdapter) {
    var queries: ArrayList<String> = ArrayList<String>()
    var rawQueries: ArrayList<String> = ArrayList<String>()
    var queryDatabases: ArrayList<Pair<String, String?>> = ArrayList<Pair<String, String?>>()
    var sources: ArrayList<RequestSource> = ArrayList<RequestSource>()

    // Simulates execution refusals from the real event service.
    private val terminalRequests = ConcurrentHashMap<ExecutionRequestId, RequestNotExecutableException>()

    fun markNotExecutable(requestId: ExecutionRequestId, error: RequestNotExecutableException) {
        terminalRequests[requestId] = error
    }
    fun assertAuditedQueryContains(fragment: String) {
        assertTrue(
            this.rawQueries.any { it.contains(fragment) },
            "No audited query contains \"$fragment\". Audited queries: $rawQueries",
        )
    }
    fun assertQueryIsAudited(query: String) {
        assertTrue(sources.all { it == RequestSource.PROXY }, "Not every audited query is marked as proxied: $sources")
        var processedQuery = query.lowercase().replace(" ", "").replace("\n".toRegex(), "")
        if (processedQuery.last() == ';') {
            assertTrue(this.queries.contains(processedQuery.dropLast(1)))
            return
        }
        assertTrue(this.queries.contains(processedQuery))
    }
    override fun assertExecutable(id: ExecutionRequestId) {
        terminalRequests[id]?.let { throw it }
    }

    fun assertQueryIsAuditedOnDatabase(query: String, expectedDatabase: String) {
        val normalized = normalizeQuery(query)
        assertTrue(
            queryDatabases.any { (q, db) -> q == normalized && db == expectedDatabase },
            "Expected query \"$query\" to be audited on database \"$expectedDatabase\". Recorded: $queryDatabases",
        )
    }

    private fun normalizeQuery(query: String): String {
        val collapsed = query.lowercase().replace(" ", "").replace("\n".toRegex(), "")
        return if (collapsed.endsWith(";")) collapsed.dropLast(1) else collapsed
    }

    override fun saveEvent(id: ExecutionRequestId, authorId: String, payload: Payload, source: RequestSource): Event {
        assertExecutable(id)
        sources.add(source)
        if (payload.type.compareTo(EventType.EXECUTE) == 0) {
            val executePayload = payload as ExecutePayload
            executePayload.query?.let {
                rawQueries.add(it)
                val normalized = normalizeQuery(it)
                queries.add(normalized)
                queryDatabases.add(normalized to executePayload.database)
            }
        }
        return MockEvent(this.executionRequest)
    }
}
