package dev.kviklet.kviklet.service

import dev.kviklet.kviklet.service.dto.AuthenticationDetails
import dev.kviklet.kviklet.service.dto.AuthenticationType
import dev.kviklet.kviklet.service.dto.ConnectionId
import dev.kviklet.kviklet.service.dto.DatasourceConnection
import dev.kviklet.kviklet.service.dto.DatasourceType
import dev.kviklet.kviklet.service.dto.ReviewConfig
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

class SqlDumpCommandTest {

    private fun connection(
        type: DatasourceType,
        databaseName: String? = "appdb",
        additionalOptions: String = "",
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
        additionalOptions = additionalOptions,
        dumpsEnabled = true,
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

    @Test
    fun `constructSQLDumpCommand includes --result-file when outputFile is provided`() {
        val command = constructSQLDumpCommand(
            connection(type = DatasourceType.MARIADB, databaseName = "orders"),
            outputFile = "/tmp/dump.sql",
        )

        assertThat(command).containsExactly(
            "mysqldump",
            "-uroot",
            "-psecret",
            "-hdb.internal",
            "-P3306",
            "--result-file=/tmp/dump.sql",
            "--databases",
            "orders",
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "?allowMultiQueries=true&useSSL=false",
            "?sslMode=disable",
            "?sslMode=DISABLED",
            "useSsl=FALSE",
        ],
    )
    fun `constructSQLDumpCommand passes --skip-ssl when additionalOptions disables SSL`(options: String) {
        val command = constructSQLDumpCommand(
            connection(type = DatasourceType.MARIADB, additionalOptions = options),
        )
        assertThat(command).contains("--skip-ssl")
    }

    @Test
    fun `constructSQLDumpCommand omits --skip-ssl when SSL is not disabled`() {
        val command = constructSQLDumpCommand(
            connection(type = DatasourceType.MARIADB, additionalOptions = "?allowMultiQueries=true&sslMode=required"),
        )
        assertThat(command).doesNotContain("--skip-ssl")
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["MYSQL", "MARIADB"], mode = EnumSource.Mode.EXCLUDE)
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
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Only UserPassword authentication is supported")
    }
}
