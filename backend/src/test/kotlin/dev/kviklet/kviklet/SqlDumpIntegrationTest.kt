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

    private fun createConnectionJson(
        id: String,
        type: DatasourceType,
        dumpsEnabled: Boolean,
        authenticationType: AuthenticationType = AuthenticationType.USER_PASSWORD,
        dryRunEnabled: Boolean = false,
    ): String {
        val passwordField = if (authenticationType == AuthenticationType.USER_PASSWORD) {
            """"password": "secret","""
        } else {
            ""
        }
        return """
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
                "reviewConfig": {
                    "numTotalRequired": 1
                }
            }
        """.trimIndent()
    }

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

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["MYSQL", "MARIADB"])
    fun `creating MySQL or MariaDB connection with dumpsEnabled succeeds and persists`(type: DatasourceType) {
        val id = "dump-${type.name.lowercase()}"
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson(id, type, dumpsEnabled = true)),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(true))

        mockMvc.perform(get("/connections/$id").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(true))
    }

    @ParameterizedTest
    @EnumSource(value = DatasourceType::class, names = ["MYSQL", "MARIADB"], mode = EnumSource.Mode.EXCLUDE)
    fun `creating unsupported database connection with dumpsEnabled is rejected`(type: DatasourceType) {
        val id = "bad-${type.name.lowercase()}"
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson(id, type, dumpsEnabled = true)),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are only supported for MySQL and MariaDB")))

        assertThat(connectionRepository.existsById(id)).isFalse()
    }

    @Test
    fun `creating MariaDB connection with AWS IAM auth and dumpsEnabled is rejected`() {
        val id = "mariadb-iam"
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    createConnectionJson(
                        id = id,
                        type = DatasourceType.MARIADB,
                        dumpsEnabled = true,
                        authenticationType = AuthenticationType.AWS_IAM,
                    ),
                ),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("username and password authentication")))

        assertThat(connectionRepository.existsById(id)).isFalse()
    }

    @Test
    fun `updating unsupported database connection to enable dumps is rejected`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson("mongo-conn", DatasourceType.MONGODB, dumpsEnabled = false)),
        ).andExpect(status().isOk)

        mockMvc.perform(
            patch("/connections/mongo-conn")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "dumpsEnabled": true}"""),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are only supported for MySQL and MariaDB")))

        mockMvc.perform(get("/connections/mongo-conn").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `updating AWS IAM connection to enable dumps is rejected`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    createConnectionJson(
                        id = "mariadb-iam",
                        type = DatasourceType.MARIADB,
                        dumpsEnabled = false,
                        authenticationType = AuthenticationType.AWS_IAM,
                    ),
                ),
        ).andExpect(status().isOk)

        mockMvc.perform(
            patch("/connections/mariadb-iam")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "dumpsEnabled": true}"""),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("username and password authentication")))

        mockMvc.perform(get("/connections/mariadb-iam").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching connection type from MariaDB to PostgreSQL while explicitly enabling dumps is rejected`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson("switch-explicit-true", DatasourceType.MARIADB, dumpsEnabled = false)),
        ).andExpect(status().isOk)

        mockMvc.perform(
            patch("/connections/switch-explicit-true")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "type": "POSTGRESQL", "dumpsEnabled": true}"""),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are only supported for MySQL and MariaDB")))

        mockMvc.perform(get("/connections/switch-explicit-true").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("MARIADB"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching connection type from MariaDB to PostgreSQL clears dumpsEnabled`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson("switch-type", DatasourceType.MARIADB, dumpsEnabled = true)),
        ).andExpect(status().isOk)

        mockMvc.perform(
            patch("/connections/switch-type")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "type": "POSTGRESQL"}"""),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("POSTGRESQL"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))

        mockMvc.perform(get("/connections/switch-type").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching MariaDB authentication to AWS IAM clears dumpsEnabled`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson("switch-auth", DatasourceType.MARIADB, dumpsEnabled = true)),
        ).andExpect(status().isOk)

        mockMvc.perform(
            patch("/connections/switch-auth")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "authenticationType": "AWS_IAM"}"""),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.authenticationType").value("AWS_IAM"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))

        mockMvc.perform(get("/connections/switch-auth").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `updating unrelated field on legacy PostgreSQL connection with dumpsEnabled clears it`() {
        seedLegacyConnectionWithDumpsEnabled("legacy-pg-patch", DatasourceType.POSTGRESQL)

        mockMvc.perform(
            patch("/connections/legacy-pg-patch")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "displayName": "Renamed Postgres"}"""),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.displayName").value("Renamed Postgres"))
            .andExpect(jsonPath("$.dumpsEnabled").value(false))

        mockMvc.perform(get("/connections/legacy-pg-patch").cookie(cookie))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.dumpsEnabled").value(false))
    }

    @Test
    fun `switching connection with dryRunEnabled to MongoDB is rejected unless dryRunEnabled is cleared`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    createConnectionJson(
                        id = "pg-dryrun",
                        type = DatasourceType.POSTGRESQL,
                        dumpsEnabled = false,
                        dryRunEnabled = true,
                    ),
                ),
        ).andExpect(status().isOk)

        mockMvc.perform(
            patch("/connections/pg-dryrun")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "type": "MONGODB"}"""),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Dry run is not supported for MongoDB")))

        mockMvc.perform(
            patch("/connections/pg-dryrun")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"connectionType": "DATASOURCE", "type": "MONGODB", "dryRunEnabled": false}"""),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("MONGODB"))
            .andExpect(jsonPath("$.dryRunEnabled").value(false))
    }

    @Test
    fun `creating Dump request succeeds for MariaDB connection with dumpsEnabled`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson("mariadb-dump", DatasourceType.MARIADB, dumpsEnabled = true)),
        ).andExpect(status().isOk)

        mockMvc.perform(
            post("/execution-requests/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                        "connectionType": "DATASOURCE",
                        "connectionId": "mariadb-dump",
                        "title": "Backup MariaDB",
                        "type": "Dump",
                        "description": "Nightly backup"
                    }
                    """.trimIndent(),
                ),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.type").value("Dump"))
    }

    @Test
    fun `creating Dump request is rejected when dumpsEnabled is false`() {
        mockMvc.perform(
            post("/connections/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(createConnectionJson("mariadb-nodump", DatasourceType.MARIADB, dumpsEnabled = false)),
        ).andExpect(status().isOk)

        mockMvc.perform(
            post("/execution-requests/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                        "connectionType": "DATASOURCE",
                        "connectionId": "mariadb-nodump",
                        "title": "Backup MariaDB",
                        "type": "Dump",
                        "description": ""
                    }
                    """.trimIndent(),
                ),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Dumps are not enabled for this connection")))

        assertThat(executionRequestRepository.findAll()).noneMatch { it.connection.id == "mariadb-nodump" }
    }

    @Test
    fun `creating Dump request is rejected for legacy unsupported connection with dumpsEnabled`() {
        seedLegacyConnectionWithDumpsEnabled("legacy-pg", DatasourceType.POSTGRESQL)

        mockMvc.perform(
            post("/execution-requests/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                        "connectionType": "DATASOURCE",
                        "connectionId": "legacy-pg",
                        "title": "Dump Postgres",
                        "type": "Dump",
                        "description": ""
                    }
                    """.trimIndent(),
                ),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("SQL dumps are not supported for POSTGRESQL")))

        assertThat(executionRequestRepository.findAll()).noneMatch { it.connection.id == "legacy-pg" }
    }

    @Test
    fun `creating Dump request is rejected for legacy AWS IAM connection with dumpsEnabled`() {
        seedLegacyConnectionWithDumpsEnabled("legacy-iam", DatasourceType.MARIADB, AuthenticationType.AWS_IAM)

        mockMvc.perform(
            post("/execution-requests/")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                        "connectionType": "DATASOURCE",
                        "connectionId": "legacy-iam",
                        "title": "Dump IAM",
                        "type": "Dump",
                        "description": ""
                    }
                    """.trimIndent(),
                ),
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Only UserPassword authentication is supported")))

        assertThat(executionRequestRepository.findAll()).noneMatch { it.connection.id == "legacy-iam" }
    }

    @Test
    fun `streaming SQL dump rejects legacy unsupported connection before saving Execute event`() {
        val author = userHelper.createUser(permissions = listOf("*"))
        val approver = userHelper.createUser(permissions = listOf("*"))
        val authorCookie = userHelper.login(email = author.email, mockMvc = mockMvc)
        val legacyPgConn = seedLegacyConnectionWithDumpsEnabled("legacy-pg-stream", DatasourceType.POSTGRESQL)
        val approvedRequest = executionRequestHelper.createApprovedRequest(
            author = author,
            approver = approver,
            sql = "",
            connection = legacyPgConn,
            requestType = RequestType.Dump,
        )

        val mvcResult = mockMvc.perform(
            get("/execution-requests/${approvedRequest.getId()}/dump")
                .cookie(authorCookie),
        )
            .andExpect(request().asyncStarted())
            .andReturn()

        mockMvc.perform(asyncDispatch(mvcResult))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Unsupported database type: POSTGRESQL")))

        val events = eventRepository.findAll().filter { it.executionRequest.id == approvedRequest.getId() }
        assertThat(events).noneMatch { it.type == EventType.EXECUTE }
    }

    @Test
    fun `streaming SQL dump rejects legacy AWS IAM connection before saving Execute event`() {
        val author = userHelper.createUser(permissions = listOf("*"))
        val approver = userHelper.createUser(permissions = listOf("*"))
        val authorCookie = userHelper.login(email = author.email, mockMvc = mockMvc)
        val legacyIamConn = seedLegacyConnectionWithDumpsEnabled(
            "legacy-iam-stream",
            DatasourceType.MARIADB,
            AuthenticationType.AWS_IAM,
        )
        val approvedRequest = executionRequestHelper.createApprovedRequest(
            author = author,
            approver = approver,
            sql = "",
            connection = legacyIamConn,
            requestType = RequestType.Dump,
        )

        val mvcResult = mockMvc.perform(
            get("/execution-requests/${approvedRequest.getId()}/dump")
                .cookie(authorCookie),
        )
            .andExpect(request().asyncStarted())
            .andReturn()

        mockMvc.perform(asyncDispatch(mvcResult))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message", containsString("Only UserPassword authentication is supported")))

        val events = eventRepository.findAll().filter { it.executionRequest.id == approvedRequest.getId() }
        assertThat(events).noneMatch { it.type == EventType.EXECUTE }
    }
}
