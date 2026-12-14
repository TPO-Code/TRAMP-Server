package dev.tramp.core

import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Json
import dev.tramp.protocol.WireError
import dev.tramp.protocol.asBool
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.opt
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Authentication and transport-independence of the shared core.
 *
 * The same core must serve every remote transport: identical credentials, identical welcome
 * reporting, identical leases. These tests use the in-process harness, which is the same core the
 * Bluetooth and USB listeners drive on a device.
 */
class TransportAuthTest {
    private lateinit var harness: CoreHarness
    private val token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Before
    fun setUp() {
        harness = CoreHarness()
    }

    @After
    fun tearDown() {
        harness.core.stop()
    }

    private fun authenticator(
        trust: ClientTrustStore = InMemoryClientTrustStore(),
        transport: TransportKind = TransportKind.BLUETOOTH,
        identity: String? = "AA:BB:CC:DD:EE:FF",
    ) = RemoteAuthenticator(
        trust = trust,
        accessToken = token,
        transport = transport,
        transportIdentity = identity,
        clockNs = { harness.nowNs() },
    )

    private fun tokenHello(name: String = "Laptop", enrol: Boolean): Json.Obj = Json.obj(
        "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
        "client_name" to Json.str(name),
        "formats" to Json.arr(listOf(Json.str("midi1_bytes"), Json.str("ump"))),
        "auth" to Json.obj(
            "method" to Json.str("token"),
            "token" to Json.str(token),
            "enrol" to Json.bool(enrol),
        ),
    )

    private fun credentialHello(clientId: String, key: String): Json.Obj = Json.obj(
        "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
        "client_name" to Json.str("Laptop"),
        "formats" to Json.arr(listOf(Json.str("midi1_bytes"), Json.str("ump"))),
        "auth" to Json.obj(
            "method" to Json.str("client_key"),
            "client_id" to Json.str(clientId),
            "client_key" to Json.str(key),
        ),
    )

    @Test
    fun missing_credentials_are_rejected_before_anything_else() {
        val auth = authenticator()
        val error = auth.authorizeOrError(
            Json.obj(
                "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
                "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
            ),
        )
        assertNotNull(error)
        assertEquals(ErrorCode.UNAUTHORIZED, error!!.code)
        assertEquals("MISSING_CREDENTIALS", error.details["reason"]?.asString("reason"))
    }

