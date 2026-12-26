package dev.kviklet.kviklet.security.ldap

import dev.kviklet.kviklet.db.User
import dev.kviklet.kviklet.db.UserId
import dev.kviklet.kviklet.security.IdpIdentifier
import dev.kviklet.kviklet.security.UserAuthService
import dev.kviklet.kviklet.service.RoleSyncService
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.ldap.core.AttributesMapper
import org.springframework.ldap.core.LdapTemplate
import org.springframework.ldap.query.LdapQuery
import javax.naming.directory.BasicAttributes

class LdapUserDetailsServiceTest {

    private val ldapTemplate: LdapTemplate = mockk()
    private val userAuthService: UserAuthService = mockk()
    private val roleSyncService: RoleSyncService = mockk()

    private fun stubUserLookup(uid: String, email: String, fullName: String): io.mockk.CapturingSlot<LdapQuery> {
        val attrs = BasicAttributes().apply {
            put("uid", uid)
            put("mail", email)
            put("cn", fullName)
        }
        val querySlot = slot<LdapQuery>()
        every {
            ldapTemplate.search(capture(querySlot), any<AttributesMapper<Map<String, Any?>>>())
        } answers {
            val mapper = secondArg<AttributesMapper<Map<String, Any?>>>()
            listOf(mapper.mapFromAttributes(attrs))
        }
        every { roleSyncService.extractGroupsFromLdapDn(emptyList()) } returns emptyList()
        every {
            userAuthService.findOrCreateUser(
                idpIdentifier = IdpIdentifier.Ldap(uid),
                email = email,
                fullName = fullName,
                idpGroups = emptyList(),
                requireLicense = false,
            )
        } returns User(
            id = UserId("user-1"),
            email = email,
            fullName = fullName,
            ldapIdentifier = uid,
        )
        return querySlot
    }

    @Test
    fun `resolvedSearchBase prefers non-blank searchBase over userOu`() {
        val props = LdapProperties().apply {
            userOu = "people"
            searchBase = "cn=users,cn=accounts"
        }
        assertThat(props.resolvedSearchBase()).isEqualTo("cn=users,cn=accounts")

        props.searchBase = "   "
        assertThat(props.resolvedSearchBase()).isEqualTo("ou=people")

        props.searchBase = null
        assertThat(props.resolvedSearchBase()).isEqualTo("ou=people")
    }

    @Test
    fun `loadUserByLdapIdentifier scopes LDAP attribute query to configured searchBase`() {
        val props = LdapProperties().apply {
            userOu = "people"
            searchBase = "cn=users,cn=accounts"
        }
        val querySlot = stubUserLookup("nilj", "nilj@example.com", "Niklas Ljung")

        val service = LdapUserDetailsService(props, ldapTemplate, userAuthService, roleSyncService)
        val details = service.loadUserByLdapIdentifier("nilj")

        assertThat(querySlot.captured.base().toString()).isEqualTo("cn=users,cn=accounts")
        assertThat(details.username).isEqualTo("nilj@example.com")
    }

    @Test
    fun `loadUserByLdapIdentifier falls back to userOu when searchBase is blank`() {
        val props = LdapProperties().apply {
            userOu = "staff"
            searchBase = ""
        }
        val querySlot = stubUserLookup("alice", "alice@example.com", "Alice Smith")

        val service = LdapUserDetailsService(props, ldapTemplate, userAuthService, roleSyncService)
        service.loadUserByLdapIdentifier("alice")

        assertThat(querySlot.captured.base().toString()).isEqualTo("ou=staff")
    }
}
