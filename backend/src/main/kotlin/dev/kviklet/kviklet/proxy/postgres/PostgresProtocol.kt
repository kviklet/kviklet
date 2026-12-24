// This file is not MIT licensed
package dev.kviklet.kviklet.proxy.postgres

import dev.kviklet.kviklet.proxy.core.AuthenticatedClient
import dev.kviklet.kviklet.proxy.core.ProxyConnection
import dev.kviklet.kviklet.proxy.core.ProxyProtocol
import dev.kviklet.kviklet.proxy.core.ProxySession
import dev.kviklet.kviklet.proxy.core.TLSCertificate
import dev.kviklet.kviklet.proxy.core.tlsCertificateFactory
import dev.kviklet.kviklet.proxy.core.writeAndFlush
import dev.kviklet.kviklet.proxy.postgres.messages.errorResponse
import dev.kviklet.kviklet.service.AwsRdsIamTokenProvider
import dev.kviklet.kviklet.service.EventService
import dev.kviklet.kviklet.service.RdsIamTokenProvider
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import java.net.Socket

// The Postgres wire-protocol half of the proxy, plugged into a generic ProxyServer. It knows how to run the
// Postgres startup/SASL handshake and how to open a Postgres upstream; the ProxyServer owns everything else
// (listener, session registry, back-pressure, lifecycle).
class PostgresProtocol(
    private val eventService: EventService,
    private val tlsCertificate: TLSCertificate? = tlsCertificateFactory(),
    private val rdsIamTokenProvider: RdsIamTokenProvider = AwsRdsIamTokenProvider(),
) : ProxyProtocol {

    companion object {
        private val logger = LoggerFactory.getLogger(PostgresProtocol::class.java)

        // The SASL password used for an unknown username, so an unauthenticated probe runs the exact same
        // PBKDF2/HMAC verification path and fails identically to a wrong password -- no user enumeration.
        private const val UNKNOWN_USER_PLACEHOLDER_PASSWORD = "kviklet-no-such-session"

        // Upstream Postgres SQLSTATEs safe to relay back to the authenticated client when opening the target
        // database fails (invalid_catalog_name, insufficient_privilege). Other upstream failures (network,
        // TLS, upstream auth) stay server-side so internal host/credential details are never leaked.
        private val FORWARDABLE_UPSTREAM_SQL_STATES = setOf("3D000", "42501")
    }

    // Routes by the username in the startup message. The resolver returns null for an unknown username;
    // authenticateClient still runs the full SASL exchange with a placeholder password so a probe cannot tell
    // an unknown user from a wrong password. Returns null when the client goes away before authenticating.
    override fun handshake(clientSocket: Socket, resolve: (String) -> ProxySession?): AuthenticatedClient? =
        authenticateClient(
            clientSocket,
            this.tlsCertificate,
            UNKNOWN_USER_PLACEHOLDER_PASSWORD,
            resolve,
        )

    // Opens the Postgres upstream for the authenticated session, finishes the client-facing startup with the
    // real backend's parameters, then hands both sockets to the relay. Returns null when the client was
    // refused cleanly (scoped database mismatch or upstream database/permission refusal) after sending a
    // Postgres ErrorResponse. Closes the upstream if anything after the connect throws, so a half-set-up
    // session never leaks a target connection.
    override fun connect(authenticatedClient: AuthenticatedClient): ProxyConnection? {
        val session = authenticatedClient.session
        val targetDatabase = try {
            resolveTargetDatabase(session, authenticatedClient.requestedDatabase)
        } catch (e: DatabaseNotAllowedException) {
            logger.info("Refused Postgres proxy connection for session {}: {}", session.username, e.message)
            runCatching {
                authenticatedClient.socket.getOutputStream().writeAndFlush(
                    errorResponse(e.message!!, "42501"),
                )
            }
            return null
        }
        val effectiveDatabase = targetDatabase.ifEmpty { session.authenticationDetails.username }
        val targetFactory = TargetPostgresSocketFactory(
            session.authenticationDetails,
            targetDatabase,
            session.targetHost,
            session.targetPort,
            session.additionalOptions,
            rdsIamTokenProvider,
        )
        val remotePgConn = try {
            targetFactory.createTargetPgConnection()
        } catch (e: PSQLException) {
            val serverError = e.serverErrorMessage
            val sqlState = serverError?.sqlState ?: e.sqlState
            val serverMessage = serverError?.message
            if (sqlState in FORWARDABLE_UPSTREAM_SQL_STATES && serverMessage != null) {
                logger.info(
                    "Upstream Postgres refused database '{}' for session {} ({}): {}",
                    effectiveDatabase,
                    session.username,
                    sqlState,
                    serverMessage,
                )
                runCatching {
                    authenticatedClient.socket.getOutputStream().writeAndFlush(
                        errorResponse(serverMessage, sqlState!!),
                    )
                }
                return null
            }
            throw e
        }
        val forwardSocket = remotePgConn.getPGStream().socket

        return try {
            finishClientStartup(authenticatedClient.socket, remotePgConn.getConnProps())
            // Blocking relay: no read timeout. Each direction parks in a blocking read until data arrives or the
            // socket is closed on teardown.
            authenticatedClient.socket.soTimeout = 0
            forwardSocket.soTimeout = 0
            // Pass the raw accepted socket as rawClientSocket: for a TLS client authenticatedClient.socket is an
            // SSLSocket layered over it with autoClose=false, and only closing the raw socket reliably unblocks
            // the relay threads on teardown.
            Connection(
                authenticatedClient.socket,
                forwardSocket,
                eventService,
                session.executionRequest,
                session.userId,
                rawClientSocket = authenticatedClient.rawClientSocket,
                databaseName = effectiveDatabase,
            )
        } catch (e: Exception) {
            // The upstream is open but the session never started, close it so it is not leaked.
            runCatching { forwardSocket.close() }
            throw e
        }
    }

    // The client has completed SASL but not yet received AuthenticationOk (that happens in connect()), so
    // an ErrorResponse here surfaces as a clean connect-time failure in the client -- the same 53300 a real
    // postgres over its connection limit reports.
    override fun refuseOverCapacity(authenticatedClient: AuthenticatedClient) {
        authenticatedClient.socket.getOutputStream().writeAndFlush(
            errorResponse("too many connections through the Kviklet proxy, try again later", "53300"),
        )
    }
}

