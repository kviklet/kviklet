package dev.kviklet.kviklet.service

import dev.kviklet.kviklet.controller.UpdateConnectionRequest
import dev.kviklet.kviklet.controller.UpdateDatasourceConnectionRequest
import dev.kviklet.kviklet.controller.UpdateKubernetesConnectionRequest
import dev.kviklet.kviklet.db.ConnectionAdapter
import dev.kviklet.kviklet.db.RoleAdapter
import dev.kviklet.kviklet.security.Permission
import dev.kviklet.kviklet.security.PermissionResolver
import dev.kviklet.kviklet.security.Policy
import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import dev.kviklet.kviklet.service.dto.AuthenticationType
import dev.kviklet.kviklet.service.dto.Connection
import dev.kviklet.kviklet.service.dto.ConnectionId
import dev.kviklet.kviklet.service.dto.ConnectionType
import dev.kviklet.kviklet.service.dto.ConnectionWithPermissions
import dev.kviklet.kviklet.service.dto.DatabaseProtocol
import dev.kviklet.kviklet.service.dto.DatasourceConnection
import dev.kviklet.kviklet.service.dto.DatasourceType
import dev.kviklet.kviklet.service.dto.KubernetesConnection
import dev.kviklet.kviklet.service.dto.ReviewConfig
import dev.kviklet.kviklet.telemetry.ConnectionCreated
import dev.kviklet.kviklet.telemetry.Telemetry
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

class EntityNotFound(override val message: String, val detail: String) : Exception(message)

class EntityAlreadyExists(override val message: String, val detail: String) : Exception(message)

data class TestConnectionResult(
    val success: Boolean,
    val message: String,
    val accessibleDatabases: List<String> = emptyList(),
)

