package dev.kviklet.kviklet

import dev.kviklet.kviklet.db.UserAdapter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.time.Duration

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext
class LDAPSearchBaseTest {

    @Autowired
    private lateinit var userAdapter: UserAdapter

    @Autowired
    private lateinit var mockMvc: MockMvc

    companion object {
        @Container
        val ldapContainer = GenericContainer("osixia/openldap:1.5.0")
            .withExposedPorts(389, 636)
            .withEnv(
                mapOf(
                    "LDAP_ORGANISATION" to "Test Org",
                    "LDAP_DOMAIN" to "example.org",
                    "LDAP_ADMIN_PASSWORD" to "admin",
                    "LDAP_CONFIG_PASSWORD" to "config",
                ),
            )
            .waitingFor(Wait.forLogMessage(".*Start OpenLDAP.*", 1))
            .withStartupTimeout(Duration.ofMinutes(2))

        private fun ldapAdd(ldifContent: String, prefix: String) {
            val tempFile = Files.createTempFile(prefix, ".ldif")
            try {
                Files.write(tempFile, ldifContent.toByteArray())
                ldapContainer.copyFileToContainer(
                    MountableFile.forHostPath(tempFile),
                    "/tmp/$prefix.ldif",
                )
                val result = ldapContainer.execInContainer(
                    "ldapadd",
                    "-x",
                    "-D",
                    "cn=admin,dc=example,dc=org",
                    "-w",
                    "admin",
                    "-f",
                    "/tmp/$prefix.ldif",
                )
                check(result.exitCode == 0) {
                    "ldapadd failed for $prefix: ${result.stderr}"
                }
            } finally {
                Files.deleteIfExists(tempFile)
            }
        }

        @BeforeAll
        @JvmStatic
        fun setupLdap() {
            Thread.sleep(2000)

            val passwordHash = ldapContainer.execInContainer("slappasswd", "-s", "password").stdout.trim()

            // Mirror FreeIPA's directory structure: cn=compat is created BEFORE cn=accounts and
            // contains shadow entries with the same uid:
            // - freeipa.user: compat entry has no mail attribute
            // - shadow.mail: compat entry has a different mail attribute (would cause identity mix-up
            //   if attribute lookup searched the full base instead of looking up the bound DN)
            ldapAdd(
                """
                dn: cn=compat,dc=example,dc=org
                objectClass: top
                objectClass: organizationalRole
                cn: compat

                dn: cn=users,cn=compat,dc=example,dc=org
                objectClass: top
                objectClass: organizationalRole
                cn: users

                dn: uid=freeipa.user,cn=users,cn=compat,dc=example,dc=org
                objectClass: inetOrgPerson
                cn: FreeIPA Compat Entry
                sn: User
                uid: freeipa.user
                userPassword: $passwordHash

                dn: uid=shadow.mail,cn=users,cn=compat,dc=example,dc=org
                objectClass: inetOrgPerson
                cn: Wrong Shadow User
                sn: Shadow
                uid: shadow.mail
                mail: wrong@compat.example.org
                userPassword: $passwordHash

                dn: uid=compat.only,cn=users,cn=compat,dc=example,dc=org
                objectClass: inetOrgPerson
                cn: Compat Only
                sn: Only
                uid: compat.only
                mail: compat.only@example.org
                userPassword: $passwordHash

                dn: cn=accounts,dc=example,dc=org
                objectClass: top
                objectClass: organizationalRole
                cn: accounts

                dn: cn=users,cn=accounts,dc=example,dc=org
                objectClass: top
                objectClass: organizationalRole
                cn: users

                dn: uid=freeipa.user,cn=users,cn=accounts,dc=example,dc=org
                objectClass: inetOrgPerson
                cn: FreeIPA User
                sn: User
                uid: freeipa.user
                mail: freeipa.user@example.org
                userPassword: $passwordHash

                dn: uid=shadow.mail,cn=users,cn=accounts,dc=example,dc=org
                objectClass: inetOrgPerson
                cn: Real Account User
                sn: Shadow
                uid: shadow.mail
                mail: real@accounts.example.org
                userPassword: $passwordHash
                """.trimIndent(),
                "freeipa-tree",
            )
        }

        @JvmStatic
        @DynamicPropertySource
        fun configureLdapProperties(registry: DynamicPropertyRegistry) {
            registry.add("ldap.url") { "ldap://${ldapContainer.host}:${ldapContainer.getMappedPort(389)}" }
            registry.add("ldap.base") { "dc=example,dc=org" }
            registry.add("ldap.principal") { "cn=admin,dc=example,dc=org" }
            registry.add("ldap.password") { "admin" }
            registry.add("ldap.enabled") { "true" }
            registry.add("ldap.userOu") { "people" }
            registry.add("ldap.searchBase") { "cn=users,cn=accounts" }
            registry.add("ldap.uniqueIdentifierAttribute") { "uid" }
            registry.add("ldap.emailAttribute") { "mail" }
            registry.add("ldap.fullNameAttribute") { "cn" }
        }
    }

    @AfterEach
    fun cleanup() {
        userAdapter.deleteAll()
    }

    @Test
    fun `authenticate with custom searchBase ignores shadow entry without mail outside searchBase`() {
        mockMvc.perform(
            post("/login")
                .content(
                    """
                    {
                        "email": "freeipa.user",
                        "password": "password"
                    }
                    """.trimIndent(),
                )
                .contentType("application/json"),
        ).andExpect(status().isOk)

        val user = userAdapter.findByEmail("freeipa.user@example.org")
        assertThat(user).isNotNull
        assertThat(user?.ldapIdentifier).isEqualTo("freeipa.user")
        assertThat(user?.fullName).isEqualTo("FreeIPA User")
    }

    @Test
    fun `authenticate reads attributes from bound DN instead of colliding entry with different mail`() {
        mockMvc.perform(
            post("/login")
                .content(
                    """
                    {
                        "email": "shadow.mail",
                        "password": "password"
                    }
                    """.trimIndent(),
                )
                .contentType("application/json"),
        ).andExpect(status().isOk)

        assertThat(userAdapter.findByEmail("wrong@compat.example.org")).isNull()
        val user = userAdapter.findByEmail("real@accounts.example.org")
        assertThat(user).isNotNull
        assertThat(user?.ldapIdentifier).isEqualTo("shadow.mail")
        assertThat(user?.fullName).isEqualTo("Real Account User")
    }

    @Test
    fun `user outside configured searchBase cannot authenticate`() {
        mockMvc.perform(
            post("/login")
                .content(
                    """
                    {
                        "email": "compat.only",
                        "password": "password"
                    }
                    """.trimIndent(),
                )
                .contentType("application/json"),
        ).andExpect(status().isUnauthorized)
    }
}