// Resolves which upstream Postgres database a client connection should open:
// - When the Kviklet connection pins a database (`session.databaseName` is non-empty), the client must
//   connect to that database (or omit the database name, in which case we connect to the pinned one).
//   Requesting a different database (e.g. via `psql`'s `\c` or a UI tool expanding another database) is
//   refused instead of silently running queries against the wrong database.
// - When the Kviklet connection leaves `databaseName` blank, the client's requested database is passed
//   through to Postgres, letting the target database enforce CONNECT privileges per DB role.
//
// Clients (libpq/psql, pgjdbc) fill in `database = <username>` whenever the caller omits a database name
// (for instance when pasting a proxy URI with no `/db` path). Because Kviklet generates a temporary proxy
// username, a requested database equal to `session.username` is treated as "unspecified".
internal fun resolveTargetDatabase(session: ProxySession, requestedDatabase: String?): String {
    val explicitDatabase = requestedDatabase?.takeIf { it.isNotEmpty() && it != session.username }
    if (session.databaseName.isNotEmpty()) {
        if (explicitDatabase != null && explicitDatabase != session.databaseName) {
            throw DatabaseNotAllowedException(
                requestedDatabase = explicitDatabase,
                allowedDatabase = session.databaseName,
            )
        }
        return session.databaseName
    }
    return explicitDatabase ?: ""
}

internal class DatabaseNotAllowedException(val requestedDatabase: String, val allowedDatabase: String) :
    Exception(
        "Kviklet proxy session is scoped to database \"$allowedDatabase\"; " +
            "connecting to \"$requestedDatabase\" is not allowed. " +
            "Create a separate connection or leave the connection's database blank to access multiple databases.",
    )
