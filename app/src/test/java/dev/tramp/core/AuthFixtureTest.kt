package dev.tramp.core

import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Fixtures
import dev.tramp.protocol.Json
import dev.tramp.protocol.asBool
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.opt
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runs the canonical `auth` fixture against [RemoteAuthenticator], the single authorizer every
 * remote transport uses. The same fixture ships with both client repositories.
 */
class AuthFixtureTest {
    private val fixture = Fixtures.load("auth")
    private val token = fixture.requiredString("token")
    private val seed = fixture.required("seed_client").asObj("seed_client")

    private fun trustWithFixtureClient(): ClientTrustStore = InMemoryClientTrustStore(
        listOf(
            TrustedClient(
                clientId = seed.requiredString("client_id"),
                name = seed.requiredString("name"),
                keyHash = RemoteAuthenticator.sha256Base64(seed.requiredString("client_key")),
                createdNs = 0,
                lastSeenNs = 0,
            ),
        ),
    )

    private fun authenticator(trust: ClientTrustStore = trustWithFixtureClient()) = RemoteAuthenticator(
        trust = trust,
        accessToken = token,
        transport = TransportKind.BLUETOOTH,
        transportIdentity = "AA:BB:CC:DD:EE:FF",
        clockNs = { 1_000 },
    )

    @Test
    fun every_hello_case_matches_its_expectation() {
        for (case in Fixtures.cases("auth")) {
            val name = case.requiredString("name")
            assertEquals(name, "hello", case.requiredString("kind"))
            val auth = authenticator()
            val hello = case.required("hello").asObj("hello")
            val error = auth.authorizeOrError(hello)
            val expect = case.required("expect").asObj("expect")
            val authorized = expect.required("authorized").asBool("authorized")
            if (authorized) {
                assertNull("$name should be authorised: ${error?.message}", error)
                assertNotNull("$name must identify the client", auth.grantedClientId())
            } else {
                assertNotNull("$name should be rejected", error)
                assertEquals(ErrorCode.UNAUTHORIZED, error!!.code)
                assertEquals(name, expect.requiredString("reason"), error.details["reason"]?.asString("reason"))
            }
            val issues = expect.opt("issues_credential")?.asBool("issues_credential") ?: false
            assertEquals(name, issues, auth.issuedCredentialJson() != null)
            if (issues) {
                val credential = auth.issuedCredentialJson()!!
                for (field in fixture.required("welcome").asObj("welcome").requiredArray("client_credential_fields")) {
                    assertNotNull("$name credential lacks a field", credential.opt(field.asString("field")))
                }
            }
        }
    }

    @Test
    fun an_issued_credential_authenticates_later() {
        val trust = InMemoryClientTrustStore()
        val first = authenticator(trust)
        val enrol = Fixtures.cases("auth").first { it.requiredString("name") == "token-enrol" }
        assertNull(first.authorizeOrError(enrol.required("hello").asObj("hello")))
        val credential = first.issuedCredentialJson()!!
        assertTrue("the key must be stored hashed", trust.all().single().keyHash != credential.requiredString("client_key"))

        val second = authenticator(trust)
        val reuse = Fixtures.cases("auth").first { it.requiredString("name") == "client-key" }
        val hello = reuse.required("hello").asObj("hello")
        val fields = LinkedHashMap(hello.fields)
        fields["auth"] = Json.obj(
            "method" to Json.str("client_key"),
            "client_id" to credential.required("client_id"),
            "client_key" to credential.required("client_key"),
        )
        assertNull(second.authorizeOrError(Json.Obj(fields)))
        assertEquals(credential.requiredString("client_id"), second.grantedClientId())
    }

    @Test
    fun the_welcome_fixture_describes_the_core() {
        val welcome = fixture.required("welcome").asObj("welcome")
        val harness = CoreHarness()
        try {
            val client = harness.client()
            val body = TestClient.okBody(client.hello())
            for (field in welcome.requiredArray("required_fields")) {
                val key = field.asString("field")
                assertNotNull("the welcome must carry '$key'", body.opt(key))
            }
            val transport = body.required("transport").asObj("transport")
            val kind = transport.requiredString("kind")
            assertTrue(
                "unexpected transport kind $kind",
                welcome.requiredArray("transport_kinds").any { it.asString("kind") == kind },
            )
            if (welcome.required("capabilities_transports").asBool("capabilities_transports")) {
                assertTrue(body.required("capabilities").asObj("capabilities").has("transports"))
            }
        } finally {
            harness.core.stop()
        }
    }
}
