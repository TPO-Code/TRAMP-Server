package dev.tramp.core

import dev.tramp.backend.BackendDevice
import dev.tramp.backend.BackendPort
import dev.tramp.backend.HardwareIdentity
import dev.tramp.protocol.Availability
import dev.tramp.protocol.Format
import dev.tramp.protocol.IdentityStability
import dev.tramp.protocol.Json
import dev.tramp.protocol.MetadataState
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.NativeConnection
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.asObj
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Core-level reconnection regression tests for a Bluetooth LE MIDI endpoint driven by the
 * deterministic simulated backend. Bluetooth registration ownership itself is tested separately
 * in [dev.tramp.backend.BluetoothMidiRegistrationTest].
 */
class BluetoothMidiReconnectTest {
    private val identity = HardwareIdentity.bluetooth(
        address = "AA:BB:CC:DD:EE:01",
        bonded = true,
        name = "WIDI Uhost",
    )

    private fun device(): BackendDevice = BackendDevice(
        id = identity.key,
        name = "WIDI Uhost",
        transport = "bluetooth_le",
        identityStability = IdentityStability.PERSISTENT,
        format = Format.MIDI1_BYTES,
        defaultProtocol = MidiProtocol.MIDI1,
        nativeProtocolCode = null,
        metadataState = MetadataState.COMPLETE,
        nativeConnection = NativeConnection.CONNECTED,
        availability = Availability.AVAILABLE,
        simulated = true,
        ports = listOf(
            BackendPort("in0", PortDirection.INPUT, 0, "WIDI in"),
            BackendPort("out0", PortDirection.OUTPUT, 0, "WIDI out"),
        ),
        identity = identity,
    )

    @Test
    fun bluetoothDisconnectAndReconnectRestoreIdentityWithoutStaleResources() {
        val harness = CoreHarness(topology = emptyList())
        val client = harness.client().also { it.hello() }
        harness.backend.addDevice(device())

        val listed = client.listDevices().single()
        assertEquals(identity.key, listed.requiredString("id"))
        assertEquals("bluetooth_le", listed.requiredString("transport"))
        assertEquals(identity.key, listed.required("identity").asObj("identity").requiredString("key"))

        val handle = client.openHandle(identity.key)
        client.acquire(handle, listOf("in0", "out0"))
        val streamId = client.startRead(handle, "out0").requiredString("stream_id")
        assertTrue(streamId.isNotEmpty())
        assertEquals(1, harness.backend.openDeviceIds().size)

        val remembered = harness.identityPersistence.load().single()
        assertEquals(identity.key, remembered.key)
        assertTrue(remembered.remembered)

        harness.backend.removeDevice(identity.key)
        val unavailable = client.device(identity.key)
        assertEquals("unavailable", unavailable.requiredString("availability"))
        assertEquals("disconnected", unavailable.requiredString("native_connection"))
        assertTrue("live leases are invalidated on disconnect", client.events("lease.ended").isNotEmpty())
        assertTrue("live read streams end on disconnect", client.events("stream.ended").isNotEmpty())
        assertTrue(harness.backend.openDeviceIds().isEmpty())
        assertTrue(harness.backend.openInputPortIds().isEmpty())
        assertTrue(harness.backend.openOutputPortIds().isEmpty())

        harness.backend.addDevice(device())
        val available = client.device(identity.key)
        assertEquals("available", available.requiredString("availability"))
        assertEquals(identity.key, available.required("identity").asObj("identity").requiredString("key"))
        assertEquals("one endpoint after reconnection", 1, client.listDevices().size)
        assertEquals(
            "previous leases are not restored",
            0,
            available.requiredArray("ports").sumOf { port ->
                val portObject = port.asObj("port")
                val leases = portObject.required("tramp_leases")
                (leases as Json.Num).value
            },
        )
        assertTrue("no native port is reopened by discovery", harness.backend.openInputPortIds().isEmpty())
        assertTrue("no native port is reopened by discovery", harness.backend.openOutputPortIds().isEmpty())
        assertTrue("no native device is reopened by discovery", harness.backend.openDeviceIds().isEmpty())
        assertTrue("no stale MIDI data is replayed", client.events("midi.data").isEmpty())

        val record = identities(client).single()
        assertEquals(identity.key, record.requiredString("key"))
        assertEquals(listOf(identity.key), record.requiredArray("endpoint_ids").map { (it as Json.Str).value })
        assertEquals(1L, (record.required("available_endpoints") as Json.Num).value)
        assertTrue((record.required("remembered") as Json.Bool).value)

        val availabilityEvents = client.events("device.changed").mapNotNull { event ->
            val deviceObject = TestClient.eventBody(event).required("device").asObj("device")
            deviceObject.fields["availability"]?.let { (it as? Json.Str)?.value }
        }
        assertTrue("clients were notified of the unavailable state", availabilityEvents.contains("unavailable"))
        assertTrue("clients were notified of the restored available state", availabilityEvents.contains("available"))
    }

    @Test
    fun closingTheClientLeavesTheRegisteredBluetoothEndpointAvailable() {
        val harness = CoreHarness(topology = emptyList())
        val first = harness.client("first").also { it.hello() }
        harness.backend.addDevice(device())
        val handle = first.openHandle(identity.key)
        first.acquire(handle, listOf("in0", "out0"))

        first.closeConnection("application closed")
        assertTrue("client cleanup releases native client resources", harness.backend.openDeviceIds().isEmpty())
        assertTrue(harness.backend.openInputPortIds().isEmpty())
        assertTrue(harness.backend.openOutputPortIds().isEmpty())

        val second = harness.client("second").also { it.hello() }
        val device = second.listDevices().single()
        assertEquals(identity.key, device.requiredString("id"))
        assertEquals("available", device.requiredString("availability"))
        assertEquals(identity.key, device.required("identity").asObj("identity").requiredString("key"))
        val resolution = TestClient.okBody(
            second.request("devices.resolve", Json.obj("identity_key" to Json.str(identity.key))),
        )
        assertEquals("resolved", resolution.requiredString("state"))
    }

    @Test
    fun bluetoothIdentityIsRestoredFromPersistenceAcrossServerRestart() {
        val persistence = MemoryIdentityPersistence()
        val first = CoreHarness(topology = emptyList(), identityPersistence = persistence)
        val firstClient = first.client().also { it.hello() }
        first.backend.addDevice(device())
        firstClient.openHandle(identity.key)
        first.stop()

        val second = CoreHarness(topology = emptyList(), identityPersistence = persistence)
        val secondClient = second.client().also { it.hello() }
        val stored = identities(secondClient).single()
        assertEquals(identity.key, stored.requiredString("key"))
        assertTrue((stored.required("remembered") as Json.Bool).value)
        assertEquals(0L, (stored.required("available_endpoints") as Json.Num).value)
        assertTrue(secondClient.listDevices().isEmpty())

        second.backend.addDevice(device())
        val restored = secondClient.listDevices().single()
        assertEquals(identity.key, restored.requiredString("id"))
        assertEquals(identity.key, restored.required("identity").asObj("identity").requiredString("key"))
        assertEquals(1, identities(secondClient).size)
    }

    private fun identities(client: TestClient): List<Json.Obj> =
        TestClient.okBody(client.request("devices.identities")).requiredArray("identities").map { it.asObj("identity") }
}
