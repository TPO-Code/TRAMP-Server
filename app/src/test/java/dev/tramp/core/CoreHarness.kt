package dev.tramp.core

import dev.tramp.backend.BackendDevice
import dev.tramp.backend.SimulatedBackend
import dev.tramp.protocol.Json
import dev.tramp.protocol.Limits
import dev.tramp.protocol.Payload
import dev.tramp.protocol.Timers
import dev.tramp.protocol.Wire
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asLong
import dev.tramp.protocol.asObj
import dev.tramp.protocol.encode
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail

/**
 * Deterministic harness for the server core: a manual clock, the simulated backend, no executor
 * (so every operation completes before the call returns) and clients that record what they see.
 */
class CoreHarness(
    timers: Timers = Timers(),
    limits: Limits = Limits(),
    topology: List<BackendDevice> = SimulatedBackend.standardTopology(),
    serverId: String = "server-test",
    epoch: String = "epoch-test",
    val identityPersistence: IdentityPersistence = MemoryIdentityPersistence(),
    deviceRetentionMs: Long = 300_000L,
) {
    val clock = ManualClock()
    val backend = SimulatedBackend(clock)
    val settings = CoreSettings(
        serverId = serverId,
        epoch = epoch,
        limits = limits,
        timers = timers,
        deviceRetentionMs = deviceRetentionMs,
    )
    val core = ServerCore(
        backends = listOf(backend),
        clock = clock,
        settings = settings,
        identityPersistence = identityPersistence,
    )

    init {
        core.start()
        topology.forEach { backend.addDevice(it) }
    }

    fun client(
        name: String = "client",
        authorized: Boolean = true,
        transport: TransportKind = TransportKind.NETWORK,
        transportIdentity: String? = null,
        welcomeExtra: () -> Json.Obj = { Json.obj() },
        grantedClientId: () -> String? = { null },
        probeOnly: () -> Boolean = { false },
        authorizeHello: (Json.Obj) -> dev.tramp.core.HelloAuthorization = { dev.tramp.core.HelloAuthorization.Allowed },
    ): TestClient = TestClient(
        this,
        name,
        authorized,
        transport,
        transportIdentity,
        welcomeExtra,
        grantedClientId,
        probeOnly,
        authorizeHello,
    )

    fun advance(ms: Long, tick: Boolean = true) {
        clock.advance(ms * 1_000_000L)
        if (tick) core.tick()
    }

    fun nowNs(): Long = clock.monoNs()

    fun atNs(ms: Long): String = (clock.monoNs() + ms * 1_000_000L).toString()

    fun stop() = core.stop()
}

