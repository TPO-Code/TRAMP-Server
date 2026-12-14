package dev.tramp.transport

import dev.tramp.backend.SimulatedBackend
import dev.tramp.core.CoreSettings
import dev.tramp.core.ManualClock
import dev.tramp.core.ServerCore
import dev.tramp.protocol.Json
import dev.tramp.protocol.Payload
import dev.tramp.protocol.Wire
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredString
import dev.tramp.protocol.requiredArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * End-to-end tests of the real network binding: a TLS 1.3 socket client, four-byte framing, the
 * shared server core and the simulated MIDI backend. No hardware and no emulator are involved.
 */
class TcpServerIntegrationTest {
    private val token = "test-token-please-change"
    private lateinit var clock: ManualClock
    private lateinit var backend: SimulatedBackend
    private lateinit var engine: java.util.concurrent.ExecutorService
    private lateinit var core: ServerCore
    private lateinit var identity: GeneratedCertificate
    private lateinit var server: TcpServer
    private val clients = ArrayList<TlsClient>()

    @Before
    fun setUp() {
        clock = ManualClock()
        backend = SimulatedBackend(clock)
        engine = Executors.newSingleThreadExecutor { Thread(it, "tramp-core-test") }
        core = ServerCore(
            listOf(backend),
            clock,
            CoreSettings(serverId = "server-integration", epoch = "epoch-integration"),
            executor = engine,
        )
        core.start()
        SimulatedBackend.standardTopology().forEach { backend.addDevice(it) }
        identity = SelfSignedCertificate.generate()
        server = TcpServer(
            core = core,
            sslContext = Tls.serverContext(identity),
            tokenProvider = { token },
            trust = dev.tramp.core.InMemoryClientTrustStore(),
            clockNs = { System.nanoTime() },
            configuredPort = 0,
            maxFrameBytes = 65536,
        )
        server.start()
    }

    @After
    fun tearDown() {
        clients.forEach { it.close() }
        server.stop()
        core.stop()
        engine.shutdownNow()
    }

    private fun connect(accessToken: String? = token): TlsClient {
        val client = TlsClient(server.port, identity.fingerprintSha256)
        clients.add(client)
        if (accessToken != null) {
            val hello = client.request(
                "hello",
                Json.obj(
                    "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1L), "minor" to Json.num(0L)))),
                    "client_name" to Json.str("integration"),
                    "formats" to Json.arr(listOf(Json.str("midi1_bytes"), Json.str("ump"))),
                    "token" to Json.str(accessToken),
                ),
            )
            assertEquals(null, TestError.code(hello))
        }
        return client
    }

    private object TestError {
        fun code(response: Json.Obj): String? =
            response.fields["error"]?.asObj("error")?.requiredString("code")
    }

