package dev.tramp.transport

import dev.tramp.core.ConnectionRequest
import dev.tramp.core.ConnectionSink
import dev.tramp.core.RemoteAuthenticator
import dev.tramp.core.SendResult
import dev.tramp.core.ServerCore
import dev.tramp.core.TransportKind
import dev.tramp.protocol.Json
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * One framed protocol session over an arbitrary byte stream.
 *
 * Bluetooth RFCOMM and the USB accessory bulk pipe are plain streams, so they share this class:
 * four-byte length framing, one reader thread and one bounded writer thread, each session
 * registered with the shared core exactly like a network client. The only transport-specific
 * inputs are the streams, the link identity and the close action.
 */
class StreamSession(
    private val core: ServerCore,
    private val transport: TransportKind,
    private val clientName: String,
    private val identity: String?,
    private val authenticator: RemoteAuthenticator,
    private val input: InputStream,
    private val output: OutputStream,
    private val link: Closeable,
    private val maxFrameBytes: Int = FrameDecoder.DEFAULT_MAX_FRAME_BYTES,
    private val maxQueuedBytes: Int = 1 shl 20,
    private val log: (String) -> Unit = {},
) : ConnectionSink {
    private val outbound = LinkedBlockingQueue<ByteArray>()
    private val queuedBytes = AtomicInteger(0)
    private var connectionId: String? = null

    @Volatile
    private var closed = false

    private val reader = thread(name = "tramp-${transport.wire}-read", isDaemon = true, start = false) { readLoop() }
    private val writer = thread(name = "tramp-${transport.wire}-write", isDaemon = true, start = false) { writeLoop() }

    /** Registers the session with the core; false when the core refused it (connection limit). */
    fun start(): Boolean {
        val connection = core.openConnection(
            ConnectionRequest(
                transport = transport,
                clientName = clientName,
                authorized = true,
                authorizeHello = authenticator::authorize,
                transportIdentity = identity,
                secureLink = true,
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
            close("connection refused")
            return false
        }
        connectionId = connection
        reader.start()
        writer.start()
        return true
    }

    fun close(reason: String) {
        if (closed) return
        closed = true
        // A record queued just before this call (the final response of a closing connection) must
        // reach the peer: the writer drains the queue and flushes before the link goes away. The
        // wait is bounded so a stuck writer cannot block shutdown.
        outbound.offer(ByteArray(0))
        if (Thread.currentThread() !== writer) {
            try {
                writer.join(WRITER_DRAIN_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        try {
            link.close()
        } catch (ignored: IOException) {
            // The link is already gone.
        }
        val id = connectionId
        connectionId = null
        if (id != null) core.closeConnection(id, reason)
    }

    private fun readLoop() {
        val id = connectionId ?: return
        try {
            val decoder = FrameDecoder(maxFrameBytes)
            val buffer = ByteArray(16 * 1024)
            while (!closed) {
                val read = input.read(buffer)
                if (read < 0) break
                decoder.feed(buffer, 0, read) { record -> core.handleRecord(id, record) }
            }
            decoder.finish()?.let { log("${transport.wire} peer closed inside a frame: ${it.reason}") }
        } catch (e: FrameError) {
            log("${transport.wire} fatal framing error (${e.reason})")
        } catch (e: IOException) {
            if (!closed) log("${transport.wire} read failed: ${e.message}")
        } finally {
            close("read loop ended")
        }
    }

    private fun writeLoop() {
        try {
            // The queue is drained even after close() marks the session closed, so the last
            // record is written before the poison pill ends the loop.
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
            if (!closed) log("${transport.wire} write failed: ${e.message}")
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

    private companion object {
        /** How long close() lets the writer flush already-queued records before the link goes. */
        const val WRITER_DRAIN_MS = 1_000L
    }
}