class TestClient(
    private val harness: CoreHarness,
    val name: String = "client",
    authorized: Boolean = true,
    private val transport: TransportKind = TransportKind.NETWORK,
    private val transportIdentity: String? = null,
    private val welcomeExtra: () -> Json.Obj = { Json.obj() },
    private val grantedClientId: () -> String? = { null },
    private val probeOnly: () -> Boolean = { false },
    authorizeHello: (Json.Obj) -> dev.tramp.core.HelloAuthorization = { dev.tramp.core.HelloAuthorization.Allowed },
) {
    val received = ArrayList<Json.Obj>()
    var closed = false
    var congestionBudget = Int.MAX_VALUE
    var congestDataOnly = false
    private var counter = 0
    val connectionId: String

    init {
        val sink = object : ConnectionSink {
            override fun send(record: ByteArray): SendResult {
                if (closed) return SendResult.FAILED
                if (congestionBudget <= 0) return SendResult.CONGESTED
                if (congestDataOnly && String(record, Charsets.UTF_8).contains("\"midi.data\"")) {
                    return SendResult.CONGESTED
                }
                congestionBudget--
                received.add(Json.parse(record) as Json.Obj)
                return SendResult.OK
            }

            override fun close() {
                closed = true
            }
        }
        connectionId = harness.core.openConnection(
            ConnectionRequest(
                transport = transport,
                clientName = name,
                authorized = authorized,
                authorizeHello = authorizeHello,
                transportIdentity = transportIdentity,
                welcomeExtra = welcomeExtra,
                grantedClientId = grantedClientId,
                probeOnly = probeOnly,
            ),
            sink,
        )
            ?: error("connection refused")
    }

    fun hello(
        versions: List<Pair<Int, Int>> = listOf(1 to 0),
        formats: List<String> = listOf("midi1_bytes", "ump"),
    ): Json.Obj = request(
        "hello",
        Json.obj(
            "versions" to Json.arr(
                versions.map { (major, minor) ->
                    Json.obj("major" to Json.num(major.toLong()), "minor" to Json.num(minor.toLong()))
                },
            ),
            "client_name" to Json.str(name),
            "formats" to Json.arr(formats.map { Json.str(it) }),
        ),
    )

    fun helloWithToken(token: String): Json.Obj = request(
        "hello",
        Json.obj(
            "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1L), "minor" to Json.num(0L)))),
            "client_name" to Json.str(name),
            "formats" to Json.arr(listOf(Json.str("midi1_bytes"), Json.str("ump"))),
            "token" to Json.str(token),
        ),
    )

    fun request(op: String, body: Json.Obj = Json.obj()): Json.Obj {
        val id = "req-${++counter}"
        harness.core.handleRecord(connectionId, Wire.request(id, op, body))
        return response(id) ?: error("no response for $op")
    }

    fun tryRequest(op: String, body: Json.Obj = Json.obj()): Json.Obj? {
        val id = "req-${++counter}"
        harness.core.handleRecord(connectionId, Wire.request(id, op, body))
        return response(id)
    }

    fun response(id: String): Json.Obj? = received.firstOrNull {
        it.fields["kind"] == Json.str("response") && it.fields["id"] == Json.str(id)
    }

    fun events(name: String): List<Json.Obj> = received.filter {
        it.fields["kind"] == Json.str("event") && it.fields["event"] == Json.str(name)
    }

    fun lastEvent(name: String): Json.Obj? = events(name).lastOrNull()

    fun closeConnection(reason: String = "test") {
        harness.core.closeConnection(connectionId, reason)
    }

    fun listDevices(): List<Json.Obj> =
        okBody(request("devices.list")).requiredArray("devices").map { it.asObj("device") }

    fun device(id: String): Json.Obj =
        okBody(request("device.get", Json.obj("device_id" to Json.str(id)))).required("device").asObj("device")

    fun openHandle(deviceId: String): String =
        okBody(request("handle.open", Json.obj("device_id" to Json.str(deviceId)))).requiredString("handle_id")

    fun acquire(handle: String, ports: List<String>): List<Json.Obj> =
        okBody(
            request(
                "lease.acquire",
                Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(ports.map { Json.str(it) })),
            ),
        ).requiredArray("leases").map { it.asObj("lease") }

    fun release(handle: String, ports: List<String>? = null): Json.Obj {
        val body = LinkedHashMap<String, Json>()
        body["handle_id"] = Json.str(handle)
        if (ports != null) body["port_ids"] = Json.arr(ports.map { Json.str(it) })
        return request("lease.release", Json.obj(body))
    }

    fun startRead(handle: String, port: String): Json.Obj =
        okBody(
            request(
                "read.start",
                Json.obj("handle_id" to Json.str(handle), "port_id" to Json.str(port)),
            ),
        )

    fun stopRead(streamId: String): Json.Obj =
        request("read.stop", Json.obj("stream_id" to Json.str(streamId)))

    fun heartbeat(leaseIds: List<String>): Json.Obj =
        okBody(
            request(
                "heartbeat",
                Json.obj("read_lease_ids" to Json.arr(leaseIds.map { Json.str(it) })),
            ),
        )

    fun write(
        handle: String,
        port: String,
        format: String,
        bytesHex: String? = null,
        words: List<Long>? = null,
        atNs: String? = null,
    ): Json.Obj {
        val body = LinkedHashMap<String, Json>()
        body["handle_id"] = Json.str(handle)
        body["port_id"] = Json.str(port)
        body["format"] = Json.str(format)
        if (bytesHex != null) {
            body["bytes"] = Json.str(
                java.util.Base64.getEncoder().encodeToString(
                    ByteArray(bytesHex.length / 2) { i -> bytesHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() },
                ),
            )
        }
        if (words != null) body["words"] = Json.arr(words.map { Json.num(it) })
        body["at_ns"] = atNs?.let { Json.str(it) } ?: Json.Null
        return request("write.send", Json.obj(body))
    }

    fun data(): List<Json.Obj> = events("midi.data")

    fun lastData(): Json.Obj? = lastEvent("midi.data")

    companion object {
        fun okBody(response: Json.Obj): Json.Obj {
            if (response.fields["ok"] != Json.bool(true)) {
                fail("expected a successful response, got ${response.encode()}")
            }
            return response.required("body").asObj("body")
        }

        fun errorCode(response: Json.Obj): String? =
            response.fields["error"]?.asObj("error")?.requiredString("code")

        fun errorDetails(response: Json.Obj): Json.Obj? =
            response.fields["error"]?.asObj("error")?.fields?.get("details")?.asObj("details")

        fun expectOk(response: Json.Obj): Json.Obj {
            assertNull("unexpected error: ${response.encode()}", errorCode(response))
            return okBody(response)
        }

        fun expectError(code: String, response: Json.Obj) {
            assertEquals(response.encode(), code, errorCode(response))
        }

        fun bytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        fun dataBytes(event: Json.Obj): ByteArray =
            java.util.Base64.getDecoder().decode(eventBody(event).requiredString("bytes"))

        fun dataWords(event: Json.Obj): List<Long> =
            eventBody(event).requiredArray("words").map { it.asLong("word") }

        fun sequence(event: Json.Obj): Long = eventBody(event).requiredString("sequence").toLong()

        fun eventBody(event: Json.Obj): Json.Obj = event.required("body").asObj("body")

        fun leaseId(lease: Json.Obj): String = lease.requiredString("lease_id")

        fun payload(hex: String): Payload = Payload.Bytes(bytes(hex))

        fun wordPayload(vararg words: Int): Payload = Payload.Words(words)
    }
}
