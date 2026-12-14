package dev.tramp.transport

import dev.tramp.core.ClientTrustStore
import dev.tramp.core.ConnectionRequest
import dev.tramp.core.ConnectionSink
import dev.tramp.core.AuthorisationGate
import dev.tramp.core.AuthorisationLedger
import dev.tramp.core.RemoteAuthenticator
import dev.tramp.core.SendResult
import dev.tramp.core.ServerCore
import dev.tramp.core.TransportKind
import dev.tramp.protocol.Json
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * The Wi-Fi/LAN binding: TLS 1.3 over TCP with four-byte big-endian length framing.
 *
 * The transport owns sockets and framing only. Every logical decision - authorization, version
 * negotiation, leases, routing - is made by the shared server core, so the local Binder binding
 * and this binding cannot diverge.
 */
class TcpServer(
    private val core: ServerCore,
    private val sslContext: SSLContext,
    private val tokenProvider: () -> String,
    private val trust: ClientTrustStore,
    private val clockNs: () -> Long,
    private val configuredPort: Int,
    private val bindAddress: InetAddress? = null,
    private val maxFrameBytes: Int = FrameDecoder.DEFAULT_MAX_FRAME_BYTES,
    private val maxQueuedBytes: Int = 1 shl 20,
    /** Server identity and interactive-authorisation services, injected by the runtime. */
    private val serverId: String = "",
    private val serverName: String = "",
    private val gate: AuthorisationGate? = null,
    private val ledger: AuthorisationLedger? = null,
    /** SHA-256 of this listener's certificate, published as the approval channel binding. */
    private val channelBinding: String = "",
    private val authorisationMs: Long = 120_000,
    private val log: (String) -> Unit = {},
) : RemoteListener {
    override val kind: TransportKind = TransportKind.NETWORK

    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null
    private var running = false
    private val clients = CopyOnWriteArrayList<NetworkClient>()

    @Volatile
    private var lastError: String? = null

    /** The bound port, or -1 when the server is not listening. */
    val port: Int
        get() = serverSocket?.localPort ?: -1

    /** The address the listener was explicitly bound to, when one was supplied. */
    val address: InetAddress?
        get() = bindAddress

    override fun start() {
        if (running) return
        val socket = sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket
        socket.reuseAddress = true
        try {
            socket.bind(InetSocketAddress(bindAddress, configuredPort))
        } catch (e: IOException) {
            lastError = "the network listener could not bind port $configuredPort: ${e.message}"
            log(lastError!!)
            try {
                socket.close()
            } catch (ignored: IOException) {
                // Nothing to release.
            }
            return
        }
        val supported = socket.supportedProtocols.toSet()
        require(supported.contains(Tls.PROTOCOL)) { "this platform does not support ${Tls.PROTOCOL}" }
        socket.enabledProtocols = arrayOf(Tls.PROTOCOL)
        socket.soTimeout = 500
        socket.needClientAuth = false
        serverSocket = socket
        running = true
        acceptThread = thread(name = "tramp-tcp-accept", isDaemon = true) { acceptLoop(socket) }
        log("network transport listening on port ${socket.localPort}")
    }

    override fun stop() {
        if (!running) return
        running = false
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            log("closing the listener failed: ${e.message}")
        }
        serverSocket = null
        clients.toList().forEach { it.close("server stopped") }
        clients.clear()
        acceptThread?.join(1000)
        acceptThread = null
        log("network transport stopped")
    }

    override fun isRunning(): Boolean = running

    override fun clientCount(): Int = clients.size

    override fun lastError(): String? = lastError

    private fun acceptLoop(socket: SSLServerSocket) {
        while (running) {
            val accepted = try {
                socket.accept() as SSLSocket
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (running) log("accept failed: ${e.message}")
                break
            }
            try {
                accepted.soTimeout = 10000
                accepted.startHandshake()
                accepted.soTimeout = 0
                val client = NetworkClient(accepted)
                client.start()
                clients.add(client)
                log("network client connected from ${accepted.inetAddress.hostAddress}")
            } catch (e: IOException) {
                log("TLS handshake failed: ${e.message}")
                try {
                    accepted.close()
                } catch (ignored: IOException) {
                    // Nothing else to release.
                }
            }
        }
    }

    /** How long a closing session lets its writer flush queued records before the socket goes. */
    private val writerDrainMs = 1_000L

    private inner class NetworkClient(private val socket: SSLSocket) : ConnectionSink {
        private val outbound = LinkedBlockingQueue<ByteArray>()
        private val queuedBytes = AtomicInteger(0)
        private val readerThread: Thread
        private val writerThread: Thread
        @Volatile private var closed = false
        private var connectionId: String? = null
        private val authenticator = RemoteAuthenticator(
            trust = trust,
            accessToken = tokenProvider(),
            transport = TransportKind.NETWORK,
            transportIdentity = socket.inetAddress?.hostAddress,
            clockNs = clockNs,
            log = { message -> log(message) },
            serverId = serverId,
            serverName = serverName,
            gate = gate,
            ledger = ledger,
            channelBinding = channelBinding,
            authorisationMs = authorisationMs,
        )

        init {
            val connection = core.openConnection(
                ConnectionRequest(
                    transport = TransportKind.NETWORK,
                    clientName = "wifi:${socket.inetAddress.hostAddress}",
                    authorized = true,
                    authorizeHello = authenticator::authorize,
                    transportIdentity = socket.inetAddress?.hostAddress,
                    welcomeExtra = {
                        val credential = authenticator.issuedCredentialJson()
                        if (credential == null) Json.obj() else Json.obj("client_credential" to credential)
                    },
                    grantedClientId = authenticator::grantedClientId,
                    probeOnly = authenticator::identifiesOnly,
                ),
                this,
            )
            if (connection == null) {
                closed = true
                try {
                    socket.close()
                } catch (ignored: IOException) {
                    // The connection was refused by the core.
                }
            }
            connectionId = connection
            readerThread = thread(name = "tramp-tcp-read", isDaemon = true, start = false) { readLoop() }
            writerThread = thread(name = "tramp-tcp-write", isDaemon = true, start = false) { writeLoop() }
        }

        fun start() {
            readerThread.start()
            writerThread.start()
        }

        private fun readLoop() {
            val id = connectionId ?: return
            try {
                val input = BufferedInputStream(socket.inputStream)
                val decoder = FrameDecoder(maxFrameBytes)
                val buffer = ByteArray(16 * 1024)
                while (!closed) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    decoder.feed(buffer, 0, read) { record ->
                        core.handleRecord(id, record)
                    }
                }
                decoder.finish()?.let { log("peer closed inside a frame: ${it.reason}") }
            } catch (e: FrameError) {
                log("fatal framing error (${e.reason})")
            } catch (e: IOException) {
                if (!closed) log("read failed: ${e.message}")
            } finally {
                close("read loop ended")
            }
        }

        private fun writeLoop() {
            try {
                val output = socket.outputStream
                // A close() marks the session closed so no new record is accepted, but records
                // already queued (the final response of a closing connection) are still written.
                while (true) {
                    val record = outbound.take()
                    if (record.isEmpty()) break
                    queuedBytes.addAndGet(-(record.size + 4))
                    output.write(FrameDecoder.frame(record, maxFrameBytes))
                    output.flush()
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                if (!closed) log("write failed: ${e.message}")
                close("write failed")
            }
        }

        override fun send(record: ByteArray): SendResult {
            if (closed) return SendResult.FAILED
            val size = record.size + 4
            if (queuedBytes.get() + size > maxQueuedBytes) return SendResult.CONGESTED
            queuedBytes.addAndGet(size)
            outbound.offer(record)
            return SendResult.OK
        }

        override fun close() {
            close("closed")
        }

        fun close(reason: String) {
            if (closed) return
            closed = true
            outbound.offer(ByteArray(0))
            // Let the writer flush what is already queued before the socket goes away, or the
            // peer sees a transport failure instead of the record it was promised. Bounded so a
            // stuck writer cannot block shutdown; skip the wait inside the writer itself.
            if (Thread.currentThread() !== writerThread) {
                try {
                    writerThread.join(writerDrainMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            try {
                socket.close()
            } catch (e: IOException) {
                // Already gone.
            }
            clients.remove(this)
            val id = connectionId
            connectionId = null
            if (id != null) core.closeConnection(id, reason)
        }

    }
}
