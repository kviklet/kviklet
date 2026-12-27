package dev.kviklet.kviklet.service

import dev.kviklet.kviklet.controller.UpdateDatasourceConnectionRequest
import dev.kviklet.kviklet.db.ConnectionAdapter
import dev.kviklet.kviklet.db.RoleAdapter
import dev.kviklet.kviklet.security.PermissionResolver
import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import dev.kviklet.kviklet.service.dto.AuthenticationType
import dev.kviklet.kviklet.service.dto.ConnectionId
import dev.kviklet.kviklet.service.dto.DatabaseProtocol
import dev.kviklet.kviklet.service.dto.DatasourceConnection
import dev.kviklet.kviklet.service.dto.DatasourceType
import dev.kviklet.kviklet.service.dto.ReviewConfig
import dev.kviklet.kviklet.telemetry.Telemetry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class SqlDumpSupportTest {

    private fun connection(
        type: DatasourceType,
        databaseName: String? = "appdb",
        dumpsEnabled: Boolean = true,
        auth: AuthenticationDetails = AuthenticationDetails.UserPassword("root", "secret"),
    ) = DatasourceConnection(
        id = ConnectionId("conn-1"),
        displayName = "Test Connection",
        description = "Test",
        reviewConfig = ReviewConfig(numTotalRequired = 1),
        maxExecutions = 1,
        databaseName = databaseName,
        authenticationType = when (auth) {
            is AuthenticationDetails.UserPassword -> AuthenticationType.USER_PASSWORD
            is AuthenticationDetails.AwsIam -> AuthenticationType.AWS_IAM
        },
        auth = auth,
        port = 3306,
        hostname = "db.internal",
        type = type,
        protocol = type.toProtocol(),
        additionalOptions = "",
        dumpsEnabled = dumpsEnabled,
        temporaryAccessEnabled = true,
        explainEnabled = false,
        storeResults = false,
        dryRunEnabled = false,
        dryRunRequiresApproval = false,
    )

    @Test
    fun `supportsDumps is true only for MySQL and MariaDB`() {
        assertThat(DatasourceType.MYSQL.supportsDumps()).isTrue()
        assertThat(DatasourceType.MARIADB.supportsDumps()).isTrue()
        assertThat(DatasourceType.POSTGRESQL.supportsDumps()).isFalse()
        assertThat(DatasourceType.MSSQL.supportsDumps()).isFalse()
        assertThat(DatasourceType.MONGODB.supportsDumps()).isFalse()
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["MYSQL", "MARIADB"])
    fun `constructSQLDumpCommand builds mysqldump command for MySQL and MariaDB`(type: DatasourceType) {
        val command = constructSQLDumpCommand(connection(type = type, databaseName = "orders"))

        assertThat(command).containsExactly(
            "mysqldump",
            "-uroot",
            "-psecret",
            "-hdb.internal",
            "-P3306",
            "--databases",
            "orders",
        )
    }

    @Test
    fun `constructSQLDumpCommand uses --all-databases when databaseName is blank`() {
        val command = constructSQLDumpCommand(connection(type = DatasourceType.MARIADB, databaseName = ""))

        assertThat(command).containsExactly(
            "mysqldump",
            "-uroot",
            "-psecret",
            "-hdb.internal",
            "-P3306",
            "--all-databases",
        )
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["POSTGRESQL", "MSSQL", "MONGODB"])
    fun `constructSQLDumpCommand rejects unsupported database types`(type: DatasourceType) {
        assertThatThrownBy { constructSQLDumpCommand(connection(type = type)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Unsupported database type")
    }

    @Test
    fun `constructSQLDumpCommand rejects non-UserPassword authentication`() {
        val iamConn = connection(
            type = DatasourceType.MARIADB,
            auth = AuthenticationDetails.AwsIam("iam_user", null),
        )
        assertThatThrownBy { constructSQLDumpCommand(iamConn) }
            .isInstanceOf(RuntimeException::class.java)
            .hasMessageContaining("Only UserPassword authentication is supported")
    }

    private fun connectionService(adapter: ConnectionAdapter): ConnectionService {
        val permissionResolver = mockk<PermissionResolver> {
            every { resolveForCurrentUser(any()) } returns emptySet()
        }
        return ConnectionService(
            connectionAdapter = adapter,
            JDBCExecutor = mockk(relaxed = true),
            mongoDBExecutor = mockk(relaxed = true),
            executionRequestStatusService = mockk(relaxed = true),
            licenseService = mockk(relaxed = true),
            roleAdapter = mockk<RoleAdapter>(relaxed = true),
            permissionResolver = permissionResolver,
            telemetry = mockk<Telemetry>(relaxed = true),
        )
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["POSTGRESQL", "MSSQL", "MONGODB"])
    fun `createDatasourceConnection rejects dumpsEnabled for unsupported types`(type: DatasourceType) {
        val adapter = mockk<ConnectionAdapter>()
        every { adapter.connectionExists(ConnectionId("conn-1")) } returns false
        val service = connectionService(adapter)

        assertThatThrownBy {
            service.createDatasourceConnection(
                connectionId = ConnectionId("conn-1"),
                displayName = "Test",
                databaseName = "db",
                maxExecutions = 1,
                username = "user",
                password = "pw",
                authenticationType = AuthenticationType.USER_PASSWORD,
                description = "",
                reviewConfig = ReviewConfig(1),
                port = 5432,
                hostname = "localhost",
                type = type,
                protocol = type.toProtocol(),
                additionalJDBCOptions = "",
                dumpsEnabled = true,
                temporaryAccessEnabled = true,
                explainEnabled = false,
                storeResults = false,
                roleArn = null,
                maxTemporaryAccessDuration = null,
                category = null,
                dryRunEnabled = false,
                dryRunRequiresApproval = false,
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("SQL dumps are only supported for MySQL and MariaDB")
    }

    @Test
    fun `createDatasourceConnection allows dumpsEnabled for MariaDB`() {
        val created = connection(type = DatasourceType.MARIADB, dumpsEnabled = true)
        val adapter = mockk<ConnectionAdapter>()
        every { adapter.connectionExists(ConnectionId("conn-1")) } returns false
        every {
            adapter.createDatasourceConnection(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                eq(DatasourceType.MARIADB), eq(DatabaseProtocol.MARIADB), any(),
                eq(true), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns created
        val service = connectionService(adapter)

        val result = service.createDatasourceConnection(
            connectionId = ConnectionId("conn-1"),
            displayName = "MariaDB",
            databaseName = "appdb",
            maxExecutions = 1,
            username = "root",
            password = "secret",
            authenticationType = AuthenticationType.USER_PASSWORD,
            description = "",
            reviewConfig = ReviewConfig(1),
            port = 3306,
            hostname = "db.internal",
            type = DatasourceType.MARIADB,
            protocol = DatabaseProtocol.MARIADB,
            additionalJDBCOptions = "",
            dumpsEnabled = true,
            temporaryAccessEnabled = true,
            explainEnabled = false,
            storeResults = false,
            roleArn = null,
            maxTemporaryAccessDuration = null,
            category = null,
            dryRunEnabled = false,
            dryRunRequiresApproval = false,
        )

        assertThat((result.connection as DatasourceConnection).dumpsEnabled).isTrue()
    }

    @Test
    fun `updateConnection rejects enabling dumps on unsupported type`() {
        val existing = connection(type = DatasourceType.MONGODB, dumpsEnabled = false)
        val adapter = mockk<ConnectionAdapter>()
        every { adapter.getConnection(ConnectionId("conn-1")) } returns existing
        val service = connectionService(adapter)

        assertThatThrownBy {
            service.updateConnection(
                ConnectionId("conn-1"),
                UpdateDatasourceConnectionRequest(dumpsEnabled = true),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("SQL dumps are only supported for MySQL and MariaDB")
    }

    @Test
    fun `updateConnection clears dumpsEnabled when switching from MariaDB to PostgreSQL`() {
        val existing = connection(type = DatasourceType.MARIADB, dumpsEnabled = true)
        val updated = connection(type = DatasourceType.POSTGRESQL, dumpsEnabled = false)
        val adapter = mockk<ConnectionAdapter>()
        every { adapter.getConnection(ConnectionId("conn-1")) } returns existing
        every {
            adapter.updateDatasourceConnection(
                any(), any(), any(), eq(DatasourceType.POSTGRESQL), eq(DatabaseProtocol.POSTGRESQL),
                any(), any(), any(), any(), any(), any(), any(), any(),
                eq(false), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } returns updated
        val service = connectionService(adapter)

        val result = service.updateConnection(
            ConnectionId("conn-1"),
            UpdateDatasourceConnectionRequest(type = DatasourceType.POSTGRESQL),
        )

        assertThat((result.connection as DatasourceConnection).dumpsEnabled).isFalse()
        verify {
            adapter.updateDatasourceConnection(
                any(), any(), any(), eq(DatasourceType.POSTGRESQL), eq(DatabaseProtocol.POSTGRESQL),
                any(), any(), any(), any(), any(), any(), any(), any(),
                eq(false), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        }
    }
}
