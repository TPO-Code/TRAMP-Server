package dev.tramp.service

import android.content.Context
import android.os.Build
import dev.tramp.protocol.Protocol
import java.security.SecureRandom

/**
 * The server's small, persisted configuration.
 *
 * It intentionally contains no device preferences, no saved instrument selection and no
 * per-application MIDI configuration: those belong to consuming applications.
 */
class ServerSettings(context: Context) {
    private val prefs = context.getSharedPreferences("tramp-server", Context.MODE_PRIVATE)

    /** Persistent server identity: saved device references use `(server_id, device_id)`. */
    val serverId: String
        get() = prefs.getString(KEY_SERVER_ID, null) ?: synchronized(this) {
            prefs.getString(KEY_SERVER_ID, null) ?: newServerId().also {
                prefs.edit().putString(KEY_SERVER_ID, it).apply()
            }
        }

    /**
     * Human-readable server name used in the DNS-SD advertisement and in `hello`.
     *
     * It is display information only. Server identity and credentials are always keyed on
     * [serverId]; renaming a server must not disturb an existing client trust relationship.
     */
    var serverName: String
        get() = prefs.getString(KEY_SERVER_NAME, null)
            ?: ("TRAMP on " + Build.MODEL.replace(Regex("[\\p{Cntrl}]"), "").ifBlank { "Android" })
        set(value) = prefs.edit().putString(KEY_SERVER_NAME, value.trim()).apply()

    var networkEnabled: Boolean
        get() = prefs.getBoolean(KEY_NETWORK_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_NETWORK_ENABLED, value).apply()

    /** Bluetooth Classic RFCOMM transport. */
    var bluetoothEnabled: Boolean
        get() = prefs.getBoolean(KEY_BLUETOOTH_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BLUETOOTH_ENABLED, value).apply()

    /** Native USB accessory transport. */
    var usbEnabled: Boolean
        get() = prefs.getBoolean(KEY_USB_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_USB_ENABLED, value).apply()

    /**
     * Whether the server should run at all. Set when the user starts the server and cleared when
     * they stop it; the boot receiver only starts a server that was deliberately enabled, so an
     * explicitly disabled server stays disabled across reboots.
     */
    var serverEnabled: Boolean
        get() = prefs.getBoolean(KEY_SERVER_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SERVER_ENABLED, value).apply()

    var networkPort: Int
        get() = prefs.getInt(KEY_NETWORK_PORT, Protocol.DEFAULT_TCP_PORT)
        set(value) = prefs.edit().putInt(KEY_NETWORK_PORT, value.coerceIn(1024, 65535)).apply()

    /** Development-only simulated endpoints. Off in normal production use. */
    var simulationEnabled: Boolean
        get() = prefs.getBoolean(KEY_SIMULATION, false)
        set(value) = prefs.edit().putBoolean(KEY_SIMULATION, value).apply()

    val accessToken: String
        get() = prefs.getString(KEY_TOKEN, null) ?: synchronized(this) {
            prefs.getString(KEY_TOKEN, null) ?: generateToken().also {
                prefs.edit().putString(KEY_TOKEN, it).apply()
            }
        }

    fun rotateToken(): String = synchronized(this) {
        val token = generateToken()
        prefs.edit().putString(KEY_TOKEN, token).apply()
        token
    }

    /** Authorized local packages as `package:signature-sha256`. */
    fun authorizedClients(): Set<String> =
        prefs.getStringSet(KEY_AUTHORIZED_CLIENTS, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun setAuthorizedClient(key: String, allowed: Boolean) {
        val current = authorizedClients().toMutableSet()
        if (allowed) current.add(key) else current.remove(key)
        val denied = prefs.getStringSet(KEY_DENIED_CLIENTS, emptySet()).orEmpty().toMutableSet()
        if (allowed) denied.remove(key) else denied.add(key)
        prefs.edit().putStringSet(KEY_AUTHORIZED_CLIENTS, current)
            .putStringSet(KEY_DENIED_CLIENTS, denied).apply()
    }

    fun isAuthorizedClient(key: String): Boolean = authorizedClients().contains(key)
    fun isClientDenied(key: String): Boolean = prefs.getStringSet(KEY_DENIED_CLIENTS, emptySet()).orEmpty().contains(key)

    fun observeAuthorization(onChanged: () -> Unit): java.io.Closeable {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_AUTHORIZED_CLIENTS) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return java.io.Closeable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun newServerId(): String = "server-" + generateToken().substring(0, 16)

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    companion object {
        private const val KEY_SERVER_ID = "server_id"
        private const val KEY_SERVER_NAME = "server_name"
        private const val KEY_NETWORK_ENABLED = "network_enabled"
        private const val KEY_BLUETOOTH_ENABLED = "bluetooth_enabled"
        private const val KEY_USB_ENABLED = "usb_enabled"
        private const val KEY_SERVER_ENABLED = "server_enabled"
        private const val KEY_NETWORK_PORT = "network_port"
        private const val KEY_SIMULATION = "simulation_enabled"
        private const val KEY_TOKEN = "access_token"
        private const val KEY_AUTHORIZED_CLIENTS = "authorized_clients"
        private const val KEY_DENIED_CLIENTS = "denied_clients"
    }
}
