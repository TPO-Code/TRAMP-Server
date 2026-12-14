package dev.tramp.ipc

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.tramp.service.ServerSettings
import java.security.MessageDigest

/**
 * Local IPC authorization.
 *
 * A caller is authorized when it is this application, when it is signed with the same certificate
 * (an explicit, Android-enforced trust relationship), or when the operator has granted that exact
 * package and signing certificate through the server activity. A client-supplied application name
 * is never used as identity.
 */
class IpcAuthorization(
    private val context: Context,
    private val settings: ServerSettings,
) {
    private val ownSignature: String? by lazy { signatureOf(context.packageName) }

    fun isAuthorized(uid: Int): Boolean {
        if (uid == android.os.Process.myUid()) return true
        val packages = try {
            context.packageManager.getPackagesForUid(uid)
        } catch (e: Exception) {
            null
        } ?: return false
        for (packageName in packages) {
            val signature = signatureOf(packageName) ?: continue
            if (ownSignature != null && signature == ownSignature) return true
            if (settings.isAuthorizedClient("$packageName:$signature")) return true
        }
        return false
    }

    /** The stable key used for a user grant. */
    fun clientKey(packageName: String): String? {
        val signature = signatureOf(packageName) ?: return null
        return "$packageName:$signature"
    }

    fun isSameSignature(packageName: String): Boolean {
        val signature = signatureOf(packageName) ?: return false
        return ownSignature != null && signature == ownSignature
    }

    /**
     * Packages that declare the client permission, which is what the server activity offers for
     * explicit authorization. Same-signature packages are already trusted and are not listed.
     */
    fun candidateClients(): List<CandidateClient> {
        val packages = try {
            context.packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).map { it.packageName }
        } catch (e: Exception) { emptyList() }
        return packages.mapNotNull { candidate(it) }.sortedBy { it.label.lowercase() }
    }

    /** Resolve only packages belonging to the kernel-supplied Binder UID. */
    fun candidatesForUid(uid: Int): List<CandidateClient> =
        (context.packageManager.getPackagesForUid(uid) ?: emptyArray()).mapNotNull { candidate(it) }

    fun ownsKey(uid: Int, key: String): Boolean = candidatesForUid(uid).any { it.key == key }

    private fun candidate(packageName: String): CandidateClient? {
        if (packageName == context.packageName || isSameSignature(packageName)) return null
        return try {
            val info = context.packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            if (info.requestedPermissions?.contains(CLIENT_PERMISSION) != true) return null
            val key = clientKey(packageName) ?: return null
            CandidateClient(packageName,
                context.packageManager.getApplicationLabel(info.applicationInfo!!).toString(),
                key, settings.isAuthorizedClient(key))
        } catch (e: Exception) { null }
    }

    data class CandidateClient(
        val packageName: String,
        val label: String,
        val key: String,
        val authorized: Boolean,
    )

    private fun signatureOf(packageName: String): String? = try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        signatures?.firstOrNull()?.let { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        /** Declared by client applications that want the operator to authorize them. */
        const val CLIENT_PERMISSION: String = "dev.tramp.permission.USE_TRAMP"
    }
}
