package dev.tramp.service

import android.content.Context
import dev.tramp.transport.GeneratedCertificate
import dev.tramp.transport.SelfSignedCertificate
import java.io.File
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.security.cert.CertificateFactory
import java.util.Base64

/**
 * Persists the installation's TLS identity in app-private storage.
 *
 * The identity must survive restarts: clients pin the certificate fingerprint, so regenerating it
 * on every start would silently invalidate every configured client. No private key is ever
 * shipped with the APK, and the file is readable only by this application.
 */
object TlsIdentityStore {
    private const val FILE_NAME = "tls-identity.b64"

    fun loadOrCreate(context: Context): GeneratedCertificate {
        val file = File(context.filesDir, FILE_NAME)
        if (file.isFile) {
            try {
                return read(file)
            } catch (e: Exception) {
                // A damaged identity is replaced rather than preventing the service from starting.
                file.delete()
            }
        }
        val generated = SelfSignedCertificate.generate()
        write(file, generated)
        return generated
    }

    private fun read(file: File): GeneratedCertificate {
        val lines = file.readLines()
        require(lines.size == 2) { "unexpected identity file" }
        val privateKeyBytes = Base64.getDecoder().decode(lines[0])
        val certificateBytes = Base64.getDecoder().decode(lines[1])
        val privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(privateKeyBytes))
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(certificateBytes.inputStream()) as java.security.cert.X509Certificate
        certificate.verify(certificate.publicKey) // self-signed: proves the key pair belongs together
        return GeneratedCertificate(privateKey, arrayOf(certificate))
    }

    private fun write(file: File, identity: GeneratedCertificate) {
        val privateKeyBase64 = Base64.getEncoder().encodeToString(identity.privateKey.encoded)
        val certificateBase64 = Base64.getEncoder().encodeToString(identity.chain[0].encoded)
        val temporary = File(file.parentFile, "$FILE_NAME.tmp")
        temporary.writeText("$privateKeyBase64\n$certificateBase64\n")
        if (!temporary.renameTo(file)) {
            file.writeText(temporary.readText())
            temporary.delete()
        }
    }
}
