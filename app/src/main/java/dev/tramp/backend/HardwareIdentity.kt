package dev.tramp.backend

import dev.tramp.protocol.IdentityScope
import java.security.MessageDigest

/**
 * Derives persistent hardware identities from reliable native descriptors only.
 *
 * Nothing here touches Android APIs, a USB file descriptor or a native MIDI port: it is pure
 * derivation so it can be unit tested and so discovery can never acquire hardware. Keys never
 * contain a transient Android MIDI id, a USB bus address, an ALSA device number or a raw serial.
 */
object HardwareIdentity {
    /**
     * The persistent identity of a USB MIDI endpoint.
     *
     * With a usable serial the key is serial-scoped and identifies one physical unit. Without one
     * it is model-scoped (`usb:0499:160f` for the Yamaha P-45) and two identical instruments share
     * it, which is intended: replacing one P-45 with another must not lose the configuration.
     */
    fun usb(
        vendorId: Int?,
        productId: Int?,
        serial: String?,
        manufacturer: String?,
        model: String?,
    ): BackendIdentity {
        val vendor = vendorId?.takeIf { it in 0..0xFFFF }
        val product = productId?.takeIf { it in 0..0xFFFF }
        val usableSerial = usableSerial(serial)
        if (vendor != null && product != null) {
            val base = "usb:%04x:%04x".format(vendor, product)
            return if (usableSerial != null) {
                BackendIdentity(
                    key = "$base:${serialToken(usableSerial)}",
                    scope = IdentityScope.SERIAL,
                    stable = true,
                    vendorId = vendor,
                    productId = product,
                    serialPresent = true,
                    manufacturer = manufacturer,
                    model = model,
                )
            } else {
                BackendIdentity(
                    key = base,
                    scope = IdentityScope.MODEL,
                    stable = true,
                    vendorId = vendor,
                    productId = product,
                    serialPresent = false,
                    manufacturer = manufacturer,
                    model = model,
                )
            }
        }
        // No vendor/product identifiers: fall back to model strings if they are stable enough to
        // recognise the hardware later. This is still model scope, never unit identity.
        val descriptor = listOfNotNull(manufacturer, model).joinToString("/").trim()
        if (descriptor.isNotEmpty()) {
            return BackendIdentity(
                key = "usb:m:${digest(descriptor).take(16)}",
                scope = IdentityScope.MODEL,
                stable = true,
                serialPresent = false,
                manufacturer = manufacturer,
                model = model,
            )
        }
        return BackendIdentity(
            key = "usb:unknown",
            scope = IdentityScope.ENDPOINT,
            stable = false,
            manufacturer = manufacturer,
            model = model,
        )
    }

    /**
     * The persistent identity of a Bluetooth MIDI peripheral.
     *
     * The link address is used, never the transient Android MIDI id. A random, non-bonded address
     * may rotate; the caller reports that as uncertainty rather than pretending the key is unit
     * identity.
     */
    fun bluetooth(address: String?, bonded: Boolean, name: String?): BackendIdentity {
        val usable = address?.trim()?.lowercase()?.takeIf { isUsableBluetoothAddress(it) }
            ?: return BackendIdentity(
                key = "bt:unknown:${digest(listOfNotNull(name, address).joinToString("/")).take(16)}",
                scope = IdentityScope.ENDPOINT,
                stable = false,
                model = name,
            )
        return BackendIdentity(
            key = "bt:$usable",
            scope = IdentityScope.BLUETOOTH,
            stable = bonded,
            model = name,
        )
    }

    /** A platform virtual endpoint whose own name is its only stable descriptor. */
    fun virtual(name: String?): BackendIdentity {
        val usable = name?.trim().orEmpty()
        return BackendIdentity(
            key = "virtual:${digest(usable).take(16)}",
            scope = IdentityScope.VIRTUAL,
            stable = usable.isNotEmpty(),
            model = name,
        )
    }

    /** Current-connection-only identity. Never persisted; the caller reports `stable=false`. */
    fun endpoint(descriptor: String): BackendIdentity = BackendIdentity(
        key = "endpoint:${digest(descriptor).take(16)}",
        scope = IdentityScope.ENDPOINT,
        stable = false,
    )

    /** A short, lower-case hexadecimal digest used as an opaque serial token. */
    fun serialToken(serial: String): String = digest(serial).take(16)

    /**
     * Returns the advertised serial when it is genuinely usable, or null.
     *
     * Android and some USB descriptors expose empty, all-zero or placeholder serials. Treating
     * those as identity would make every such unit share one "unique" key, so they are rejected.
     */
    fun usableSerial(serial: String?): String? {
        val value = serial?.trim() ?: return null
        if (value.isEmpty()) return null
        if (value.length > 128) return null
        if (value.all { it == '0' }) return null
        if (value.equals("none", ignoreCase = true)) return null
        if (value.equals("null", ignoreCase = true)) return null
        if (value.equals("unknown", ignoreCase = true)) return null
        return value
    }

    private fun isUsableBluetoothAddress(address: String): Boolean {
        if (!Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$").matches(address)) return false
        return address != "00:00:00:00:00:00" && address != "02:00:00:00:00:00"
    }

    private fun digest(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02x".format(b.toInt() and 0xFF))
        return sb.toString()
    }
}

/** The identity a backend observed for one native endpoint. */
data class BackendIdentity(
    val key: String,
    val scope: IdentityScope,
    val stable: Boolean,
    val vendorId: Int? = null,
    val productId: Int? = null,
    val serialPresent: Boolean = false,
    val manufacturer: String? = null,
    val model: String? = null,
) {
    companion object {
        /** Fallback used when a backend does not report identity yet. */
        fun ephemeral(endpointId: String): BackendIdentity =
            HardwareIdentity.endpoint(endpointId)
    }
}
