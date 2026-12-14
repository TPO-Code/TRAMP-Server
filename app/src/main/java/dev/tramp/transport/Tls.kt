package dev.tramp.transport

import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * TLS identity and pinning helpers.
 *
 * The server uses the installation's generated self-signed certificate. Clients either pin its
 * SHA-256 fingerprint or rely on a normally trusted certificate with hostname verification; the
 * protocol never allows an unverified peer.
 */
object Tls {
    const val PROTOCOL: String = "TLSv1.3"

    fun fingerprintSha256(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Accepts `AA:BB:…`, `aa-bb-…` and plain hex, comparing only hex digits. */
    fun normalizeFingerprint(text: String): String =
        text.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }

    fun serverContext(identity: GeneratedCertificate): SSLContext {
        val keyManager = SingleCertificateKeyManager(identity.privateKey, identity.chain)
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(keyManager), null, SecureRandom())
        return context
    }

    /**
     * A client context that trusts exactly one certificate fingerprint. The certificate chain is
     * still validated structurally by the platform before the fingerprint is compared.
     */
    fun clientContext(pinnedFingerprintSha256: String): SSLContext {
        val trustManager = PinnedTrustManager(pinnedFingerprintSha256)
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        return context
    }

    /** A client context that trusts the platform's default certificate authorities. */
    fun systemClientContext(): SSLContext {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val context = SSLContext.getInstance("TLS")
        context.init(null, factory.trustManagers, SecureRandom())
        return context
    }

    /** Serves the one generated certificate for any alias the TLS stack asks for. */
    private class SingleCertificateKeyManager(
        private val privateKey: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        private val alias = "tramp-server"

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(alias)

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = alias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
            arrayOf(alias)

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = alias

        override fun chooseEngineClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String = alias

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String = alias

        override fun getCertificateChain(alias: String?): Array<X509Certificate> = chain

        override fun getPrivateKey(alias: String?): PrivateKey = privateKey
    }

    /** Trusts a single pinned certificate fingerprint and nothing else. */
    class PinnedTrustManager(fingerprint: String) : X509ExtendedTrustManager() {
        private val expected = normalizeFingerprint(fingerprint)

        init {
            require(expected.length == 64) { "a SHA-256 fingerprint has 64 hex digits" }
        }

        private fun verify(chain: Array<out X509Certificate>?) {
            val certificate = chain?.firstOrNull() ?: throw CertificateException("no peer certificate")
            certificate.checkValidity()
            val actual = fingerprintSha256(certificate)
            if (!MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())) {
                throw CertificateException("peer certificate fingerprint does not match the pinned value")
            }
        }

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("the TRAMP client does not accept client certificates")
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?,
        ) {
            throw CertificateException("the TRAMP client does not accept client certificates")
        }

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?,
        ) {
            throw CertificateException("the TRAMP client does not accept client certificates")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = verify(chain)

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?,
        ) = verify(chain)

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?,
        ) = verify(chain)

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
