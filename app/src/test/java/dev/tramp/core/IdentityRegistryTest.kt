package dev.tramp.core

import dev.tramp.backend.BackendDevice
import dev.tramp.backend.BackendIdentity
import dev.tramp.backend.BackendPort
import dev.tramp.backend.HardwareIdentity
import dev.tramp.protocol.Availability
import dev.tramp.protocol.Format
import dev.tramp.protocol.IdentityScope
import dev.tramp.protocol.IdentityStability
import dev.tramp.protocol.Json
import dev.tramp.protocol.MetadataState
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.NativeConnection
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asBool
import dev.tramp.protocol.asObj
import dev.tramp.protocol.optionalString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic tests for persistent identity, endpoint reconciliation and resolution.
 *
 * Everything runs against the simulated backend with a manual clock, so these tests prove the
 * registry contract and never claim physical hardware behaviour.
 */
class IdentityRegistryTest {
    private val p45Identity = HardwareIdentity.usb(
        vendorId = 0x0499,
        productId = 0x160F,
        serial = null,
        manufacturer = "Yamaha Corporation",
        model = "Digital Piano",
    )

    private val tbIdentity = HardwareIdentity.usb(
        vendorId = 0x1234,
        productId = 0x0001,
        serial = null,
        manufacturer = "Example",
        model = "Controller",
    )

    private val organIdentity = HardwareIdentity.usb(
        vendorId = 0x1234,
        productId = 0x0002,
        serial = null,
        manufacturer = "Example",
        model = "Organ",
    )

