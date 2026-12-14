package dev.tramp.transport

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A generated server identity: a private key and its self-signed certificate. */
class GeneratedCertificate(
    val privateKey: PrivateKey,
    val chain: Array<X509Certificate>,
) {
    val fingerprintSha256: String
        get() = Tls.fingerprintSha256(chain[0])
}

/**
 * Creates the server's TLS identity on first use.
 *
 * Each installation generates its own key pair, so no private key is ever shipped in the APK and
 * no two installations share an identity. The client is expected to pin the certificate's
 * SHA-256 fingerprint, which the minimal server activity displays for out-of-band configuration.
 * The result is parsed back through the platform's X.509 implementation and its signature is
 * verified before it is used.
 */
object SelfSignedCertificate {
    fun generate(
        commonName: String = "TRAMP Server",
        dnsNames: List<String> = listOf("tramp.local"),
        ipAddresses: List<String> = listOf("127.0.0.1"),
        validityDays: Long = 3650,
    ): GeneratedCertificate {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = System.currentTimeMillis()
        val formatter = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val notBefore = formatter.format(Date(now - 24L * 60 * 60 * 1000))
        val notAfter = formatter.format(Date(now + validityDays * 24L * 60 * 60 * 1000))

        val signatureAlgorithm = Der.sequence(Der.oid("1.2.840.113549.1.1.11"), Der.nullValue())
        val name = Der.sequence(
            Der.set(Der.sequence(Der.oid("2.5.4.3"), Der.utf8String(commonName))),
        )
        val validity = Der.sequence(Der.utcTime(notBefore), Der.utcTime(notAfter))
        val subjectPublicKeyInfo = keyPair.public.encoded

        val basicConstraints = Der.sequence(
            Der.oid("2.5.29.19"),
            Der.boolean(true),
            Der.octetString(Der.sequence()),
        )
        // digitalSignature and keyEncipherment, as used by a TLS server key exchange.
        val keyUsage = Der.sequence(
            Der.oid("2.5.29.15"),
            Der.boolean(true),
            Der.octetString(Der.bitString(byteArrayOf(0xA0.toByte()), 5)),
        )
        val alternativeNames = ArrayList<ByteArray>()
        dnsNames.forEach { alternativeNames.add(Der.contextPrimitive(2, it.toByteArray(Charsets.US_ASCII))) }
        ipAddresses.forEach {
            alternativeNames.add(Der.contextPrimitive(7, InetAddress.getByName(it).address))
        }
        val subjectAltName = Der.sequence(
            Der.oid("2.5.29.17"),
            Der.octetString(Der.sequence(*alternativeNames.toTypedArray())),
        )
        val extensions = Der.explicit(3, Der.sequence(basicConstraints, keyUsage, subjectAltName))

        val tbsCertificate = Der.sequence(
            Der.explicit(0, Der.integer(2)), // version v3
            Der.integer(now), // serial number, positive and unique enough per installation
            signatureAlgorithm,
            name,
            validity,
            name, // self-signed: issuer equals subject
            subjectPublicKeyInfo,
            extensions,
        )
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(tbsCertificate)
        val signature = signer.sign()
        val certificateDer = Der.sequence(
            tbsCertificate,
            signatureAlgorithm,
            Der.bitString(signature),
        )

        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certificateDer)) as X509Certificate
        certificate.verify(keyPair.public)
        return GeneratedCertificate(keyPair.private, arrayOf(certificate))
    }
}
