package dev.tramp.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/**
 * The DNS-SD/DNS-TXT record advertised for a TRAMP network listener.
 *
 * This type deliberately has no constructor input for tokens, client keys or arbitrary extra
 * fields: an advertisement describes where a server is and which protocol it speaks, never how
 * to authenticate to it.
 */
data class TrampAdvertisement(
    val serviceName: String,
    val port: Int,
    val attributes: Map<String, String>,
)

/** Builds the canonical `_tramp._tcp` record described by protocol revision 0.5.0 §2.8. */
object TrampDiscovery {
    const val SERVICE_TYPE = "_tramp._tcp."
    /** `NsdManager.PROTOCOL_DNS_SD`; kept literal so the record builder is JVM-testable. */
    const val SERVICE_PROTOCOL = 1

    fun build(
        serverId: String,
        serverName: String,
        port: Int,
        wireVersions: List<Pair<Int, Int>>,
        fingerprintSha256: String?,
    ): TrampAdvertisement {
        require(serverId.isNotBlank()) { "a server id is required" }
        require(port in 1..65535) { "a bound TCP port is required" }
        val displayName = truncateUtf8(serverName.ifBlank { "TRAMP server" }, 63)
        val versions = wireVersions
            .distinct()
            .sortedWith(
                compareByDescending<Pair<Int, Int>> { it.first }.thenByDescending { it.second },
            )
            .joinToString(",") { (major, minor) -> "$major.$minor" }
        val attributes = linkedMapOf(
            "sid" to serverId,
            "name" to displayName,
            "ver" to versions.ifBlank { "1.0" },
            "proto" to "tramp",
        )
        if (fingerprintSha256 != null) {
            val normalized = fingerprintSha256.trim().lowercase()
            if (normalized.matches(Regex("[0-9a-f]{64}"))) attributes["fp"] = normalized
        }
        return TrampAdvertisement(
            serviceName = instanceName(displayName),
            port = port,
            attributes = attributes,
        )
    }

    /**
     * DNS-SD instance labels are user-visible and may be renamed by the platform on a conflict.
     * Dots and control characters are removed so the label cannot be misread as a hierarchy.
     */
    fun instanceName(displayName: String): String {
        val cleaned = buildString {
            for (character in displayName) {
                append(
                    when {
                        character == '.' -> '-'
                        character.isISOControl() -> ' '
                        else -> character
                    },
                )
            }
        }.trim().replace(Regex("\\s+"), " ")
        return truncateUtf8(cleaned.ifBlank { "TRAMP server" }, 63)
    }

    /** Limits by UTF-8 bytes, not by Kotlin characters, so a non-ASCII name stays valid. */
    fun truncateUtf8(value: String, maxBytes: Int): String {
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val builder = StringBuilder()
        var used = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val text = String(Character.toChars(codePoint))
            val encoded = text.toByteArray(Charsets.UTF_8)
            if (used + encoded.size > maxBytes) break
            builder.append(text)
            used += encoded.size
            index += Character.charCount(codePoint)
        }
        return builder.toString().ifBlank { "TRAMP server" }
    }
}

/**
 * Advertises the TRAMP network listener through Android's DNS-SD implementation.
 *
 * Registration is intentionally tied to a listener that is already bound and operational.
 * [stop] withdraws the service; a failed registration is reported and never silently retried in
 * a loop. Network changes are handled by the runtime calling [refresh].
 */
class NsdAdvertiser(
    context: Context,
    private val log: (String) -> Unit = {},
) {
    private val manager = context.applicationContext.getSystemService(NsdManager::class.java)
    private val lock = Any()
    private var desired: TrampAdvertisement? = null
    private var listener: NsdManager.RegistrationListener? = null
    private var registeredName: String? = null
    private var lastErrorMessage: String? = null

    val isRunning: Boolean
        get() = synchronized(lock) { listener != null }

    val registeredServiceName: String?
        get() = synchronized(lock) { registeredName }

    fun lastError(): String? = synchronized(lock) { lastErrorMessage }

    /** (Re-)registers [advertisement]. A previous registration is withdrawn first. */
    fun start(advertisement: TrampAdvertisement) {
        val nsd = manager
        if (nsd == null) {
            synchronized(lock) { lastErrorMessage = "DNS-SD is unavailable on this device" }
            return
        }
        synchronized(lock) {
            desired = advertisement
            lastErrorMessage = null
            unregisterLocked()
            val created = listenerFor(advertisement)
            listener = created
            registeredName = null
            val info = NsdServiceInfo().apply {
                serviceName = advertisement.serviceName
                serviceType = TrampDiscovery.SERVICE_TYPE
                port = advertisement.port
                for ((key, value) in advertisement.attributes) setAttribute(key, value)
            }
            try {
                nsd.registerService(info, TrampDiscovery.SERVICE_PROTOCOL, created)
            } catch (e: IllegalArgumentException) {
                listener = null
                lastErrorMessage = "the DNS-SD advertisement is invalid: ${e.message}"
                log(lastErrorMessage!!)
            } catch (e: SecurityException) {
                listener = null
                lastErrorMessage = "DNS-SD advertising is not permitted: ${e.message}"
                log(lastErrorMessage!!)
            }
        }
    }

    /** Withdraws the advertisement. Idempotent. */
    fun stop() {
        synchronized(lock) {
            desired = null
            unregisterLocked()
            registeredName = null
        }
    }

    /** Re-registers the current advertisement after a network/address change. */
    fun refresh() {
        val advertisement = synchronized(lock) { desired } ?: return
        start(advertisement)
    }

    private fun unregisterLocked() {
        val current = listener ?: return
        listener = null
        try {
            manager?.unregisterService(current)
        } catch (e: IllegalArgumentException) {
            lastErrorMessage = "the previous DNS-SD advertisement could not be withdrawn: ${e.message}"
            log(lastErrorMessage!!)
        }
    }

    private fun listenerFor(advertisement: TrampAdvertisement): NsdManager.RegistrationListener =
        object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                synchronized(lock) {
                    // A stop() or replacement may have raced the asynchronous callback.
                    if (desired !== advertisement || listener !== this) {
                        try {
                            manager?.unregisterService(this)
                        } catch (ignored: IllegalArgumentException) {
                            // Already withdrawn.
                        }
                        return
                    }
                    registeredName = info.serviceName
                    lastErrorMessage = null
                    // Android's registration callback does not always echo the port; the
                    // requested advertisement is the authoritative one.
                    val advertisedPort = desired?.port ?: info.port
                    log("advertising ${info.serviceName} on port $advertisedPort")
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                synchronized(lock) {
                    if (listener === this) {
                        listener = null
                        registeredName = null
                        lastErrorMessage =
                            "DNS-SD registration failed (error $errorCode); the network listener is unaffected"
                        log(lastErrorMessage!!)
                    }
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                synchronized(lock) {
                    if (listener === this) {
                        listener = null
                        registeredName = null
                    }
                }
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                synchronized(lock) {
                    if (listener === this) {
                        lastErrorMessage =
                            "DNS-SD withdrawal failed (error $errorCode); a stale advertisement may persist"
                        log(lastErrorMessage!!)
                    }
                }
            }
        }
}
