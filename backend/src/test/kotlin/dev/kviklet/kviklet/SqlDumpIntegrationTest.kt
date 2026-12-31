package dev.kviklet.kviklet

import dev.kviklet.kviklet.db.ConnectionAdapter
import dev.kviklet.kviklet.db.ConnectionRepository
import dev.kviklet.kviklet.db.EventRepository
import dev.kviklet.kviklet.db.ExecutionRequestRepository
import dev.kviklet.kviklet.helper.ExecutionRequestHelper
import dev.kviklet.kviklet.helper.RoleHelper
import dev.kviklet.kviklet.helper.UserHelper
import dev.kviklet.kviklet.service.dto.AuthenticationType
import dev.kviklet.kviklet.service.dto.ConnectionId
import dev.kviklet.kviklet.service.dto.DatasourceType
import dev.kviklet.kviklet.service.dto.EventType
import dev.kviklet.kviklet.service.dto.RequestType
import dev.kviklet.kviklet.service.dto.ReviewConfig
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SqlDumpIntegrationTest(
    @Autowired val mockMvc: MockMvc,
    @Autowired val connectionAdapter: ConnectionAdapter,
    @Autowired val connectionRepository: ConnectionRepository,
    @Autowired val executionRequestRepository: ExecutionRequestRepository,
    @Autowired val eventRepository: EventRepository,
    @Autowired val userHelper: UserHelper,
    @Autowired val roleHelper: RoleHelper,
    @Autowired val executionRequestHelper: ExecutionRequestHelper,
) {
    private lateinit var cookie: Cookie

    @BeforeEach
    fun setup() {
        userHelper.createUser(permissions = listOf("*"))
        cookie = userHelper.login(mockMvc = mockMvc)
    }

    @AfterEach
    fun tearDown() {
        eventRepository.deleteAllInBatch()
        executionRequestRepository.deleteAllInBatch()
        connectionRepository.deleteAllInBatch()
        userHelper.deleteAll()
        roleHelper.deleteAll()
    }

    private fun postConnection(
        id: String,
        type: DatasourceType,
        dumpsEnabled: Boolean = false,
        authenticationType: AuthenticationType = AuthenticationType.USER_PASSWORD,
        dryRunEnabled: Boolean = false,
    ): ResultActions {
        val passwordField = if (authenticationType == AuthenticationType.USER_PASSWORD) {
            """"password": "secret","""
        } else {
            ""
        }
        return mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                        "connectionType": "DATASOURCE",
                        "id": "$id",
                        "displayName": "Test $type",
                        "username": "root",
                        $passwordField
                        "authenticationType": "${authenticationType.name}",
                        "type": "${type.name}",
                        "hostname": "localhost",
                        "port": 3306,
                        "dumpsEnabled": $dumpsEnabled,
                        "dryRunEnabled": $dryRunEnabled,
                        "reviewConfig": { "numTotalRequired": 1 }
                    }
                    """.trimIndent(),
                ),
        )
    }

    private fun patchConnection(id: String, fieldsJson: String): ResultActions = mockMvc.perform(
        patch("/connections/$id")
            .cookie(cookie)
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"connectionType": "DATASOURCE", $fieldsJson}"""),
    )

    private fun getConnection(id: String): ResultActions = mockMvc.perform(get("/connections/$id").cookie(cookie))

    private fun postDumpRequest(connectionId: String): ResultActions = mockMvc.perform(
        post("/execution-requests/")
            .cookie(cookie)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """
                {
                    "connectionType": "DATASOURCE",
                    "connectionId": "$connectionId",
                    "title": "Dump $connectionId",
                    "type": "Dump",
                    "description": ""
                }
                """.trimIndent(),
            ),
    )

    private fun seedLegacyConnectionWithDumpsEnabled(
        id: String,
        type: DatasourceType,
        authenticationType: AuthenticationType = AuthenticationType.USER_PASSWORD,
    ) = connectionAdapter.createDatasourceConnection(
        connectionId = ConnectionId(id),
        displayName = "Legacy $type",
        authenticationType = authenticationType,
        databaseName = "appdb",
        maxExecutions = 1,
        username = "root",
        password = if (authenticationType == AuthenticationType.USER_PASSWORD) "secret" else null,
        description = "Legacy connection",
        reviewConfig = ReviewConfig(numTotalRequired = 1),
        port = 3306,
        hostname = "localhost",
        type = type,
        protocol = type.toProtocol(),
        additionalJDBCOptions = "",
        dumpsEnabled = true,
        temporaryAccessEnabled = true,
        explainEnabled = false,
        storeResults = false,
    )

    private fun assertStreamDumpRejected(
        connectionId: String,
        type: DatasourceType,
        authenticationType: AuthenticationType = AuthenticationType.USER_PASSWORD,
        expectedMessage: String,
    ) {
        val author = userHelper.createUser(permissions = listOf("*"))
        val approver = userHelper.createUser(permissions = listOf("*"))
        val authorCookie = userHelper.login(email = author.email, mockMvc = mockMvc)
        val conn = seedLegacyConnectionWithDumpsEnabled(connectionId, type, authenticationType)
        val approvedRequest = executionRequestHelper.createApprovedRequest(
            author = author,
            approver = approver,
            sql = "",
            connection = conn,
            requestType = RequestType.Dump,
        )

        val mvcResult = mockMvc.perform(get("/execution-requests/${approvedRequest.getId()}/dump").cookie(authorCookie))
            .andExpect(request().asyncStarted())
            .andReturn()

        mockMvc.perform(asyncDispatch(mvcResult))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString(expectedMessage)))

        val events = eventRepository.findAll().filter { it.executionRequest.id == approvedRequest.getId() }
        assertThat(events).noneMatch { it.type == EventType.EXECUTE }
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["MYSQL", "MARIADB"])
    fun `creating MySQL or MariaDB connection with dumpsEnabled succeeds and persists`(type: DatasourceType) {
        val id = "dump-${type.name.lowercase()}"
        postConnection(id, type, dumpsEnabled = true)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(true))

        getConnection(id)
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(true))
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["MYSQL", "MARIADB"], mode = EnumSource.Mode.EXCLUDE)
    fun `creating unsupported database connection with dumpsEnabled is rejected`(type: DatasourceType) {
        val id = "bad-${type.name.lowercase()}"
        postConnection(id, type, dumpsEnabled = true)
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are only supported for MySQL and MariaDB")))

        assertThat(connectionRepository.existsById(id)).isFalse()
    }

    @Test
    fun `creating MariaDB connection with AWS IAM auth and dumpsEnabled is rejected`() {
        postConnection(
            "mariadb-iam",
            DatasourceType.MARIADB,
            dumpsEnabled = true,
            authenticationType = AuthenticationType.AWS_IAM,
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("username and password authentication")))

        assertThat(connectionRepository.existsById("mariadb-iam")).isFalse()
    }

    @Test
    fun `updating unsupported database connection to enable dumps is rejected`() {
        postConnection("mongo-conn", DatasourceType.MONGODB).andExpect(status().isOk)

        patchConnection("mongo-conn", """"dumpsEnabled": true""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are only supported for MySQL and MariaDB")))

        getConnection("mongo-conn")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `updating AWS IAM connection to enable dumps is rejected`() {
        postConnection("mariadb-iam", DatasourceType.MARIADB, authenticationType = AuthenticationType.AWS_IAM)
            .andExpect(status().isOk)

        patchConnection("mariadb-iam", """"dumpsEnabled": true""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("username and password authentication")))

        getConnection("mariadb-iam")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching connection type from MariaDB to PostgreSQL while explicitly enabling dumps is rejected`() {
        postConnection("switch-explicit-true", DatasourceType.MARIADB).andExpect(status().isOk)

        patchConnection("switch-explicit-true", """"type": "POSTGRESQL", "dumpsEnabled": true""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are only supported for MySQL and MariaDB")))

        getConnection("switch-explicit-true")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("MARIADB"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching connection type from MariaDB to PostgreSQL clears dumpsEnabled`() {
        postConnection("switch-type", DatasourceType.MARIADB, dumpsEnabled = true).andExpect(status().isOk)

        patchConnection("switch-type", """"type": "POSTGRESQL"""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("POSTGRESQL"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))

        getConnection("switch-type")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching MariaDB authentication to AWS IAM clears dumpsEnabled`() {
        postConnection("switch-auth", DatasourceType.MARIADB, dumpsEnabled = true).andExpect(status().isOk)

        patchConnection("switch-auth", """"authenticationType": "AWS_IAM"""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.authenticationType").value("AWS_IAM"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))

        getConnection("switch-auth")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `updating unrelated field on legacy PostgreSQL connection with dumpsEnabled clears it`() {
        seedLegacyConnectionWithDumpsEnabled("legacy-pg-patch", DatasourceType.POSTGRESQL)

        patchConnection("legacy-pg-patch", """"displayName": "Renamed Postgres"""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.displayName").value("Renamed Postgres"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))

        getConnection("legacy-pg-patch")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching connection with dryRunEnabled to MongoDB is rejected unless dryRunEnabled is cleared`() {
        postConnection("pg-dryrun", DatasourceType.POSTGRESQL, dryRunEnabled = true).andExpect(status().isOk)

        patchConnection("pg-dryrun", """"type": "MONGODB"""")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Dry run is not supported for MongoDB")))

        patchConnection("pg-dryrun", """"type": "MONGODB", "dryRunEnabled": false""")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("MONGODB"))
            .andExpect(jsonPath("$.dryRunEnabled").value(false))
    }

    @Test
    fun `creating Dump request succeeds for MariaDB connection with dumpsEnabled`() {
        postConnection("mariadb-dump", DatasourceType.MARIADB, dumpsEnabled = true).andExpect(status().isOk)

        postDumpRequest("mariadb-dump")
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("Dump"))
    }

    @Test
    fun `creating Dump request is rejected when dumpsEnabled is false`() {
        postConnection("mariadb-nodump", DatasourceType.MARIADB, dumpsEnabled = false).andExpect(status().isOk)

        postDumpRequest("mariadb-nodump")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Dumps are not enabled for this connection")))

        assertThat(executionRequestRepository.findAll()).noneMatch { it.connection.id == "mariadb-nodump" }
    }

    @Test
    fun `creating Dump request is rejected for legacy unsupported connection with dumpsEnabled`() {
        seedLegacyConnectionWithDumpsEnabled("legacy-pg", DatasourceType.POSTGRESQL)

        postDumpRequest("legacy-pg")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are not supported for POSTGRESQL")))

        assertThat(executionRequestRepository.findAll()).noneMatch { it.connection.id == "legacy-pg" }
    }

    @Test
    fun `creating Dump request is rejected for legacy AWS IAM connection with dumpsEnabled`() {
        seedLegacyConnectionWithDumpsEnabled("legacy-iam", DatasourceType.MARIADB, AuthenticationType.AWS_IAM)

        postDumpRequest("legacy-iam")
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Only UserPassword authentication is supported")))

        assertThat(executionRequestRepository.findAll()).noneMatch { it.connection.id == "legacy-iam" }
    }

    @Test
    fun `streaming SQL dump rejects legacy unsupported connection before saving Execute event`() {
        assertStreamDumpRejected(
            connectionId = "legacy-pg-stream",
            type = DatasourceType.POSTGRESQL,
            expectedMessage = "Unsupported database type: POSTGRESQL",
        )
    }

    @Test
    fun `streaming SQL dump rejects legacy AWS IAM connection before saving Execute event`() {
        assertStreamDumpRejected(
            connectionId = "legacy-iam-stream",
            type = DatasourceType.MARIADB,
            authenticationType = AuthenticationType.AWS_IAM,
            expectedMessage = "Only UserPassword authentication is supported",
        )
    }
}