    @Test
    fun seriallessModelIdentitySurvivesNativeIdChange() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }

        harness.backend.addDevice(device("native-17", p45Identity))
        assertEquals(1, client.listDevices().size)
        assertEquals("usb:0499:160f", identityOf(client.listDevices().single()))

        harness.backend.removeDevice("native-17")
        harness.backend.addDevice(device("native-18", p45Identity))

        val identities = identities(client)
        assertEquals(1, identities.size)
        val record = identities.single()
        assertEquals("usb:0499:160f", record.requiredString("key"))
        assertEquals("model", record.requiredString("scope"))
        assertEquals(listOf("native-18"), record.requiredArray("endpoint_ids").map { (it as Json.Str).value })
        assertEquals(1L, record.required("available_endpoints").let { (it as Json.Num).value })
    }

    @Test
    fun serialBearingIdentitySurvivesNativeIdChange() {
        val serialIdentity = HardwareIdentity.usb(0x0499, 0x160F, "P45-0001", "Yamaha Corporation", "Digital Piano")
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }

        harness.backend.addDevice(device("native-1", serialIdentity))
        harness.backend.removeDevice("native-1")
        harness.backend.addDevice(device("native-2", serialIdentity))

        val record = identities(client).single()
        assertEquals(serialIdentity.key, record.requiredString("key"))
        assertEquals("serial", record.requiredString("scope"))
        assertEquals(listOf("native-2"), record.requiredArray("endpoint_ids").map { (it as Json.Str).value })
        assertFalse("the raw serial must not travel on the wire", record.requiredString("key").contains("P45-0001"))
    }

    @Test
    fun p45ResolvesByVendorProduct() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("usb:0499:160f#17:bytes", p45Identity))

        val resolution = resolve(client, "usb:0499:160f")
        assertEquals("resolved", resolution.requiredString("state"))
        val endpoint = resolution.required("endpoint").asObj("endpoint")
        assertEquals("usb:0499:160f#17:bytes", endpoint.requiredString("id"))
        assertEquals("usb:0499:160f", identityOf(endpoint))
        assertEquals(1, resolution.requiredArray("endpoints").size)
    }

    @Test
    fun twoIdenticalSeriallessInstrumentsStayIndependentlyAddressable() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-a", p45Identity))
        harness.backend.addDevice(device("native-b", p45Identity))

        val resolution = resolve(client, "usb:0499:160f")
        assertEquals("ambiguous", resolution.requiredString("state"))
        assertEquals(Json.Null, resolution.fields["endpoint"])
        val endpointIds = resolution.requiredArray("endpoints").map { it.asObj("endpoint").requiredString("id") }
        assertEquals(listOf("native-a", "native-b"), endpointIds)

        val refused = client.request(
            "handle.open",
            Json.obj("identity_key" to Json.str("usb:0499:160f")),
        )
        assertEquals("DEVICE_AMBIGUOUS", TestClient.errorCode(refused))

        val handleA = client.openHandle("native-a")
        val handleB = client.openHandle("native-b")
        client.acquire(handleA, listOf("in0"))
        client.acquire(handleB, listOf("in0"))
        client.write(handleA, "in0", "midi1_bytes", bytesHex = "903c40")
        client.write(handleB, "in0", "midi1_bytes", bytesHex = "903c41")
        assertEquals(1, harness.backend.sentTransactions("native-a", "in0").size)
        assertEquals(1, harness.backend.sentTransactions("native-b", "in0").size)
        assertNotEquals(handleA, handleB)
    }

    @Test
    fun anOpenHandleNeverRetargetsToAnotherPhysicalDevice() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-1", p45Identity))
        val handle = client.openHandle("native-1")
        client.acquire(handle, listOf("out0"))
        val stream = client.startRead(handle, "out0").requiredString("stream_id")
        assertFalse(stream.isEmpty())

        harness.backend.removeDevice("native-1")
        harness.backend.addDevice(device("native-2", p45Identity))

        val status = client.request("handle.status", Json.obj("handle_id" to Json.str(handle)))
        assertEquals("UNKNOWN_DEVICE", TestClient.errorCode(status))
        assertEquals(0, harness.backend.sentTransactions("native-2").size)
        assertEquals(emptySet<String>(), harness.backend.openInputPortIds())
    }

    @Test
    fun duplicateAdvertisedSerialsReportCollisionAndAmbiguity() {
        val serialIdentity = HardwareIdentity.usb(0x0499, 0x160F, "SAME-SERIAL", "Yamaha", "Digital Piano")
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-1", serialIdentity))
        harness.backend.addDevice(device("native-2", serialIdentity))

        val record = identities(client).single()
        assertTrue("a duplicate unique serial must be reported", record.required("collision").let { (it as Json.Bool).value })
        assertEquals("ambiguous", resolve(client, serialIdentity.key).requiredString("state"))
    }

    @Test
    fun byteStreamAndUmpEndpointsOfOneIdentityStayDistinct() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-bytes", p45Identity, format = Format.MIDI1_BYTES))
        harness.backend.addDevice(device("native-ump", p45Identity, format = Format.UMP))

        assertEquals(
            "native-bytes",
            resolve(client, p45Identity.key, format = "midi1_bytes")
                .required("endpoint").asObj("endpoint").requiredString("id"),
        )
        assertEquals(
            "native-ump",
            resolve(client, p45Identity.key, format = "ump")
                .required("endpoint").asObj("endpoint").requiredString("id"),
        )
        assertEquals("ambiguous", resolve(client, p45Identity.key).requiredString("state"))
    }

    @Test
    fun registrySurvivesRecreationAndRestoresUnavailableState() {
        val persistence = MemoryIdentityPersistence()
        val first = CoreHarness(topology = emptyList(), identityPersistence = persistence)
        val firstClient = first.client().also { it.hello() }
        first.backend.addDevice(device("native-17", p45Identity))
        firstClient.openHandle("native-17")
        first.stop()

        val stored = persistence.load()
        assertEquals(1, stored.size)
        assertTrue("opening a handle remembers the identity", stored.single().remembered)

        val second = CoreHarness(topology = emptyList(), identityPersistence = persistence)
        val secondClient = second.client().also { it.hello() }
        val record = identities(secondClient).single()
        assertEquals("usb:0499:160f", record.requiredString("key"))
        assertTrue(record.required("remembered").let { (it as Json.Bool).value })
        assertEquals(0, record.requiredArray("endpoint_ids").size)
        assertEquals(0L, record.required("available_endpoints").let { (it as Json.Num).value })

        val unavailable = resolve(secondClient, "usb:0499:160f")
        assertEquals("unavailable", unavailable.requiredString("state"))
        assertEquals(Json.Null, unavailable.fields["endpoint"])
        assertEquals(0, secondClient.listDevices().size)
    }

    @Test
    fun reconnectionDoesNotRestoreOldLeasesOrStreams() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-17", p45Identity))
        val handle = client.openHandle("native-17")
        client.acquire(handle, listOf("in0", "out0"))
        client.startRead(handle, "out0")
        harness.backend.removeDevice("native-17")
        harness.backend.addDevice(device("native-18", p45Identity))

        val device = client.listDevices().single()
        assertEquals(0, device.requiredArray("ports").sumOf {
            it.asObj("port").required("tramp_leases").let { leases -> (leases as Json.Num).value }
        })
        assertTrue(harness.backend.openDeviceIds().isEmpty())
        assertTrue(harness.backend.openInputPortIds().isEmpty())
        assertTrue(harness.backend.openOutputPortIds().isEmpty())
        assertEquals("resolved", resolve(client, p45Identity.key).requiredString("state"))
    }

    @Test
    fun obsoleteUnavailableEndpointsAreRemovedNotAccumulated() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }

        for (generation in 1..4) {
            harness.backend.addDevice(device("native-$generation", p45Identity))
            harness.backend.removeDevice("native-$generation")
        }
        harness.backend.addDevice(device("native-5", p45Identity))

        val devices = client.listDevices()
        assertEquals("only the current endpoint is listed", listOf("native-5"), devices.map { it.requiredString("id") })
        assertEquals(1, identities(client).size)
        // Each replacement is a real registry removal, not another indistinguishable piano.
        assertTrue(client.events("device.removed").isNotEmpty())
    }

    @Test
    fun retentionRemovesAnEndpointThatNeverReturns() {
        val harness = CoreHarness(topology = emptyList(), deviceRetentionMs = 1000)
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-1", p45Identity))
        harness.backend.removeDevice("native-1")
        assertEquals("unavailable", client.listDevices().single().requiredString("availability"))

        harness.advance(600)
        assertEquals(1, client.listDevices().size)
        harness.advance(600)
        assertEquals(0, client.listDevices().size)
        assertEquals("device.removed", client.events("device.removed").single().requiredString("event"))
        assertEquals(
            "the remembered identity is kept",
            1,
            identities(client).size,
        )
    }

    @Test
    fun endpointScopedIdentityIsPrunedWithItsEndpoint() {
        val harness = CoreHarness(topology = emptyList(), deviceRetentionMs = 1000)
        val client = harness.client().also { it.hello() }
        val unstable = HardwareIdentity.endpoint("android-midi-17")
        harness.backend.addDevice(device("native-1", unstable))
        assertEquals("endpoint", identities(client).single().requiredString("scope"))

        harness.backend.removeDevice("native-1")
        // The unavailable endpoint record still carries its connection-scoped identity.
        assertEquals("endpoint", identities(client).single().requiredString("scope"))

        harness.advance(1100)
        assertEquals(0, identities(client).size)
        assertEquals(1, client.events("identity.removed").size)
        harness.stop()
        assertEquals("unstable identities are never persisted", 0, harness.identityPersistence.load().size)
    }

    @Test
    fun forgettingARememberedDeviceRemovesIt() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-1", p45Identity))
        client.openHandle("native-1")
        harness.backend.removeDevice("native-1")
        assertTrue(identities(client).single().required("remembered").let { (it as Json.Bool).value })

        client.request("devices.forget", Json.obj("identity_key" to Json.str(p45Identity.key)))
        assertEquals(0, identities(client).size)
        assertEquals(1, client.events("identity.removed").size)
        assertEquals(0, client.listDevices().size)
        assertEquals(
            "UNKNOWN_DEVICE",
            TestClient.errorCode(client.request("devices.resolve", Json.obj("identity_key" to Json.str(p45Identity.key)))),
        )
    }

    @Test
    fun registryGrowthIsBounded() {
        val harness = CoreHarness(topology = emptyList(), limits = dev.tramp.protocol.Limits(maxKnownIdentities = 2))
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-1", p45Identity))
        harness.advance(10)
        harness.backend.addDevice(device("native-2", tbIdentity))
        harness.advance(10)
        harness.backend.addDevice(device("native-3", organIdentity))

        assertEquals(2, identities(client).size)
        val keys = identities(client).map { it.requiredString("key") }
        assertFalse("least recently seen observation is pruned", keys.contains("usb:0499:160f"))
    }

    @Test
    fun resolutionAndIdentityListingAcquireNothing() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device("native-1", p45Identity))
        harness.backend.clearSent()

        identities(client)
        resolve(client, p45Identity.key, format = "midi1_bytes", requireInput = true, requireOutput = true)

        assertTrue(harness.backend.openDeviceIds().isEmpty())
        assertTrue(harness.backend.openInputPortIds().isEmpty())
        assertTrue(harness.backend.openOutputPortIds().isEmpty())
        assertEquals(0, harness.backend.sentTransactions().size)
    }

    private fun device(
        id: String,
        identity: BackendIdentity,
        format: Format = Format.MIDI1_BYTES,
    ): BackendDevice = BackendDevice(
        id = id,
        name = identity.model ?: "Test endpoint",
        transport = "usb",
        identityStability = if (identity.stable) IdentityStability.PERSISTENT else IdentityStability.EPHEMERAL,
        format = format,
        defaultProtocol = MidiProtocol.MIDI1,
        nativeProtocolCode = null,
        metadataState = MetadataState.COMPLETE,
        nativeConnection = NativeConnection.UNKNOWN,
        availability = Availability.AVAILABLE,
        ports = listOf(
            BackendPort("in0", PortDirection.INPUT, 0, "in"),
            BackendPort("out0", PortDirection.OUTPUT, 0, "out"),
        ),
        identity = identity,
    )

    private fun identities(client: TestClient): List<Json.Obj> =
        TestClient.okBody(client.request("devices.identities"))
            .requiredArray("identities").map { it.asObj("identity") }

    private fun identityOf(device: Json.Obj): String =
        device.required("identity").asObj("identity").requiredString("key")

    private fun resolve(
        client: TestClient,
        identityKey: String,
        format: String? = null,
        requireInput: Boolean = false,
        requireOutput: Boolean = false,
    ): Json.Obj {
        val body = linkedMapOf<String, Json>("identity_key" to Json.str(identityKey))
        if (format != null) body["format"] = Json.str(format)
        if (requireInput) body["require_input"] = Json.bool(true)
        if (requireOutput) body["require_output"] = Json.bool(true)
        return TestClient.okBody(client.request("devices.resolve", Json.obj(body)))
    }
}
