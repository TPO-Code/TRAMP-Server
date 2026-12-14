package dev.tramp.core

import dev.tramp.backend.BackendDevice
import dev.tramp.backend.SimulatedBackend
import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Format
import dev.tramp.protocol.Json
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.MetadataState
import dev.tramp.protocol.Payload
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.Wire
import dev.tramp.protocol.WireError
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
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
 * Behavioural tests of the transport-independent server core against the simulated backend:
 * discovery, logical handles, leases, resource ownership, routing, serialisation, scheduling,
 * expiry, failure handling and cleanup. No Android API and no MIDI hardware is involved.
 */
class ServerCoreTest {
    private lateinit var harness: CoreHarness

    private val synth = "sim:synth-a"
    private val ump = "sim:ump-b"
    private val partial = "sim:ble-c"

    @Before
    fun setUp() {
        harness = CoreHarness()
    }

    @After
    fun tearDown() {
        harness.core.stop()
    }

    private fun client(name: String = "client"): TestClient {
        val client = harness.client(name)
        TestClient.expectOk(client.hello())
        return client
    }

    private fun bodyOf(response: Json.Obj): Json.Obj = response.required("body").asObj("body")

    private fun eventBody(event: Json.Obj): Json.Obj = event.required("body").asObj("body")

    // ---------------------------------------------------------------------------------------
    // Discovery and metadata
    // ---------------------------------------------------------------------------------------

    @Test
    fun discoveryAndHandleCreationNeverOpenHardware() {
        val c = client()
        val devices = c.listDevices()
        assertEquals(3, devices.size)
        assertTrue(devices.any { it.requiredString("id") == synth })
        assertTrue(devices.all { it.required("simulated").let { s -> s is Json.Bool && s.value } })
        assertTrue("discovery must not open devices", harness.backend.openDeviceIds().isEmpty())

        val handle = c.openHandle(synth)
        assertTrue("handle creation must not open devices", harness.backend.openDeviceIds().isEmpty())
        val status = TestClient.okBody(c.request("handle.status", Json.obj("handle_id" to Json.str(handle))))
        assertEquals(2, status.required("device").asObj("device").requiredArray("ports").size)
        assertTrue(status.requiredArray("leases").isEmpty())
        assertTrue(harness.backend.openInputPortIds().isEmpty())
        assertTrue(harness.backend.openOutputPortIds().isEmpty())
    }

    @Test
    fun metadataIsReportedHonestly() {
        val c = client()
        val byteDevice = c.device(synth)
        assertEquals("midi1_bytes", byteDevice.requiredString("format"))
        assertEquals("midi1", byteDevice.requiredString("default_protocol"))
        assertEquals("persistent", byteDevice.requiredString("identity_stability"))
        val ports = byteDevice.requiredArray("ports").map { it.asObj("port") }
        assertEquals(listOf("input", "output"), ports.map { it.requiredString("direction") })
        assertEquals("free", ports.first().requiredString("occupancy"))

        val umpDevice = c.device(ump)
        assertEquals("ump", umpDevice.requiredString("format"))
        assertEquals("midi2", umpDevice.requiredString("default_protocol"))

        val unknown = c.device(partial)
        assertEquals("unknown", unknown.requiredString("format"))
        assertEquals("unknown", unknown.requiredString("default_protocol"))
        assertEquals("partial", unknown.requiredString("metadata_state"))
        assertTrue(unknown.fields["ports"] is Json.Null)
        assertTrue(unknown.fields["name"] is Json.Null)
    }

