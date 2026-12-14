package dev.tramp.core

import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Json
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredString
import java.security.SecureRandom
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The interactive authorisation flow, end to end through the shared core.
 *
 * The gate stands in for the phone's notification: it records the request the operator would
 * see and completes it when the test says so. Everything else — the deferred `hello`, the
 * pending event, the credential issuance, cancellation and expiry — is the production path.
 */
class AuthorisationFlowTest {
    private lateinit var harness: CoreHarness
    private val challenge: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val binding = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private class FakeGate : AuthorisationGate {
        val requests = ArrayList<AuthorisationRequestSpec>()
        private val decisions = LinkedHashMap<String, (AuthorisationDecision) -> Unit>()

        override fun request(
            spec: AuthorisationRequestSpec,
            decided: (AuthorisationDecision) -> Unit,
        ): AuthorisationHandle {
            requests.add(spec)
            decisions[spec.pendingId] = decided
            return object : AuthorisationHandle {
                override fun cancel() {
                    decisions.remove(spec.pendingId)
                }

                override fun state(): AuthorisationState =
                    if (decisions.containsKey(spec.pendingId)) {
                        AuthorisationState.PENDING
                    } else {
                        AuthorisationState.CANCELLED
                    }
            }
        }

        fun approve(index: Int = requests.lastIndex) {
            val spec = requests[index]
            decisions.remove(spec.pendingId)?.invoke(AuthorisationDecision.Approved)
        }

        fun deny(index: Int = requests.lastIndex) {
            val spec = requests[index]
            decisions.remove(spec.pendingId)?.invoke(AuthorisationDecision.Denied)
        }
    }

    @Before
    fun setUp() {
        harness = CoreHarness()
    }

    @After
    fun tearDown() {
        harness.stop()
    }

    private fun authenticator(
        gate: AuthorisationGate,
        trust: ClientTrustStore = InMemoryClientTrustStore(),
        ledger: AuthorisationLedger? = null,
    ) = RemoteAuthenticator(
        trust = trust,
        accessToken = "unused-token",
        transport = TransportKind.NETWORK,
        transportIdentity = "192.168.43.2",
        clockNs = { harness.nowNs() },
        serverId = "server-test",
        serverName = "Test phone",
        gate = gate,
        ledger = ledger,
        channelBinding = binding,
    )

    private fun interactiveHello(name: String = "TRAMP Inspector"): Json.Obj = Json.obj(
        "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
        "formats" to Json.arr(listOf(Json.str("midi1_bytes"), Json.str("ump"))),
        "auth" to Json.obj(
            "method" to Json.str("authorize"),
            "client_name" to Json.str(name),
            "client_host" to Json.str("fedora-workstation"),
            "challenge" to Json.str(Base64.getEncoder().encodeToString(challenge)),
        ),
    )

    private fun client(auth: RemoteAuthenticator, name: String = "laptop"): TestClient =
        harness.client(
            name = name,
            authorizeHello = auth::authorize,
            transport = TransportKind.NETWORK,
            transportIdentity = "192.168.43.2",
            welcomeExtra = {
                val credential = auth.issuedCredentialJson()
                if (credential == null) Json.obj() else Json.obj("client_credential" to credential)
            },
            grantedClientId = auth::grantedClientId,
            probeOnly = auth::identifiesOnly,
        )

    @Test
    fun an_unknown_client_is_held_deferred_and_cannot_do_anything_until_approved() {
        val gate = FakeGate()
        val trust = InMemoryClientTrustStore()
        val auth = authenticator(gate, trust)
        val c = client(auth)

        // The hello is held open: no response yet, but exactly one pending event.
        assertNull(c.tryRequest("hello", interactiveHello()))
        val pending = c.events("auth.pending").single()
        val body = pending.required("body").asObj("body")
        assertEquals("server-test", body.requiredString("server_id"))
        assertEquals("network", body.required("transport").asObj("transport").requiredString("kind"))
        assertEquals("pending-", body.requiredString("pending_id").substring(0, 8))
        assertEquals(1, gate.requests.size)
        assertEquals("TRAMP Inspector", gate.requests[0].clientName)
        assertEquals("fedora-workstation", gate.requests[0].clientHost)

        // Nothing is authorised while pending, not even discovery.
        TestClient.expectError("UNAUTHORIZED", c.request("devices.list"))
        assertTrue("no credential may exist yet", trust.all().isEmpty())

        // The operator approves; the same connection completes its hello.
        gate.approve()
        val welcome = TestClient.okBody(c.response("req-1") ?: error("no hello response"))
        val credential = welcome.required("client_credential").asObj("client_credential")
        assertNotNull(credential.requiredString("client_key"))
        assertEquals(1, trust.all().size)
        assertEquals(trust.all()[0].clientId, auth.grantedClientId())
        // The issued credential is usable on a later connection without another prompt.
        assertEquals(1, gate.requests.size)
        assertNotNull(c.request("devices.list"))
    }