    @Test
    fun a_wrong_token_does_not_authorise_and_issues_nothing() {
        val trust = InMemoryClientTrustStore()
        val auth = authenticator(trust)
        val bad = tokenHello(enrol = true).let { body ->
            val fields = LinkedHashMap(body.fields)
            fields["auth"] = Json.obj(
                "method" to Json.str("token"),
                "token" to Json.str("wrong"),
                "enrol" to Json.bool(true),
            )
            Json.Obj(fields)
        }
        val error = auth.authorizeOrError(bad)
        assertEquals(ErrorCode.UNAUTHORIZED, error!!.code)
        assertEquals("BAD_TOKEN", error.details["reason"]?.asString("reason"))
        assertNull(auth.issuedCredentialJson())
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun enrolling_with_the_token_issues_a_credential_once() {
        val trust = InMemoryClientTrustStore()
        val auth = authenticator(trust)
        assertNull(auth.authorizeOrError(tokenHello(enrol = true)))
        val credential = auth.issuedCredentialJson()
        assertNotNull("enrolment must return a credential", credential)
        val clientId = credential!!.requiredString("client_id")
        val key = credential.requiredString("client_key")
        assertEquals(clientId, auth.grantedClientId())

        val stored = trust.find(clientId)
        assertNotNull(stored)
        assertEquals("Laptop", stored!!.name)
        assertFalse("the key itself must never be stored", stored.keyHash == key)
        assertEquals(RemoteAuthenticator.sha256Base64(key), stored.keyHash)
        assertEquals(listOf("bluetooth"), stored.transports)
        assertEquals(listOf("AA:BB:CC:DD:EE:FF"), stored.identities)

        // A second session presenting the credential needs no token.
        val second = authenticator(trust)
        assertNull(second.authorizeOrError(credentialHello(clientId, key)))
        assertEquals(clientId, second.grantedClientId())
        assertNull("a credential is issued once", second.issuedCredentialJson())
    }

    @Test
    fun a_bad_or_unknown_credential_is_rejected() {
        val trust = InMemoryClientTrustStore()
        val auth = authenticator(trust)
        auth.authorizeOrError(tokenHello(enrol = true))
        val credential = auth.issuedCredentialJson()!!

        val wrongKey = authenticator(trust)
        val badKey = wrongKey.authorizeOrError(
            credentialHello(credential.requiredString("client_id"), "not-the-key"),
        )
        assertEquals("BAD_CLIENT_KEY", badKey!!.details["reason"]?.asString("reason"))

        val unknown = authenticator(trust).authorizeOrError(credentialHello("client-unknown", "x"))
        assertEquals("UNKNOWN_CLIENT", unknown!!.details["reason"]?.asString("reason"))

        assertNull(wrongKey.grantedClientId())
        assertNull(wrongKey.issuedCredentialJson())
    }

    @Test
    fun the_legacy_token_field_still_authorises_without_enrolling() {
        val trust = InMemoryClientTrustStore()
        val auth = authenticator(trust)
        val legacy = Json.obj(
            "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
            "client_name" to Json.str("Old client"),
            "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
            "token" to Json.str(token),
        )
        assertNull(auth.authorizeOrError(legacy))
        assertNotNull(auth.grantedClientId())
        assertNull(auth.issuedCredentialJson())
        assertTrue(trust.all().isEmpty())
    }

    @Test
    fun auth_and_token_together_are_rejected() {
        val body = Json.obj(
            "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
            "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
            "token" to Json.str(token),
            "auth" to Json.obj("method" to Json.str("token"), "token" to Json.str(token)),
        )
        val error = authenticator().authorizeOrError(body)
        assertEquals("MISSING_CREDENTIALS", error!!.details["reason"]?.asString("reason"))
    }

    @Test
    fun the_welcome_reports_the_transport_and_the_credential_once() {
        val trust = InMemoryClientTrustStore()
        val auth = authenticator(trust, TransportKind.USB, "TRAMP TRAMP MIDI Proxy 1234")
        val client = harness.client(
            name = "usb client",
            authorizeHello = auth::authorize,
            transport = TransportKind.USB,
            transportIdentity = "TRAMP TRAMP MIDI Proxy 1234",
            welcomeExtra = {
                val credential = auth.issuedCredentialJson()
                if (credential == null) Json.obj() else Json.obj("client_credential" to credential)
            },
            grantedClientId = auth::grantedClientId,
        )
        val welcome = TestClient.okBody(client.request("hello", tokenHello(enrol = true)))
        val transport = welcome.required("transport").asObj("transport")
        assertEquals("usb", transport.requiredString("kind"))
        assertEquals(true, transport.required("secure").asBool("secure"))
        assertEquals("TRAMP TRAMP MIDI Proxy 1234", transport.requiredString("identity"))
        assertNotNull(welcome.opt("client_credential"))
        assertTrue(welcome.required("capabilities").asObj("capabilities").has("transports"))
    }

    @Test
    fun revoking_a_client_closes_only_its_sessions() {
        val trust = InMemoryClientTrustStore()
        val first = authenticator(trust)
        val firstClient = harness.client(
            name = "first",
            grantedClientId = first::grantedClientId,
            authorizeHello = first::authorize,
        )
        TestClient.okBody(firstClient.request("hello", tokenHello("first", enrol = true)))
        val clientId = first.issuedCredentialJson()!!.requiredString("client_id")

        val other = harness.client("second")
        TestClient.okBody(other.hello())

        trust.remove(clientId)
        assertEquals(1, harness.core.revokeClient(clientId))
        assertTrue(firstClient.closed)
        assertFalse("other sessions are untouched", other.closed)
        assertNull(trust.find(clientId))
    }

    @Test
    fun transports_share_the_registry_and_the_native_ports() {
        val bluetooth = harness.client("bt", transport = TransportKind.BLUETOOTH)
        TestClient.okBody(bluetooth.hello())
        val network = harness.client("wifi", transport = TransportKind.NETWORK)
        TestClient.okBody(network.hello())
        val usb = harness.client("usb", transport = TransportKind.USB)
        TestClient.okBody(usb.hello())

        // A writer connected over one transport claims the shared native port.
        val btHandle = bluetooth.openHandle("sim:synth-a")
        bluetooth.acquire(btHandle, listOf("in0"))
        assertTrue(harness.backend.openInputPortIds().contains("sim:synth-a/in0"))

        // The registry is shared: another transport sees the port as held by TRAMP.
        val seenByNetwork = network.device("sim:synth-a")
        val inputPort = seenByNetwork.requiredArray("ports")
            .map { it.asObj("port") }
            .first { it.requiredString("id") == "in0" }
        assertEquals("tramp", inputPort.requiredString("occupancy"))

        // Shared readers on one port fan out to readers on different transports.
        val networkRead = network.acquire(network.openHandle("sim:synth-a"), listOf("out0"))
        val usbRead = usb.acquire(usb.openHandle("sim:synth-a"), listOf("out0"))
        assertTrue(networkRead.isNotEmpty() && usbRead.isNotEmpty())
    }

    @Test
    fun external_ownership_is_reported_to_every_transport() {
        val bluetooth = harness.client("bt", transport = TransportKind.BLUETOOTH)
        TestClient.okBody(bluetooth.hello())
        val network = harness.client("wifi", transport = TransportKind.NETWORK)
        TestClient.okBody(network.hello())
        val usb = harness.client("usb", transport = TransportKind.USB)
        TestClient.okBody(usb.hello())

        // A non-TRAMP application owns the native writing port.
        harness.backend.setExternalInputOwner("sim:synth-a", "in0", true)
        for (competitor in listOf(bluetooth, network, usb)) {
            val handle = competitor.openHandle("sim:synth-a")
            val response = competitor.tryRequest(
                "lease.acquire",
                Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("in0")))),
            )!!
            TestClient.expectError("DEVICE_BUSY", response)
            assertEquals("in0", TestClient.errorDetails(response)!!.requiredString("port_id"))
        }
        assertTrue("no transport may steal the port", harness.backend.openInputPortIds().isEmpty())
    }
}
