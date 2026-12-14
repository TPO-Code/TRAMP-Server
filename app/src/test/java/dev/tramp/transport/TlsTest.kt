package dev.tramp.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * The generated server identity must be a valid X.509 certificate that the platform's TLS stack
 * accepts, and the pinned client context must reject any other certificate.
 */
class TlsTest {
    @Test
    fun generatedCertificateIsValidAndSelfSigned() {
        val identity = SelfSignedCertificate.generate(
            commonName = "TRAMP Test Server",
            dnsNames = listOf("tramp.local", "localhost"),
            ipAddresses = listOf("127.0.0.1"),
        )
        val certificate = identity.chain.single()
        certificate.checkValidity()
        certificate.verify(certificate.publicKey) // self-signed signature
        assertEquals("CN=TRAMP Test Server", certificate.subjectX500Principal.name)
        assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
        val alternativeNames = certificate.subjectAlternativeNames.map { it[1].toString() }
        assertTrue(alternativeNames.contains("tramp.local"))
        assertTrue(alternativeNames.contains("127.0.0.1"))
        val fingerprint = identity.fingerprintSha256
        assertEquals(64, fingerprint.length)
        assertTrue(fingerprint.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(fingerprint, Tls.normalizeFingerprint(fingerprint.uppercase().chunked(2).joinToString(":")))
    }

    @Test
    fun tls13HandshakeSucceedsOnlyWithThePinnedFingerprint() {
        val identity = SelfSignedCertificate.generate()
        val serverContext = Tls.serverContext(identity)
        val listener = serverContext.serverSocketFactory.createServerSocket() as javax.net.ssl.SSLServerSocket
        listener.bind(InetSocketAddress("127.0.0.1", 0))
        listener.enabledProtocols = arrayOf(Tls.PROTOCOL)
        val server = thread(isDaemon = true) {
            try {
                (listener.accept() as SSLSocket).use { socket ->
                    socket.startHandshake()
                    socket.outputStream.write("ok".toByteArray())
                    socket.outputStream.flush()
                }
            } catch (e: Exception) {
                // The handshake result is observed by the client below.
            }
        }

        val good = Tls.clientContext(identity.fingerprintSha256)
            .socketFactory.createSocket("127.0.0.1", listener.localPort) as SSLSocket
        good.enabledProtocols = arrayOf(Tls.PROTOCOL)
        good.startHandshake()
        assertEquals(Tls.PROTOCOL, good.session.protocol)
        assertEquals("ok", String(good.inputStream.readBytes()))
        good.close()
        server.join(TimeUnit.SECONDS.toMillis(5))
        listener.close()

        // A different identity must be rejected by the pinned trust manager.
        val other = SelfSignedCertificate.generate()
        val listener2 = serverContext.serverSocketFactory.createServerSocket() as javax.net.ssl.SSLServerSocket
        listener2.bind(InetSocketAddress("127.0.0.1", 0))
        listener2.enabledProtocols = arrayOf(Tls.PROTOCOL)
        val server2 = thread(isDaemon = true) {
            try {
                (listener2.accept() as SSLSocket).use { it.startHandshake() }
            } catch (e: Exception) {
                // Expected: the client rejects the certificate.
            }
        }
        val bad = Tls.clientContext(other.fingerprintSha256)
            .socketFactory.createSocket("127.0.0.1", listener2.localPort) as SSLSocket
        bad.enabledProtocols = arrayOf(Tls.PROTOCOL)
        try {
            bad.startHandshake()
            fail("a non-pinned certificate must not be trusted")
        } catch (expected: Exception) {
            assertNotNull(expected)
            assertTrue(
                generateSequence(expected as Throwable?) { it.cause }
                    .any { it is CertificateException || it.message?.contains("fingerprint") == true },
            )
        } finally {
            bad.close()
            listener2.close()
            server2.join(TimeUnit.SECONDS.toMillis(5))
        }
    }
}