    @Test
    fun probeResolvesUnknownMetadataAndDoesNotKeepHardware() {
        val c = client()
        val handle = c.openHandle(partial)
        TestClient.expectError(
            "METADATA_UNKNOWN",
            c.tryRequest(
                "lease.acquire",
                Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("in0")))),
            )!!,
        )
        harness.backend.setResolveOnOpen(partial) { device ->
            device.copy(
                name = "Simulated BLE synth",
                format = Format.MIDI1_BYTES,
                defaultProtocol = MidiProtocol.MIDI1,
                metadataState = MetadataState.COMPLETE,
                ports = listOf(
                    dev.tramp.backend.BackendPort("in0", PortDirection.INPUT, 0, "in"),
                    dev.tramp.backend.BackendPort("out0", PortDirection.OUTPUT, 0, "out"),
                ),
            )
        }
        val probe = TestClient.okBody(c.request("handle.probe", Json.obj("handle_id" to Json.str(handle))))
        val device = probe.required("device").asObj("device")
        assertEquals("midi1_bytes", device.requiredString("format"))
        assertEquals(2, device.requiredArray("ports").size)
        assertTrue("a probe must not keep the device open", harness.backend.openDeviceIds().isEmpty())

        val leases = c.acquire(handle, listOf("in0"))
        assertEquals(1, leases.size)
        assertEquals("input", leases.first().requiredString("direction"))
    }

    @Test
    fun scansReportCompletion() {
        val c = client()
        val response = TestClient.okBody(c.request("devices.scan", Json.obj("duration_ms" to Json.num(500))))
        val scanId = response.requiredString("scan_id")
        val finished = c.lastEvent("scan.finished")
        assertNotNull(finished)
        assertEquals(scanId, eventBody(finished!!).requiredString("scan_id"))
        assertTrue(eventBody(finished).required("ok").let { it is Json.Bool && it.value })
    }

    // ---------------------------------------------------------------------------------------
    // Leases and resource ownership
    // ---------------------------------------------------------------------------------------

    @Test
    fun multipleDevicesAndPortsCanBeLeasedAtOnce() {
        val c = client()
        val h1 = c.openHandle(synth)
        val h2 = c.openHandle(ump)
        c.acquire(h1, listOf("in0", "out0"))
        c.acquire(h2, listOf("in0", "in1", "out0"))
        assertEquals(
            setOf("$synth/in0", "$ump/in0", "$ump/in1"),
            harness.backend.openInputPortIds(),
        )
        assertEquals(setOf("$synth/out0", "$ump/out0"), harness.backend.openOutputPortIds())
    }

    @Test
    fun twoWritersShareExactlyOneNativeInputPort() {
        val a = client("a")
        val b = client("b")
        val ha = a.openHandle(synth)
        val hb = b.openHandle(synth)
        a.acquire(ha, listOf("in0"))
        b.acquire(hb, listOf("in0"))
        assertEquals(1, harness.backend.openInputPortIds().size)

        TestClient.expectOk(a.write(ha, "in0", "midi1_bytes", bytesHex = "903c64"))
        TestClient.expectOk(b.write(hb, "in0", "midi1_bytes", bytesHex = "804040"))
        val sent = harness.backend.sentTransactions()
        assertEquals(2, sent.size)
        assertEquals(
            listOf("903c64", "804040"),
            sent.map { TestClient.hex((it.payload as Payload.Bytes).bytes) },
        )
    }

    @Test
    fun finalWriterReleasesTheNativeInputWhileReadersRemain() {
        val a = client("a")
        val b = client("b")
        val ha = a.openHandle(synth)
        val hb = b.openHandle(synth)
        a.acquire(ha, listOf("in0", "out0"))
        val stream = a.startRead(ha, "out0").requiredString("stream_id")
        b.acquire(hb, listOf("in0"))

        TestClient.expectOk(b.release(hb, listOf("in0")))
        assertTrue("the first writer still holds the port", harness.backend.openInputPortIds().contains("$synth/in0"))

        TestClient.expectOk(a.release(ha, listOf("in0")))
        assertTrue("the last write lease must release the native input", harness.backend.openInputPortIds().isEmpty())
        assertTrue("the reader still needs the native output", harness.backend.openOutputPortIds().contains("$synth/out0"))

        harness.backend.injectData(synth, "out0", TestClient.payload("903c64"), 42L)
        assertEquals(1, a.data().size)
        assertTrue("the listening stream must survive", a.events("stream.ended").isEmpty())

        TestClient.expectOk(a.stopRead(stream))
        assertTrue("the last reader releases the native output", harness.backend.openOutputPortIds().isEmpty())
        assertTrue("no port needs the device any more", harness.backend.openDeviceIds().isEmpty())
    }

    @Test
    fun externalWriterContentionIsReportedWithoutStealing() {
        val c = client()
        val handle = c.openHandle(synth)
        harness.backend.setExternalInputOwner(synth, "in0", true)
        val response = c.tryRequest(
            "lease.acquire",
            Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("in0")))),
        )!!
        TestClient.expectError("DEVICE_BUSY", response)
        assertEquals("in0", TestClient.errorDetails(response)!!.requiredString("port_id"))
        assertTrue(harness.backend.openInputPortIds().isEmpty())

        val device = c.device(synth)
        val inputPort = device.requiredArray("ports").map { it.asObj("port") }.first { it.requiredString("id") == "in0" }
        assertEquals("external", inputPort.requiredString("occupancy"))

        // Reading the same device remains possible while another application writes.
        c.acquire(handle, listOf("out0"))
        assertTrue(harness.backend.openOutputPortIds().contains("$synth/out0"))

        harness.backend.setExternalInputOwner(synth, "in0", false)
        TestClient.expectOk(c.request("lease.release", Json.obj("handle_id" to Json.str(handle))))
        c.acquire(handle, listOf("in0"))
        assertTrue(harness.backend.openInputPortIds().contains("$synth/in0"))
    }

    @Test
    fun acquisitionIsAtomicAndRollsBack() {
        val c = client()
        val handle = c.openHandle(ump)
        harness.backend.setPortOpenFailure(ump, "in1", ErrorCode.DEVICE_BUSY)
        val response = c.tryRequest(
            "lease.acquire",
            Json.obj(
                "handle_id" to Json.str(handle),
                "port_ids" to Json.arr(listOf(Json.str("in0"), Json.str("in1"))),
            ),
        )!!
        TestClient.expectError("DEVICE_BUSY", response)
        val status = TestClient.okBody(c.request("handle.status", Json.obj("handle_id" to Json.str(handle))))
        assertTrue("the acquisition must roll back entirely", status.requiredArray("leases").isEmpty())
        assertTrue("no native port may stay open", harness.backend.openInputPortIds().isEmpty())
        assertTrue("the native device is released again", harness.backend.openDeviceIds().isEmpty())
    }

    @Test
    fun idleWriteLeaseExpiresAndAccessIsReacquiredOnDemand() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        assertTrue(harness.backend.openInputPortIds().contains("$synth/in0"))

        harness.advance(2000)
        assertTrue("the lease is still idle but valid", harness.backend.openInputPortIds().contains("$synth/in0"))
        harness.advance(1500)
        assertTrue("the idle writer must release the native port", harness.backend.openInputPortIds().isEmpty())
        val ended = c.lastEvent("lease.ended")
        assertNotNull(ended)
        assertEquals("LEASE_EXPIRED", eventBody(ended!!).requiredString("reason"))

        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"))
        assertEquals(1, harness.backend.sentTransactions().size)
        assertTrue("the write reacquired the native port", harness.backend.openInputPortIds().contains("$synth/in0"))
    }

    @Test
    fun idleWriterReacquiresWhileReadLeaseKeepsTheNativeDeviceOpen() {
        val c = client()
        val handle = c.openHandle(synth)
        c.startRead(handle, "out0")
        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "b07a7f"))
        harness.advance(3500)
        assertTrue("the listener keeps the native device open", harness.backend.openDeviceIds().contains(synth))
        assertTrue(harness.backend.openOutputPortIds().contains("$synth/out0"))
        assertTrue("idle writing releases independently", harness.backend.openInputPortIds().isEmpty())
        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "b07a7f"))
        assertEquals(2, harness.backend.sentTransactions().size)
        assertTrue(harness.backend.openInputPortIds().contains("$synth/in0"))
    }

    @Test
    fun writeLeaseIsNotRenewedByHeartbeatOrStatus() {
        val c = client()
        val handle = c.openHandle(synth)
        val lease = c.acquire(handle, listOf("in0")).single()
        harness.advance(2000)
        val heartbeat = c.heartbeat(listOf(TestClient.leaseId(lease)))
        assertTrue(heartbeat.requiredArray("leases").isEmpty())
        c.request("handle.status", Json.obj("handle_id" to Json.str(handle)))
        harness.advance(1500)
        assertTrue(harness.backend.openInputPortIds().isEmpty())
    }

    @Test
    fun acceptedWriteRenewsTheWriteLease() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        harness.advance(2000)
        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"))
        harness.advance(2500)
        assertTrue("the port is still held after the write", harness.backend.openInputPortIds().contains("$synth/in0"))
        harness.advance(1000)
        assertTrue(harness.backend.openInputPortIds().isEmpty())
    }

    @Test
    fun closedHandlesAreTerminal() {
        val c = client()
        val handle = c.openHandle(synth)
        TestClient.expectOk(c.request("handle.close", Json.obj("handle_id" to Json.str(handle))))
        TestClient.expectError(
            "STALE_SESSION",
            c.tryRequest(
                "lease.acquire",
                Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("in0")))),
            )!!,
        )
        // Closing twice is harmless while the connection survives.
        TestClient.expectOk(c.request("handle.close", Json.obj("handle_id" to Json.str(handle))))
    }

    @Test
    fun clientDeathReleasesOnlyItsOwnResources() {
        val a = client("a")
        val b = client("b")
        val ha = a.openHandle(synth)
        val hb = b.openHandle(synth)
        a.acquire(ha, listOf("in0"))
        b.acquire(hb, listOf("in0"))
        a.closeConnection("client process died")
        assertTrue("the other writer keeps the port", harness.backend.openInputPortIds().contains("$synth/in0"))
        TestClient.expectOk(b.write(hb, "in0", "midi1_bytes", bytesHex = "903c64"))
        b.closeConnection("done")
        assertTrue(harness.backend.openInputPortIds().isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // Reading
    // ---------------------------------------------------------------------------------------

    @Test
    fun independentReadersReceiveIndependentCopies() {
        val a = client("a")
        val b = client("b")
        val ha = a.openHandle(synth)
        val hb = b.openHandle(synth)
        a.acquire(ha, listOf("out0"))
        b.acquire(hb, listOf("out0"))
        a.startRead(ha, "out0")
        b.startRead(hb, "out0")
        assertEquals(1, harness.backend.openOutputPortIds().size)

        harness.backend.injectData(synth, "out0", TestClient.payload("903c64"), 111L)
        harness.backend.injectData(synth, "out0", TestClient.payload("f8"), 222L)
        assertEquals(2, a.data().size)
        assertEquals(2, b.data().size)
        assertEquals("903c64", TestClient.hex(TestClient.dataBytes(a.data()[0])))
        assertEquals("903c64", TestClient.hex(TestClient.dataBytes(b.data()[0])))
        assertEquals(1L, TestClient.sequence(a.data()[0]))
        assertEquals(1L, TestClient.sequence(b.data()[0]))
        assertEquals(2L, TestClient.sequence(a.data()[1]))
        assertEquals("111", a.data()[0].required("body").asObj("body").requiredString("timestamp_ns"))
    }

    @Test
    fun slowReaderOverflowEndsOnlyItsStream() {
        val a = client("a")
        val b = client("b")
        val ha = a.openHandle(synth)
        val hb = b.openHandle(synth)
        a.acquire(ha, listOf("out0"))
        b.acquire(hb, listOf("out0"))
        a.startRead(ha, "out0")
        b.startRead(hb, "out0")
        a.congestDataOnly = true

        harness.backend.injectData(synth, "out0", TestClient.payload("903c64"), 1L)
        val ended = a.lastEvent("stream.ended")
        assertNotNull(ended)
        assertEquals("BUFFER_OVERFLOW", eventBody(ended!!).requiredString("reason"))
        assertEquals(1, b.data().size)

        harness.backend.injectData(synth, "out0", TestClient.payload("804040"), 2L)
        assertEquals(2, b.data().size)
    }

    @Test
    fun heartbeatKeepsActiveListenerAlive() {
        val c = client()
        val handle = c.openHandle(synth)
        val lease = c.acquire(handle, listOf("out0")).single()
        c.startRead(handle, "out0")

        harness.advance(8000)
        c.heartbeat(listOf(TestClient.leaseId(lease)))
        harness.advance(8000)
        assertTrue("the heartbeat renewed the read lease", harness.backend.openOutputPortIds().contains("$synth/out0"))
        assertTrue(c.events("stream.ended").isEmpty())

        c.heartbeat(emptyList())
        harness.advance(3000)
        val ended = c.lastEvent("stream.ended")
        assertNotNull("without a heartbeat the read lease expires", ended)
        assertEquals("LEASE_EXPIRED", eventBody(ended!!).requiredString("reason"))
        assertTrue(harness.backend.openOutputPortIds().isEmpty())
    }

    @Test
    fun readStartOnInputPortIsRejected() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        TestClient.expectError(
            "INVALID_REQUEST",
            c.tryRequest(
                "read.start",
                Json.obj("handle_id" to Json.str(handle), "port_id" to Json.str("in0")),
            )!!,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Writing
    // ---------------------------------------------------------------------------------------

    @Test
    fun midi1ByteStreamFidelityIsPreserved() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        val transactions = listOf(
            "f07e7f0901f7",
            "903c643e64",
            "903c64fafef8",
            "f07ef87e7f09faf7",
            "f20040",
            "c00506",
        )
        for (transaction in transactions) {
            TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = transaction))
        }
        assertEquals(
            transactions,
            harness.backend.sentTransactions().map { TestClient.hex((it.payload as Payload.Bytes).bytes) },
        )
    }

    @Test
    fun umpPacketFidelityIsPreserved() {
        val c = client()
        val handle = c.openHandle(ump)
        c.acquire(handle, listOf("in0"))
        TestClient.expectOk(c.write(handle, "in0", "ump", words = listOf(546323556L)))
        TestClient.expectOk(c.write(handle, "in0", "ump", words = listOf(1083194368L, 4294901760L)))
        val sent = harness.backend.sentTransactions()
        assertEquals(2, sent.size)
        assertEquals(listOf(546323556), (sent[0].payload as Payload.Words).words.toList())
        assertEquals(listOf(1083194368, -65536), (sent[1].payload as Payload.Words).words.toList())
    }

    @Test
    fun formatsMustMatchTheEndpoint() {
        val c = client()
        val handle = c.openHandle(ump)
        c.acquire(handle, listOf("in0"))
        TestClient.expectError(
            "UNSUPPORTED_FORMAT",
            c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"),
        )
    }

    @Test
    fun malformedTransactionsAreRejectedBeforeSubmission() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        val cases = listOf("903c" to "INCOMPLETE_MESSAGE", "f07e7f0901" to "SYSEX_UNTERMINATED", "" to "EMPTY", "3c64" to "DATA_WITHOUT_STATUS")
        for ((hex, reason) in cases) {
            val response = c.write(handle, "in0", "midi1_bytes", bytesHex = hex)
            TestClient.expectError("MALFORMED_MIDI", response)
            assertEquals(reason, TestClient.errorDetails(response)!!.requiredString("reason"))
        }
        val umpHandle = c.openHandle(ump)
        c.acquire(umpHandle, listOf("in0"))
        val truncated = c.write(umpHandle, "in0", "ump", words = listOf(1083194368L))
        TestClient.expectError("MALFORMED_MIDI", truncated)
        assertEquals("TRUNCATED_PACKET", TestClient.errorDetails(truncated)!!.requiredString("reason"))
        assertTrue("nothing may be submitted", harness.backend.sentTransactions().isEmpty())
    }

    @Test
    fun oversizedWritesAreRejectedWithoutTruncation() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        val big = "903c64".repeat(24000) // 72 kB, beyond chunk_bytes
        TestClient.expectError("RESOURCE_LIMIT", c.write(handle, "in0", "midi1_bytes", bytesHex = big))
        assertTrue(harness.backend.sentTransactions().isEmpty())
    }

    @Test
    fun writesToAnOutputPortAreRejected() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("out0"))
        TestClient.expectError(
            "INVALID_REQUEST",
            c.write(handle, "out0", "midi1_bytes", bytesHex = "903c64"),
        )
    }

    @Test
    fun scheduledWritesWaitForTheirDueTime() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        val at = harness.atNs(1000)
        val response = c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64", atNs = at)
        TestClient.expectOk(response)
        assertTrue("a future write must not be submitted immediately", harness.backend.sentTransactions().isEmpty())
        harness.advance(900)
        assertTrue(harness.backend.sentTransactions().isEmpty())
        harness.advance(200)
        assertEquals(1, harness.backend.sentTransactions().size)
        assertEquals("submitted", eventBody(c.lastEvent("write.completed")!!).requiredString("state"))
    }

    @Test
    fun schedulingRejectsPastTimesHorizonAndOvertaking() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        harness.advance(5000)
        TestClient.expectError(
            "TIME_IN_PAST",
            c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64", atNs = (harness.nowNs() - 1).toString()),
        )
        TestClient.expectError(
            "SCHEDULE_RANGE",
            c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64", atNs = harness.atNs(31000)),
        )
        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64", atNs = harness.atNs(2000)))
        TestClient.expectError(
            "SCHEDULE_RANGE",
            c.write(handle, "in0", "midi1_bytes", bytesHex = "804040", atNs = harness.atNs(1000)),
        )
        // A different handle is not constrained by this handle's ordering.
        val other = c.openHandle(synth)
        c.acquire(other, listOf("in0"))
        TestClient.expectOk(c.write(other, "in0", "midi1_bytes", bytesHex = "804040", atNs = harness.atNs(1000)))
    }

    @Test
    fun stagedTransactionsDoNotClaimHardwareAndCommitAtomically() {
        val c = client()
        val handle = c.openHandle(synth)
        val begin = TestClient.expectOk(
            c.request(
                "write.begin",
                Json.obj(
                    "handle_id" to Json.str(handle),
                    "port_id" to Json.str("in0"),
                    "format" to Json.str("midi1_bytes"),
                    "total_bytes" to Json.num(6),
                    "at_ns" to Json.Null,
                ),
            ),
        )
        val writeId = begin.requiredString("write_id")
        assertTrue("staging must not open hardware", harness.backend.openDeviceIds().isEmpty())
        TestClient.expectOk(
            c.request(
                "write.chunk",
                Json.obj(
                    "write_id" to Json.str(writeId),
                    "offset_bytes" to Json.num(0),
                    "bytes" to Json.str(java.util.Base64.getEncoder().encodeToString(TestClient.bytes("903c64"))),
                ),
            ),
        )
        val partial = c.request("write.commit", Json.obj("write_id" to Json.str(writeId)))
        TestClient.expectError("INVALID_REQUEST", partial)
        TestClient.expectOk(
            c.request(
                "write.chunk",
                Json.obj(
                    "write_id" to Json.str(writeId),
                    "offset_bytes" to Json.num(3),
                    "bytes" to Json.str(java.util.Base64.getEncoder().encodeToString(TestClient.bytes("804040"))),
                ),
            ),
        )
        val commit = c.request("write.commit", Json.obj("write_id" to Json.str(writeId)))
        TestClient.expectOk(commit)
        assertEquals(writeId, bodyOf(commit).requiredString("write_id"))
        assertEquals("903c64804040", TestClient.hex((harness.backend.sentTransactions().single().payload as Payload.Bytes).bytes))
        // A duplicate commit reports the existing acceptance without retransmission.
        TestClient.expectOk(c.request("write.commit", Json.obj("write_id" to Json.str(writeId))))
        assertEquals(1, harness.backend.sentTransactions().size)
    }

    @Test
    fun stagingRejectsDiscontinuousChunks() {
        val c = client()
        val handle = c.openHandle(synth)
        val begin = TestClient.expectOk(
            c.request(
                "write.begin",
                Json.obj(
                    "handle_id" to Json.str(handle),
                    "port_id" to Json.str("in0"),
                    "format" to Json.str("midi1_bytes"),
                    "total_bytes" to Json.num(6),
                    "at_ns" to Json.Null,
                ),
            ),
        )
        val writeId = begin.requiredString("write_id")
        val response = c.request(
            "write.chunk",
            Json.obj(
                "write_id" to Json.str(writeId),
                "offset_bytes" to Json.num(2),
                "bytes" to Json.str("kDxk"),
            ),
        )
        TestClient.expectError("INVALID_REQUEST", response)
    }

    @Test
    fun stagingExpiresAndReportsStaleSession() {
        val c = client()
        val handle = c.openHandle(synth)
        val begin = TestClient.expectOk(
            c.request(
                "write.begin",
                Json.obj(
                    "handle_id" to Json.str(handle),
                    "port_id" to Json.str("in0"),
                    "format" to Json.str("midi1_bytes"),
                    "total_bytes" to Json.num(3),
                    "at_ns" to Json.Null,
                ),
            ),
        )
        val writeId = begin.requiredString("write_id")
        harness.advance(5100)
        val completed = c.lastEvent("write.completed")
        assertNotNull(completed)
        assertEquals(writeId, eventBody(completed!!).requiredString("write_id"))
        assertEquals("failed", eventBody(completed).requiredString("state"))
        val chunk = c.request(
            "write.chunk",
            Json.obj(
                "write_id" to Json.str(writeId),
                "offset_bytes" to Json.num(0),
                "bytes" to Json.str("kDxk"),
            ),
        )
        TestClient.expectError("STALE_SESSION", chunk)
    }

    @Test
    fun writeCancelBeforeSubmissionReportsCancelled() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        val accepted = TestClient.okBody(
            c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64", atNs = harness.atNs(1000)),
        )
        val writeId = accepted.requiredString("write_id")
        val cancelled = TestClient.okBody(c.request("write.cancel", Json.obj("write_id" to Json.str(writeId))))
        assertEquals("cancelled", cancelled.requiredString("state"))
        harness.advance(2000)
        assertTrue("a cancelled write must never be submitted", harness.backend.sentTransactions().isEmpty())
    }

    @Test
    fun nativeFailuresAreReportedAndNeverRetried() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))

        harness.backend.failNextSend(synth, "in0", afterBytes = 0)
        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"))
        var completed = eventBody(c.lastEvent("write.completed")!!)
        assertEquals("failed", completed.requiredString("state"))
        assertEquals("NATIVE_FAILURE", completed.required("error").asObj("error").requiredString("code"))
        assertTrue(harness.backend.sentTransactions().isEmpty())

        c.acquire(handle, listOf("in0"))
        harness.backend.failNextSend(synth, "in0", afterBytes = 3)
        TestClient.expectOk(c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"))
        completed = eventBody(c.lastEvent("write.completed")!!)
        assertEquals("uncertain", completed.requiredString("state"))
        assertEquals("WRITE_UNCERTAIN", completed.required("error").asObj("error").requiredString("code"))
        assertTrue("an uncertain write is never replayed automatically", harness.backend.sentTransactions().isEmpty())
    }

    @Test
    fun writeStatusIsRetainedThenEvicted() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0"))
        val accepted = TestClient.okBody(c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"))
        val writeId = accepted.requiredString("write_id")
        val status = TestClient.okBody(c.request("write.status", Json.obj("write_id" to Json.str(writeId))))
        assertEquals("submitted", status.requiredString("state"))

        repeat(7) {
            harness.advance(9000)
            c.heartbeat(emptyList())
        }
        harness.advance(2000)
        TestClient.expectError(
            "UNKNOWN_WRITE",
            c.request("write.status", Json.obj("write_id" to Json.str(writeId))),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------

    @Test
    fun deviceDisappearanceInvalidatesResourcesWithoutClosingHandles() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0", "out0"))
        c.startRead(handle, "out0")

        harness.backend.removeDevice(synth)
        assertEquals("unavailable", c.device(synth).requiredString("availability"))
        assertTrue(harness.backend.openDeviceIds().isEmpty())
        assertTrue(c.events("lease.ended").isNotEmpty())
        assertEquals("DEVICE_UNAVAILABLE", eventBody(c.lastEvent("stream.ended")!!).requiredString("reason"))
        assertEquals(
            "DEVICE_UNAVAILABLE",
            eventBody(c.events("lease.ended").last()).requiredString("reason"),
        )

        // The handle remains a usable logical object.
        val status = TestClient.okBody(c.request("handle.status", Json.obj("handle_id" to Json.str(handle))))
        assertEquals("unavailable", status.required("device").asObj("device").requiredString("availability"))
        TestClient.expectError(
            "DEVICE_UNAVAILABLE",
            c.write(handle, "in0", "midi1_bytes", bytesHex = "903c64"),
        )

        // Reappearance is reported, but nothing reopens the device without demand.
        harness.backend.addDevice(SimulatedBackend.standardTopology().first { it.id == synth })
        assertEquals("available", c.device(synth).requiredString("availability"))
        assertTrue("appearance must not reopen hardware", harness.backend.openDeviceIds().isEmpty())

        c.acquire(handle, listOf("in0"))
        assertTrue(harness.backend.openInputPortIds().contains("$synth/in0"))
    }

    @Test
    fun connectionIdleTimeoutClosesTheTransport() {
        val c = client()
        harness.advance(10001)
        assertTrue(c.closed)
    }

    @Test
    fun stopReleasesEveryNativeResource() {
        val c = client()
        val handle = c.openHandle(synth)
        c.acquire(handle, listOf("in0", "out0"))
        c.startRead(handle, "out0")
        harness.core.stop()
        assertTrue(harness.backend.openInputPortIds().isEmpty())
        assertTrue(harness.backend.openOutputPortIds().isEmpty())
        assertTrue(harness.backend.openDeviceIds().isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // Protocol behaviour
    // ---------------------------------------------------------------------------------------

    @Test
    fun helloMustComeFirst() {
        val c = harness.client("raw")
        TestClient.expectError("INVALID_REQUEST", c.request("devices.list"))
    }

    @Test
    fun unsupportedVersionClosesTheConnection() {
        val c = harness.client("old")
        TestClient.expectError("VERSION_MISMATCH", c.hello(versions = listOf(2 to 0)))
        assertTrue(c.closed)
    }

    @Test
    fun helloAdvertisesTheImplementedContract() {
        val c = harness.client("hello")
        val body = TestClient.okBody(c.hello())
        assertEquals(1L, (body.required("version").asObj("version").required("major") as Json.Num).value)
        assertEquals("server-test", body.requiredString("server_id"))
        assertEquals("epoch-test", body.requiredString("epoch"))
        assertEquals(
            listOf("midi1_bytes", "ump"),
            body.requiredArray("formats").map { (it as Json.Str).value },
        )
        val capabilities = body.required("capabilities").asObj("capabilities")
        assertTrue(capabilities.required("simulated_backend").let { it is Json.Bool && it.value })
        assertFalse(capabilities.required("snapshot").let { it is Json.Bool && it.value })
        assertEquals(262144L, (body.required("limits").asObj("limits").required("frame_bytes") as Json.Num).value)
        assertEquals(3000L, (body.required("timers").asObj("timers").required("write_idle_ms") as Json.Num).value)
    }

    @Test
    fun unauthenticatedHelloIsRejected() {
        val c = harness.client("token-client") { body ->
            if ((body.fields["token"] as? Json.Str)?.value != "secret") {
                HelloAuthorization.Denied(WireError(ErrorCode.UNAUTHORIZED, "bad token"))
            } else {
                HelloAuthorization.Allowed
            }
        }
        TestClient.expectError("UNAUTHORIZED", c.hello())
        assertTrue(c.closed)

        val good = harness.client("token-client-2") { body ->
            if ((body.fields["token"] as? Json.Str)?.value != "secret") {
                HelloAuthorization.Denied(WireError(ErrorCode.UNAUTHORIZED, "bad token"))
            } else {
                HelloAuthorization.Allowed
            }
        }
        TestClient.okBody(good.helloWithToken("secret"))
    }

    @Test
    fun unknownIdentifiersAndOperationsAreStructuredErrors() {
        val c = client()
        TestClient.expectError("UNSUPPORTED_OPERATION", c.request("does.not.exist"))
        TestClient.expectError(
            "UNKNOWN_DEVICE",
            c.request("device.get", Json.obj("device_id" to Json.str("nope"))),
        )
        TestClient.expectError(
            "UNKNOWN_DEVICE",
            c.request("handle.open", Json.obj("device_id" to Json.str("nope"))),
        )
        val handle = c.openHandle(synth)
        TestClient.expectError(
            "UNKNOWN_PORT",
            c.request(
                "lease.acquire",
                Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("nope")))),
            ),
        )
        TestClient.expectError(
            "STALE_SESSION",
            c.request(
                "lease.acquire",
                Json.obj("handle_id" to Json.str("nope"), "port_ids" to Json.arr(listOf(Json.str("in0")))),
            ),
        )
    }

    @Test
    fun clockSyncEchoesTheClientTimestamp() {
        val c = client()
        val sent = "12345678901234569"
        val body = TestClient.okBody(
            c.request("clock.sync", Json.obj("client_send_ns" to Json.str(sent))),
        )
        assertEquals(sent, body.requiredString("client_send_ns"))
        assertNotNull(body.requiredString("server_receive_ns"))
        assertNotNull(body.requiredString("server_send_ns"))
    }

    @Test
    fun unreadableRecordsCloseTheConnection() {
        val c = client()
        harness.core.handleRecord(c.connectionId, "{\"kind\":\"request\"")
        assertTrue(c.closed)
    }

    @Test
    fun simultaneousClientsOnDifferentDevicesStayIndependent() {
        val a = client("a")
        val b = client("b")
        val ha = a.openHandle(synth)
        val hb = b.openHandle(ump)
        a.acquire(ha, listOf("in0"))
        b.acquire(hb, listOf("in0"))
        a.write(ha, "in0", "midi1_bytes", bytesHex = "903c64")
        b.write(hb, "in0", "ump", words = listOf(546323556L))
        val sent = harness.backend.sentTransactions()
        assertEquals(2, sent.size)
        assertEquals(1, sent.count { it.deviceId == synth })
        assertEquals(1, sent.count { it.deviceId == ump })
    }
}