    private fun awaitSent(expected: Int, timeoutMs: Long = 5000): List<SimulatedBackend.RecordedSend> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val sent = backend.sentTransactions()
            if (sent.size >= expected) return sent
            Thread.sleep(20)
        }
        return backend.sentTransactions()
    }

    @Test
    fun handshakeDiscoveryAndWriteOverTls() {
        val client = connect()
        val response = client.request("devices.list")
        val body = response.required("body").asObj("body")
        val devices = body.requiredArray("devices").map { it.asObj("device") }
        assertEquals(3, devices.size)
        assertTrue(devices.all { it.required("simulated") is Json.Bool })

        val handle = client.request("handle.open", Json.obj("device_id" to Json.str("sim:synth-a")))
            .required("body").asObj("body").requiredString("handle_id")
        client.request(
            "lease.acquire",
            Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("in0")))),
        )
        val accepted = client.request(
            "write.send",
            Json.obj(
                "handle_id" to Json.str(handle),
                "port_id" to Json.str("in0"),
                "format" to Json.str("midi1_bytes"),
                "bytes" to Json.str("kDxk"),
                "at_ns" to Json.Null,
            ),
        )
        assertNotNull(accepted.required("body").asObj("body").requiredString("write_id"))
        val sent = awaitSent(1)
        assertEquals(1, sent.size)
        assertEquals("903c64", (sent[0].payload as Payload.Bytes).bytes.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun readStreamDeliversNativeDataOverTls() {
        val client = connect()
        val handle = client.request("handle.open", Json.obj("device_id" to Json.str("sim:synth-a")))
            .required("body").asObj("body").requiredString("handle_id")
        client.request(
            "lease.acquire",
            Json.obj("handle_id" to Json.str(handle), "port_ids" to Json.arr(listOf(Json.str("out0")))),
        )
        val started = client.request(
            "read.start",
            Json.obj("handle_id" to Json.str(handle), "port_id" to Json.str("out0")),
        ).required("body").asObj("body")
        val streamId = started.requiredString("stream_id")
        assertEquals("midi1_bytes", started.requiredString("format"))

        backend.injectData("sim:synth-a", "out0", Payload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)), 7L)
        val data = client.awaitEvent("midi.data")
        val body = data.required("body").asObj("body")
        assertEquals(streamId, body.requiredString("stream_id"))
        assertEquals("1", body.requiredString("sequence"))
        assertEquals("7", body.requiredString("timestamp_ns"))
        assertEquals("kDxk", body.requiredString("bytes"))
    }

    @Test
    fun invalidTokenIsRejectedAndClosed() {
        val client = TlsClient(server.port, identity.fingerprintSha256)
        clients.add(client)
        val hello = client.request(
            "hello",
            Json.obj(
                "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1L), "minor" to Json.num(0L)))),
                "client_name" to Json.str("intruder"),
                "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
                "token" to Json.str("wrong"),
            ),
        )
        assertEquals("UNAUTHORIZED", TestError.code(hello))
        assertTrue(client.awaitClosed())
    }

    @Test
    fun missingTokenIsRejected() {
        val client = connect(accessToken = null)
        val hello = client.request(
            "hello",
            Json.obj(
                "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1L), "minor" to Json.num(0L)))),
                "client_name" to Json.str("anonymous"),
                "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
            ),
        )
        assertEquals("UNAUTHORIZED", TestError.code(hello))
    }

    @Test
    fun coalescedAndFragmentedFramesAreHandled() {
        val client = connect()
        val first = Wire.request("1", "devices.list")
        val second = Wire.request("2", "clock.sync", Json.obj("client_send_ns" to Json.str("42")))
        val bytes = FrameDecoder.frame(first.toByteArray()) + FrameDecoder.frame(second.toByteArray())
        client.writeRaw(bytes)
        assertEquals("1", client.awaitResponse("1").requiredString("id"))
        assertEquals("42", client.awaitResponse("2").required("body").asObj("body").requiredString("client_send_ns"))

        val third = Wire.request("3", "devices.list")
        val frame = FrameDecoder.frame(third.toByteArray())
        client.writeRaw(frame.copyOfRange(0, 2))
        Thread.sleep(50)
        client.writeRaw(frame.copyOfRange(2, frame.size))
        assertEquals("3", client.awaitResponse("3").requiredString("id"))
    }

    @Test
    fun helloMustBeFirstOnTheNetworkBinding() {
        val client = connect(accessToken = null)
        val response = client.request("devices.list")
        assertEquals("INVALID_REQUEST", TestError.code(response))
    }

    @Test
    fun oversizedFrameClosesTheConnection() {
        val client = connect()
        val header = byteArrayOf(0x00, 0x02, 0x00, 0x01) // 131073 bytes, beyond the test limit
        client.writeRaw(header)
        assertTrue("the connection must be closed", client.awaitClosed())
    }

    /** Minimal blocking TLS client used by the integration tests. */
    private class TlsClient(port: Int, fingerprint: String) : Closeable {
        private val socket: SSLSocket
        private val output: OutputStream
        private val input: BufferedInputStream
        private val responses = LinkedBlockingQueue<Json.Obj>()
        private val events = LinkedBlockingQueue<Json.Obj>()
        @Volatile private var closed = false
        private val reader = thread(isDaemon = true, start = false) { readLoop() }
        private var counter = 0

        init {
            socket = Tls.clientContext(fingerprint)
                .socketFactory.createSocket() as SSLSocket
            socket.enabledProtocols = arrayOf(Tls.PROTOCOL)
            socket.connect(InetSocketAddress("127.0.0.1", port), 5000)
            socket.soTimeout = 10000
            socket.startHandshake()
            output = socket.outputStream
            input = BufferedInputStream(socket.inputStream)
            reader.start()
        }

        private fun readLoop() {
            val decoder = FrameDecoder(1024 * 1024)
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    decoder.feed(buffer, 0, read) { record ->
                        val json = Json.parse(record) as Json.Obj
                        when (json.fields["kind"]) {
                            Json.str("response") -> responses.offer(json)
                            Json.str("event") -> events.offer(json)
                            else -> Unit
                        }
                    }
                }
            } catch (e: Exception) {
                // Socket closed or framing error: both observed as a closed connection.
            } finally {
                closed = true
            }
        }

        fun writeRaw(bytes: ByteArray) {
            output.write(bytes)
            output.flush()
        }

        fun send(record: String) {
            writeRaw(FrameDecoder.frame(record.toByteArray()))
        }

        fun request(op: String, body: Json.Obj = Json.obj()): Json.Obj {
            val id = "t-${++counter}"
            send(Wire.request(id, op, body))
            return awaitResponse(id)
        }

        fun awaitResponse(id: String): Json.Obj {
            val deadline = System.currentTimeMillis() + 10000
            while (System.currentTimeMillis() < deadline) {
                val next = responses.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if ((next.fields["id"] as? Json.Str)?.value == id) return next
            }
            throw IllegalStateException("no response $id")
        }

        fun awaitEvent(name: String): Json.Obj {
            val deadline = System.currentTimeMillis() + 10000
            while (System.currentTimeMillis() < deadline) {
                val next = events.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if ((next.fields["event"] as? Json.Str)?.value == name) return next
            }
            throw IllegalStateException("no event $name")
        }

        fun awaitClosed(timeoutMs: Long = 5000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (closed) return true
                try {
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    return false
                }
            }
            return closed
        }

        override fun close() {
            closed = true
            try {
                socket.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }
}