    @Test
    fun a_denied_request_reports_denied_and_closes_the_connection() {
        val gate = FakeGate()
        val trust = InMemoryClientTrustStore()
        val c = client(authenticator(gate, trust))
        assertNull(c.tryRequest("hello", interactiveHello()))
        gate.deny()
        val response = c.response("req-1") ?: error("no denial response")
        assertEquals(ErrorCode.UNAUTHORIZED.name, TestClient.errorCode(response))
        assertEquals(
            "DENIED",
            TestClient.errorDetails(response)!!.requiredString("reason"),
        )
        assertTrue(c.closed)
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun an_unanswered_request_expires_without_issuing_anything() {
        val gate = FakeGate()
        val trust = InMemoryClientTrustStore()
        val ledger = AuthorisationLedger()
        val c = client(authenticator(gate, trust, ledger))
        assertNull(c.tryRequest("hello", interactiveHello()))
        assertEquals(AuthorisationState.PENDING, ledger.pending().single().state)

        harness.advance(121_000)

        val response = c.response("req-1") ?: error("no expiry response")
        assertEquals(ErrorCode.UNAUTHORIZED.name, TestClient.errorCode(response))
        assertEquals(
            "APPROVAL_EXPIRED",
            TestClient.errorDetails(response)!!.requiredString("reason"),
        )
        assertTrue(c.closed)
        assertTrue(trust.all().isEmpty())
        assertEquals(AuthorisationState.EXPIRED, ledger.all().single().state)
    }

    @Test
    fun a_client_can_cancel_its_pending_request() {
        val gate = FakeGate()
        val c = client(authenticator(gate))
        val hello = c.tryRequest("hello", interactiveHello())
        assertNull(hello)
        val pendingId = c.events("auth.pending").single()
            .required("body").asObj("body").requiredString("pending_id")

        val cancel = c.request("auth.cancel", Json.obj("pending_id" to Json.str(pendingId)))
        assertNotNull(cancel)
        assertTrue(c.closed)

        // A decision arriving after cancellation must not resurrect the session.
        gate.approve()
        assertNull(c.response("req-1"))
    }

    @Test
    fun an_identification_probe_reports_identity_only_and_closes() {
        val gate = FakeGate()
        val trust = InMemoryClientTrustStore()
        val c = client(authenticator(gate, trust))
        val body = Json.obj(
            "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
            "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
            "auth" to Json.obj("method" to Json.str("identify")),
        )
        val response = TestClient.okBody(c.request("hello", body))
        assertEquals("server-test", response.requiredString("server_id"))
        assertEquals(true, (response.required("identified") as Json.Bool).value)
        assertFalse(response.fields.containsKey("client_credential"))
        assertTrue("a probe is closed immediately", c.closed)
        assertTrue("a probe prompts nobody", gate.requests.isEmpty())
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun the_verification_code_binds_the_certificate_and_the_challenge() {
        val first = RemoteAuthenticator.verificationCode(binding, challenge, "pending-1")
        val again = RemoteAuthenticator.verificationCode(binding, challenge, "pending-1")
        val otherBinding = RemoteAuthenticator.verificationCode(
            "ff".repeat(32),
            challenge,
            "pending-1",
        )
        assertEquals(first, again)
        assertTrue(first.matches(Regex("[0-9]{6}")))
        assertFalse(
            "an interposed certificate produces a different code",
            first == otherBinding,
        )
    }
}
