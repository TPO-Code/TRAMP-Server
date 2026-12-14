package dev.tramp.transport

import dev.tramp.core.CoreHarness
import dev.tramp.core.InMemoryClientTrustStore
import dev.tramp.core.RemoteAuthenticator
import dev.tramp.core.TransportKind
import dev.tramp.protocol.Json
import dev.tramp.protocol.encode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * A record queued immediately before the session closes must still reach the peer.
 *
 * The identification probe and the acknowledgement of `connection.close` are both "send, then
 * close" sequences: if close() tears the link down before the writer has flushed, the client sees
 * a transport failure instead of the response it was promised.
 */
class StreamSessionFlushTest {
    @Test
    fun the_final_record_is_flushed_before_the_link_closes() {
        val harness = CoreHarness()
        repeat(40) { iteration ->
            val peerToServer = PipedOutputStream()
            val serverInput = PipedInputStream(peerToServer, 64 * 1024)
            val serverOutput = RecordingOutputStream()
            val linkClosed = java.util.concurrent.atomic.AtomicBoolean(false)
            val session = StreamSession(
                core = harness.core,
                transport = TransportKind.NETWORK,
                clientName = "probe",
                identity = "127.0.0.1",
                authenticator = RemoteAuthenticator(
                    trust = InMemoryClientTrustStore(),
                    accessToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    transport = TransportKind.NETWORK,
                    transportIdentity = "127.0.0.1",
                    clockNs = { harness.nowNs() },
                ),
                input = serverInput,
                output = serverOutput,
                link = java.io.Closeable { linkClosed.set(true) },
                log = {},
            )
            assertTrue("session $iteration refused", session.start())
            val hello = FrameDecoder.frame(
                Json.obj(
                    "kind" to Json.str("request"),
                    "id" to Json.str("1"),
                    "op" to Json.str("hello"),
                    "body" to Json.obj(
                        "versions" to Json.arr(listOf(Json.obj("major" to Json.num(1), "minor" to Json.num(0)))),
                        "formats" to Json.arr(listOf(Json.str("midi1_bytes"))),
                        "auth" to Json.obj("method" to Json.str("identify")),
                    ),
                ).encode().toByteArray(),
            )
            peerToServer.write(hello)
            peerToServer.flush()
            val deadline = System.currentTimeMillis() + 5_000
            while (!linkClosed.get() && System.currentTimeMillis() < deadline) Thread.sleep(2)
            assertTrue("session $iteration never closed its link", linkClosed.get())
            val frames = serverOutput.frames()
            assertEquals("session $iteration wrote ${frames.size} frames: $frames", 1, frames.size)
            assertTrue(frames[0].contains("\"identified\":true"))
            session.close("test")
            serverInput.close()
        }
        harness.core.stop()
    }

    /** Accumulates framed records written by the session, one per frame. */
    private class RecordingOutputStream : OutputStream() {
        private val buffer = ByteArrayOutputStream()
        private var written = 0

        @Synchronized
        override fun write(b: Int) {
            buffer.write(b)
            written += 1
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            buffer.write(b, off, len)
            written += len
        }

        @Synchronized
        fun frames(): List<String> {
            val bytes = buffer.toByteArray()
            val frames = mutableListOf<String>()
            var offset = 0
            while (offset + 4 <= bytes.size) {
                val length = ((bytes[offset].toInt() and 0xFF) shl 24) or
                    ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                    (bytes[offset + 3].toInt() and 0xFF)
                if (offset + 4 + length > bytes.size) break
                frames.add(String(bytes, offset + 4, length))
                offset += 4 + length
            }
            return frames
        }

        @get:Synchronized
        val bytesWritten: Int get() = written
    }
}