@Service
class ConnectionService(
    private val connectionAdapter: ConnectionAdapter,
    private val JDBCExecutor: JDBCExecutor,
    private val mongoDBExecutor: MongoDBExecutor,
    private val executionRequestStatusService: ExecutionRequestStatusService,
    private val licenseService: LicenseService,
    private val roleAdapter: RoleAdapter,
    private val permissionResolver: PermissionResolver,
    private val telemetry: Telemetry,
) {

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_GET)
    fun listConnections(): List<ConnectionWithPermissions> =
        connectionAdapter.listConnections().map { it.withPermissions() }

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_GET)
    fun getConnectionWithPermissions(connectionId: ConnectionId): ConnectionWithPermissions =
        connectionAdapter.getConnection(connectionId = connectionId).withPermissions()

    private fun Connection.withPermissions() =
        ConnectionWithPermissions(this, permissionResolver.resolveForCurrentUser(this))

    @Policy(Permission.DATASOURCE_CONNECTION_GET, checkIsPresentOnly = true)
    fun listCategories(): List<String> = connectionAdapter.listCategories()

    private fun updateDatasourceConnection(
        connectionId: ConnectionId,
        request: UpdateDatasourceConnectionRequest,
    ): Connection {
        val connection = connectionAdapter.getConnection(
            connectionId,
        ) as DatasourceConnection

        val newType = request.type ?: connection.type
        val newAuthType = request.authenticationType ?: connection.authenticationType
        val newDryRunEnabled = request.dryRunEnabled ?: connection.dryRunEnabled
        // Validate: MongoDB cannot have dry run enabled
        if (newType == DatasourceType.MONGODB && newDryRunEnabled) {
            throw IllegalArgumentException("Dry run is not supported for MongoDB connections")
        }
        val dumpsSupported = newType.supportsDumps() && newAuthType == AuthenticationType.USER_PASSWORD
        if (request.dumpsEnabled == true) {
            validateDumpsConfig(newType, newAuthType, dumpsEnabled = true)
        }
        val newDumpsEnabled = if (dumpsSupported) {
            request.dumpsEnabled ?: connection.dumpsEnabled
        } else {
            false
        }

        val newReviewConfig = request.reviewConfig?.toReviewConfig() ?: connection.reviewConfig
        validateReviewConfig(newReviewConfig, existingReviewConfig = connection.reviewConfig)

        val newMaxExecutions = request.maxExecutions ?: connection.maxExecutions

        // Detect if fields that affect status calculation have changed
        val reviewConfigChanged = connection.reviewConfig != newReviewConfig
        val maxExecutionsChanged = connection.maxExecutions != newMaxExecutions

        val newAuth = getUpdatedAuth(connection.auth, request)

        val updatedConnection = connectionAdapter.updateDatasourceConnection(
            connectionId,
            request.displayName ?: connection.displayName,
            request.description ?: connection.description,
            request.type ?: connection.type,
            // A new engine without a protocol gets the engine's default protocol, not the old engine's one.
            request.protocol ?: request.type?.takeIf { it != connection.type }?.toProtocol() ?: connection.protocol,
            newMaxExecutions,
            request.hostname ?: connection.hostname,
            request.port ?: connection.port,
            request.authenticationType ?: connection.authenticationType,
            newAuth,
            request.databaseName ?: connection.databaseName,
            newReviewConfig,
            request.additionalJDBCOptions ?: connection.additionalOptions,
            dumpsEnabled = newDumpsEnabled,
            temporaryAccessEnabled = request.temporaryAccessEnabled ?: connection.temporaryAccessEnabled,
            explainEnabled = request.explainEnabled ?: connection.explainEnabled,
            storeResults = request.storeResults ?: connection.storeResults,
            roleArn = (newAuth as? AuthenticationDetails.AwsIam)?.roleArn,
            maxTemporaryAccessDuration = if (request.clearMaxTempDuration) {
                null
            } else {
                (request.maxTemporaryAccessDuration ?: connection.maxTemporaryAccessDuration)
            },
            category = if (request.clearCategory) null else (request.category ?: connection.category),
            dryRunEnabled = request.dryRunEnabled ?: connection.dryRunEnabled,
            dryRunRequiresApproval = request.dryRunRequiresApproval ?: connection.dryRunRequiresApproval,
        )

        // Recalculate statuses if reviewConfig or maxExecutions changed
        if (reviewConfigChanged || maxExecutionsChanged) {
            executionRequestStatusService.recalculateStatusForRequests(connectionId)
        }

        return updatedConnection
    }

    private fun getUpdatedAuth(
        currentAuth: AuthenticationDetails,
        request: UpdateDatasourceConnectionRequest,
    ): AuthenticationDetails {
        // If auth type is changing, create new auth details
        if (request.authenticationType != null) {
            return when (request.authenticationType) {
                AuthenticationType.USER_PASSWORD -> AuthenticationDetails.UserPassword(
                    username = request.username ?: currentAuth.username,
                    // The password may be left out, e.g. to be set later in the UI instead of through an agent.
                    password = request.password
                        ?: (currentAuth as? AuthenticationDetails.UserPassword)?.password
                        ?: "",
                )

                AuthenticationType.AWS_IAM -> AuthenticationDetails.AwsIam(
                    username = request.username ?: currentAuth.username,
                    roleArn = request.roleArn ?: (currentAuth as? AuthenticationDetails.AwsIam)?.roleArn,
                )
            }
        }

        // If auth type isn't changing, just update the existing fields
        return when (currentAuth) {
            is AuthenticationDetails.UserPassword -> currentAuth.copy(
                username = request.username ?: currentAuth.username,
                password = request.password ?: currentAuth.password,
            )

            is AuthenticationDetails.AwsIam -> currentAuth.copy(
                username = request.username ?: currentAuth.username,
                roleArn = request.roleArn ?: currentAuth.roleArn,
            )
        }
    }

    private fun updateKubernetesConnection(
        connectionId: ConnectionId,
        request: UpdateKubernetesConnectionRequest,
    ): Connection {
        val connection = connectionAdapter.getConnection(
            connectionId,
        ) as KubernetesConnection

        val newReviewConfig = request.reviewConfig?.toReviewConfig() ?: connection.reviewConfig
        validateReviewConfig(newReviewConfig, existingReviewConfig = connection.reviewConfig)

        val newMaxExecutions = request.maxExecutions ?: connection.maxExecutions

        val newInitialWaitTimeoutSeconds =
            request.kubernetesExecInitialWaitTimeoutSeconds ?: connection.kubernetesExecInitialWaitTimeoutSeconds
        val newTimeoutMinutes = request.kubernetesExecTimeoutMinutes ?: connection.kubernetesExecTimeoutMinutes

        // Detect if fields that affect status calculation have changed
        val reviewConfigChanged = connection.reviewConfig != newReviewConfig
        val maxExecutionsChanged = connection.maxExecutions != newMaxExecutions

        val updatedConnection = connectionAdapter.updateKubernetesConnection(
            connectionId,
            request.displayName ?: connection.displayName,
            request.description ?: connection.description,
            newReviewConfig,
            newMaxExecutions,
            request.storeResults ?: connection.storeResults,
            category = if (request.clearCategory) null else (request.category ?: connection.category),
            kubernetesExecInitialWaitTimeoutSeconds = newInitialWaitTimeoutSeconds,
            kubernetesExecTimeoutMinutes = newTimeoutMinutes,
        )

        // Recalculate statuses if reviewConfig or maxExecutions changed
        if (reviewConfigChanged || maxExecutionsChanged) {
            executionRequestStatusService.recalculateStatusForRequests(connectionId)
        }

        return updatedConnection
    }

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_EDIT)
    fun updateConnection(connectionId: ConnectionId, request: UpdateConnectionRequest): ConnectionWithPermissions {
        val connection = connectionAdapter.getConnection(
            connectionId,
        )

        if (request is UpdateDatasourceConnectionRequest && connection is DatasourceConnection) {
            return updateDatasourceConnection(connectionId, request).withPermissions()
        } else if (request is UpdateKubernetesConnectionRequest && connection is KubernetesConnection) {
            return updateKubernetesConnection(connectionId, request).withPermissions()
        } else {
            throw EntityNotFound("Connection not found", "Connection with id $connectionId not found")
        }
    }

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_CREATE)
    fun createDatasourceConnection(
        connectionId: ConnectionId,
        displayName: String,
        databaseName: String?,
        maxExecutions: Int?,
        username: String,
        password: String?,
        authenticationType: AuthenticationType,
        description: String,
        reviewConfig: ReviewConfig,
        port: Int,
        hostname: String,
        type: DatasourceType,
        protocol: DatabaseProtocol,
        additionalJDBCOptions: String,
        dumpsEnabled: Boolean,
        temporaryAccessEnabled: Boolean,
        explainEnabled: Boolean,
        storeResults: Boolean,
        roleArn: String?,
        maxTemporaryAccessDuration: Long?,
        category: String?,
        dryRunEnabled: Boolean,
        dryRunRequiresApproval: Boolean,
    ): ConnectionWithPermissions {
        ensureConnectionIdIsAvailable(connectionId)
        // Validate: MongoDB cannot have dry run enabled
        if (type == DatasourceType.MONGODB && dryRunEnabled) {
            throw IllegalArgumentException("Dry run is not supported for MongoDB connections")
        }
        validateDumpsConfig(type, authenticationType, dumpsEnabled)
        validateReviewConfig(reviewConfig, existingReviewConfig = null)
        return connectionAdapter.createDatasourceConnection(
            connectionId,
            displayName,
            authenticationType,
            databaseName,
            maxExecutions,
            username,
            // The password may be left out, e.g. to be set later in the UI instead of through an agent.
            if (authenticationType == AuthenticationType.USER_PASSWORD) password ?: "" else password,
            description,
            reviewConfig,
            port,
            hostname,
            type,
            protocol,
            additionalJDBCOptions,
            dumpsEnabled,
            temporaryAccessEnabled,
            explainEnabled,
            storeResults,
            roleArn,
            maxTemporaryAccessDuration,
            category,
            dryRunEnabled,
            dryRunRequiresApproval,
        ).withPermissions().also {
            telemetry.track(
                ConnectionCreated(
                    connectionType = ConnectionType.DATASOURCE,
                    datasourceType = type,
                    authenticationType = authenticationType,
                    requiredReviews = reviewConfig.numTotalRequired,
                    temporaryAccessEnabled = temporaryAccessEnabled,
                    dumpsEnabled = dumpsEnabled,
                    dryRunEnabled = dryRunEnabled,
                ),
            )
        }
    }

    @Policy(Permission.DATASOURCE_CONNECTION_CREATE, checkIsPresentOnly = true)
    fun testDatabaseConnection(
        connectionId: ConnectionId,
        displayName: String,
        databaseName: String?,
        maxExecutions: Int?,
        username: String,
        password: String?,
        description: String,
        reviewsRequired: Int,
        port: Int,
        hostname: String,
        type: DatasourceType,
        protocol: DatabaseProtocol,
        additionalJDBCOptions: String,
        dumpsEnabled: Boolean,
        authenticationType: AuthenticationType,
        temporaryAccessEnabled: Boolean,
        explainEnabled: Boolean,
        storeResults: Boolean,
        roleArn: String?,
        maxTemporaryAccessDuration: Long? = null,
        dryRunEnabled: Boolean,
        dryRunRequiresApproval: Boolean,
    ): TestConnectionResult {
        val connection = DatasourceConnection(
            connectionId,
            displayName,
            description,
            reviewConfig = ReviewConfig(reviewsRequired),
            maxExecutions,
            category = null,
            databaseName,
            authenticationType,
            when (authenticationType) {
                AuthenticationType.USER_PASSWORD -> AuthenticationDetails.UserPassword(username, password ?: "")
                AuthenticationType.AWS_IAM -> AuthenticationDetails.AwsIam(username, roleArn)
            },
            port,
            hostname,
            type,
            protocol,
            additionalJDBCOptions,
            dumpsEnabled,
            temporaryAccessEnabled,
            explainEnabled,
            storeResults,
            maxTemporaryAccessDuration,
            dryRunEnabled = dryRunEnabled,
            dryRunRequiresApproval = dryRunRequiresApproval,
        )
        val accessibleDatabases = mutableListOf<String>()
        if (!databaseName.isNullOrBlank()) {
            accessibleDatabases.add(databaseName)
        }
        val credentialsResult = when (protocol) {
            DatabaseProtocol.MONGODB, DatabaseProtocol.MONGODB_SRV -> {
                mongoDBExecutor.testCredentials(
                    connectionString = connection.getConnectionString(),
                )
            }

            else ->
                JDBCExecutor.testCredentials(
                    connectionString = connection.getConnectionString(),
                    authenticationDetails = connection.auth,
                )
        }
        if (type == DatasourceType.POSTGRESQL && credentialsResult.success) {
            val databases = JDBCExecutor.getAccessibleDatabasesPostgres(
                connectionString = "jdbc:${protocol.uriString}://$hostname:$port/$databaseName",
                authenticationDetails = connection.auth,
            )
            accessibleDatabases.addAll(databases)
        }
        return TestConnectionResult(
            success = credentialsResult.success,
            message = credentialsResult.message,
            accessibleDatabases = accessibleDatabases,
        )
    }

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_CREATE)
    fun createKubernetesConnection(
        connectionId: ConnectionId,
        displayName: String,
        description: String,
        reviewConfig: ReviewConfig,
        maxExecutions: Int?,
        storeResults: Boolean,
        category: String?,
        kubernetesExecInitialWaitTimeoutSeconds: Long?,
        kubernetesExecTimeoutMinutes: Long?,
    ): ConnectionWithPermissions {
        ensureConnectionIdIsAvailable(connectionId)
        validateReviewConfig(reviewConfig, existingReviewConfig = null)
        return connectionAdapter.createKubernetesConnection(
            connectionId,
            displayName,
            description,
            reviewConfig,
            maxExecutions,
            storeResults,
            category,
            kubernetesExecInitialWaitTimeoutSeconds = kubernetesExecInitialWaitTimeoutSeconds ?: 5L,
            kubernetesExecTimeoutMinutes = kubernetesExecTimeoutMinutes ?: 60L,
        ).withPermissions().also {
            telemetry.track(
                ConnectionCreated(
                    connectionType = ConnectionType.KUBERNETES,
                    datasourceType = null,
                    authenticationType = null,
                    requiredReviews = reviewConfig.numTotalRequired,
                    temporaryAccessEnabled = false,
                    dumpsEnabled = false,
                    dryRunEnabled = false,
                ),
            )
        }
    }

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_EDIT)
    fun deleteDatasourceConnection(connectionId: ConnectionId) {
        connectionAdapter.deleteConnection(connectionId)
    }

    @Transactional
    @Policy(Permission.DATASOURCE_CONNECTION_GET)
    fun getDatasourceConnection(connectionId: ConnectionId): Connection = connectionAdapter.getConnection(
        connectionId = connectionId,
    )

    private fun validateDumpsConfig(
        type: DatasourceType,
        authenticationType: AuthenticationType,
        dumpsEnabled: Boolean,
    ) {
        if (!dumpsEnabled) return
        if (!type.supportsDumps()) {
            throw IllegalArgumentException("SQL dumps are only supported for MySQL and MariaDB connections")
        }
        if (authenticationType != AuthenticationType.USER_PASSWORD) {
            throw IllegalArgumentException("SQL dumps are only supported with username and password authentication")
        }
    }

    private fun ensureConnectionIdIsAvailable(connectionId: ConnectionId) {
        if (connectionAdapter.connectionExists(connectionId)) {
            throw EntityAlreadyExists(
                "Connection already exists",
                "A connection with id $connectionId already exists.",
            )
        }
    }

    private fun validateReviewConfig(newReviewConfig: ReviewConfig, existingReviewConfig: ReviewConfig?) {
        if (newReviewConfig.numTotalRequired < 0) {
            throw IllegalArgumentException("numTotalRequired cannot be negative")
        }

        val newRoleRequirements = newReviewConfig.roleRequirements ?: emptyList()
        val existingRoleRequirements = existingReviewConfig?.roleRequirements ?: emptyList()

        // Removing all role requirements is always allowed
        if (newRoleRequirements.isEmpty()) {
            return
        }

        // Enterprise license check - only when adding or modifying role requirements
        val isAddingOrModifying = newRoleRequirements.isNotEmpty() && (
            existingRoleRequirements.isEmpty() ||
                newRoleRequirements != existingRoleRequirements
            )

        if (isAddingOrModifying && licenseService.getActiveLicense() == null) {
            throw LicenseRestrictionException("Role-based review requirements require an enterprise license")
        }

        // If the review config is changing and still contains role requirements, license must be active
        if (newRoleRequirements.isNotEmpty() && newReviewConfig != existingReviewConfig &&
            licenseService.getActiveLicense() == null
        ) {
            throw LicenseRestrictionException(
                "Cannot modify review configuration while role requirements are present " +
                    "without an enterprise license. " +
                    "Remove all role requirements first, or obtain a valid license.",
            )
        }

        // Validate each requirement
        newRoleRequirements.forEach { roleReq ->
            if (roleReq.numRequired <= 0) {
                throw IllegalArgumentException("numRequired must be at least 1 for role ${roleReq.roleId}")
            }
        }

        // Validate roleIds exist
        val roleIds = newRoleRequirements.map { it.roleId }
        val existingRoles = roleAdapter.findByIds(roleIds)
        val existingIds = existingRoles.mapNotNull { it.getId() }.toSet()
        val missingIds = roleIds.toSet() - existingIds
        if (missingIds.isNotEmpty()) {
            throw IllegalArgumentException("Unknown role id(s): ${missingIds.joinToString(", ")}")
        }

        // Check for duplicates
        val duplicateIds = roleIds.groupBy { it }.filter { it.value.size > 1 }.keys
        if (duplicateIds.isNotEmpty()) {
            throw IllegalArgumentException("Duplicate role id(s): ${duplicateIds.joinToString(", ")}")
        }

        // Validate numTotalRequired is at least as large as the largest individual role requirement
        val maxRoleRequired = newRoleRequirements.maxOfOrNull { it.numRequired } ?: 0
        if (newReviewConfig.numTotalRequired < maxRoleRequired) {
            throw IllegalArgumentException(
                "numTotalRequired (${newReviewConfig.numTotalRequired}) must be at least $maxRoleRequired " +
                    "(the largest individual role requirement)",
            )
        }
    }
}
