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
import org.springframework.ldap.support.LdapNameBuilder
import javax.naming.Name
import javax.naming.directory.BasicAttributes

class LdapUserDetailsServiceTest {

    private val ldapTemplate: LdapTemplate = mockk()
    private val userAuthService: UserAuthService = mockk()
    private val roleSyncService: RoleSyncService = mockk()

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
    fun `loadUserByDn looks up exact bound DN and requests configured attributes plus memberOf`() {
        val props = LdapProperties().apply {
            uniqueIdentifierAttribute = "uid"
            emailAttribute = "mail"
            fullNameAttribute = "cn"
        }
        val attrs = BasicAttributes().apply {
            put("uid", "nilj")
            put("mail", "nilj@example.com")
            put("cn", "Niklas Ljung")
        }
        val dnSlot = slot<Name>()
        val requestedAttrsSlot = slot<Array<String>>()
        every {
            ldapTemplate.lookup(
                capture(dnSlot),
                capture(requestedAttrsSlot),
                any<AttributesMapper<Map<String, Any?>>>(),
            )
        } answers {
            val mapper = thirdArg<AttributesMapper<Map<String, Any?>>>()
            mapper.mapFromAttributes(attrs)
        }
        every { roleSyncService.extractGroupsFromLdapDn(emptyList()) } returns emptyList()
        every {
            userAuthService.findOrCreateUser(
                idpIdentifier = IdpIdentifier.Ldap("nilj"),
                email = "nilj@example.com",
                fullName = "Niklas Ljung",
                idpGroups = emptyList(),
                requireLicense = false,
            )
        } returns User(
            id = UserId("user-1"),
            email = "nilj@example.com",
            fullName = "Niklas Ljung",
            ldapIdentifier = "nilj",
        )

        val boundDn = LdapNameBuilder.newInstance("cn=users,cn=accounts").add("uid", "nilj").build()
        val service = LdapUserDetailsService(props, ldapTemplate, userAuthService, roleSyncService)
        val details = service.loadUserByDn(boundDn)

        assertThat(dnSlot.captured).isEqualTo(boundDn)
        assertThat(requestedAttrsSlot.captured).containsExactly("uid", "mail", "cn", "memberOf")
        assertThat(details.username).isEqualTo("nilj@example.com")
    }
}
