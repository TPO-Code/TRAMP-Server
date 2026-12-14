package dev.tramp.server.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.tramp.ipc.IpcAuthorization
import dev.tramp.protocol.Protocol
import dev.tramp.service.ServerRuntime
import dev.tramp.service.TrampService

/**
 * The minimal server surface: permissions, service start/stop, network configuration, client
 * authorization and diagnostics. It deliberately offers no instrument management, device
 * preferences or MIDI editing - those belong to consuming applications.
 */
class MainActivity : Activity() {
    private lateinit var runtime: ServerRuntime
    private lateinit var statusText: TextView
    private lateinit var networkText: TextView
    private lateinit var clientsContainer: LinearLayout
    private lateinit var networkSwitch: Switch
    private lateinit var simulationSwitch: Switch
    private lateinit var portInput: EditText
    private lateinit var bluetoothSwitch: Switch
    private lateinit var usbSwitch: Switch
    private lateinit var transportText: TextView
    private lateinit var trustedContainer: LinearLayout
    private lateinit var pendingAuthText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = ServerRuntime.get(applicationContext)
        setContentView(buildUi())
        refresh()
        if (intent?.action == ACTION_REVIEW_LOCAL_ACCESS && runtime.authorisation.pendingRequests().isNotEmpty()) {
            // The intent only opens trusted UI; requests come exclusively from verified Binder calls.
            startActivity(android.content.Intent(this, AuthorisationActivity::class.java))
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (runtime.isRunning()) runtime.refreshBluetoothDiscovery()
        refresh()
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        root.addView(TextView(this).apply {
            text = "TRAMP server"
            textSize = 22f
        })
        root.addView(TextView(this).apply {
            text = "Protocol ${Protocol.SPEC_REVISION} / wire ${Protocol.WIRE_VERSION}"
        })
        statusText = TextView(this).apply { setPadding(0, 16, 0, 16) }
        root.addView(statusText)

        root.addView(buttonRow(
            button("Start") {
                if (!hasForegroundPermissions()) {
                    requestRequiredPermissions()
                    Toast.makeText(
                        this,
                        "Grant the requested permissions, then press Start again",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@button
                }
                TrampService.start(this)
                Toast.makeText(this, "Starting TRAMP", Toast.LENGTH_SHORT).show()
                refresh()
            },
            button("Stop") {
                TrampService.stop(this)
                refresh()
            },
            button("Refresh") { refresh() },
        ))
        root.addView(button("Grant MIDI/Bluetooth/notification permissions") { requestRequiredPermissions() })

        root.addView(TextView(this).apply {
            text = "Local application access"
            textSize = 18f
            setPadding(0, 24, 0, 8)
        })
        root.addView(TextView(this).apply {
            text = "Applications signed with this application's certificate are trusted automatically. " +
                "Other applications ask once. Allow access in the prompt; uncheck an application here to revoke it."
            textSize = 12f
        })
        clientsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(clientsContainer)

        root.addView(button("Review access requests") {
            startActivity(android.content.Intent(this, AuthorisationActivity::class.java))
        })

        root.addView(TextView(this).apply {
            text = "Network binding"
            textSize = 18f
            setPadding(0, 24, 0, 8)
        })
        networkSwitch = Switch(this).apply {
            text = "Enable TLS/TCP network access"
            isChecked = runtime.settings.networkEnabled
            setOnCheckedChangeListener { _, checked ->
                runtime.settings.networkEnabled = checked
                reloadNetwork()
            }
        }
        root.addView(networkSwitch)
        portInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(runtime.settings.networkPort.toString())
            hint = "port"
        }
        root.addView(portInput)
        root.addView(buttonRow(
            button("Apply port") {
                val port = portInput.text.toString().toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    Toast.makeText(this, "Port must be 1024-65535", Toast.LENGTH_SHORT).show()
                } else {
                    runtime.settings.networkPort = port
                    reloadNetwork()
                }
            },
            button("Copy connection details") { copyConnectionDetails() },
            button("Rotate token") {
                runtime.settings.rotateToken()
                reloadNetwork()
                Toast.makeText(this, "Token rotated; clients must be reconfigured", Toast.LENGTH_LONG).show()
            },
        ))
        networkText = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, 8, 0, 8)
        }
        root.addView(networkText)

        root.addView(TextView(this).apply {
            text = "Remote transports"
            textSize = 18f
            setPadding(0, 24, 0, 8)
        })
        bluetoothSwitch = Switch(this).apply {
            text = "Enable Bluetooth (RFCOMM, authenticated and encrypted link)"
            isChecked = runtime.settings.bluetoothEnabled
            setOnCheckedChangeListener { _, checked ->
                runtime.settings.bluetoothEnabled = checked
                applyTransports()
            }
        }
        root.addView(bluetoothSwitch)
        usbSwitch = Switch(this).apply {
            text = "Enable USB accessory (native desktop USB, no ADB)"
            isChecked = runtime.settings.usbEnabled
            setOnCheckedChangeListener { _, checked ->
                runtime.settings.usbEnabled = checked
                applyTransports()
            }
        }
        root.addView(usbSwitch)
        transportText = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, 8, 0, 8)
        }
        root.addView(transportText)

        root.addView(TextView(this).apply {
            text = "Authorisation requests"
            textSize = 18f
            setPadding(0, 24, 0, 8)
        })
        pendingAuthText = TextView(this).apply { setPadding(0, 0, 0, 8) }
        root.addView(pendingAuthText)
        root.addView(button("Review pending requests") {
            startActivity(
                android.content.Intent(this, AuthorisationActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        })

        root.addView(TextView(this).apply {
            text = "Trusted clients"
            textSize = 18f
            setPadding(0, 24, 0, 8)
        })
        root.addView(TextView(this).apply {
            text = "Clients the operator approved on this phone, or that enrolled with the legacy " +
                "access token. Revoking a client destroys its credential and closes its live sessions."
            textSize = 12f
        })
        trustedContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(trustedContainer)

        root.addView(TextView(this).apply {
            text = "Simulated endpoints (development)"
            textSize = 18f
            setPadding(0, 24, 0, 8)
        })
        simulationSwitch = Switch(this).apply {
            text = "Expose the deterministic simulated MIDI backend"
            isChecked = runtime.settings.simulationEnabled
            setOnCheckedChangeListener { _, checked ->
                runtime.settings.simulationEnabled = checked
                restartService()
            }
        }
        root.addView(simulationSwitch)
        root.addView(TextView(this).apply {
            text = "Simulated endpoints are for development and automated tests. " +
                "They are never exposed in normal production discovery."
            textSize = 12f
        })

        val scroll = ScrollView(this)
        scroll.addView(root)
        scroll.applySystemBarInsets()
        return scroll
    }

    private fun button(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
        }

    private fun buttonRow(vararg buttons: Button): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            buttons.forEach { addView(it) }
        }

    private fun restartService() {
        if (runtime.isRunning()) {
            TrampService.stop(this)
            TrampService.start(this)
        }
        refresh()
    }

    /**
     * Applies a network configuration change to the running server.
     *
     * Only the network listeners are rebound: the MIDI registry, local Binder sessions and active
     * MIDI resources stay alive. A full restart is reserved for changing the backend set.
     */
    private fun reloadNetwork() {
        if (runtime.isRunning()) {
            runtime.reloadNetwork()
        }
        refresh()
    }

    /**
     * Applies a transport toggle without restarting the service: enabling a transport starts its
     * listener, disabling it stops the listener and closes its sessions, and the other transports
     * keep running.
     */
    private fun applyTransports() {
        runtime.applyTransportSettings()
        refresh()
    }

    private fun refresh() {
        val status = runtime.status()
        statusText.text = if (status == null) {
            "Service is not running.\nPress Start to make TRAMP available."
        } else {
            buildString {
                appendLine("Server id: ${status.serverId}")
                appendLine("Epoch: ${runtime.epoch()}")
                appendLine("Devices: ${status.availableDevices} available / ${status.knownDevices} known")
                appendLine("Native devices open: ${status.openDevices}")
                appendLine("Clients: ${status.connections}  leases: ${status.activeLeases}")
                appendLine("Streams: ${status.activeStreams}  pending writes: ${status.pendingWrites}")
                append("Backends: ${status.backends.joinToString()}")
            }
        }
        val network = runtime.networkInfo()
        networkText.text = buildString {
            appendLine("Name: ${network.serverName}")
            appendLine("Status: " + when {
                !network.enabled -> "disabled"
                network.running -> "listening"
                else -> "enabled but not listening"
            })
            if (network.running) appendLine("Address: ${network.address}:${network.port}")
            if (network.enabled) {
                appendLine(
                    "Discovery: " + when {
                        !network.running -> "available once the listener runs"
                        network.advertised -> "advertising ${network.advertisementName ?: "as _tramp._tcp"}"
                        else -> "not advertised" +
                            (network.advertisementError?.let { " ($it)" } ?: "")
                    },
                )
            }
            appendLine("Token: ${network.token}")
            append("Certificate SHA-256: ${network.fingerprint ?: "generated when the network binding starts"}")
            if (network.error != null) append("\nError: ${network.error}")
        }
        transportText.text = buildString {
            runtime.transports().forEach { transport ->
                val state = when {
                    !transport.enabled -> "disabled"
                    transport.running -> "listening"
                    else -> "not listening"
                }
                appendLine("${transport.kind}: $state — ${transport.detail} (${transport.clients} client(s))")
                transport.error?.let { appendLine("  error: $it") }
                if (transport.kind == "usb") {
                    appendLine("  tip: native USB (AOA) and USB MIDI need opposite USB roles; a hub may not permit both")
                }
            }
        }
        if (::pendingAuthText.isInitialized) {
            val pendingEntries = runtime.authorisation.ledger.pending()
            val recent = runtime.authorisation.ledger.all().takeLast(5).reversed()
            pendingAuthText.text = if (pendingEntries.isEmpty()) {
                "No request is waiting for an answer." +
                    if (recent.isEmpty()) {
                        ""
                    } else {
                        "\nRecent: " + recent.joinToString(", ") { "${it.clientName} ${it.state.wire}" }
                    }
            } else {
                pendingEntries.joinToString("\n") {
                    "${it.clientName} over ${it.transport}" +
                        (it.identity?.let { identity -> " ($identity)" } ?: "")
                }
            }
        }
        rebuildClientList()
        rebuildTrustedClients()
    }

    private fun rebuildClientList() {
        if (!::clientsContainer.isInitialized) return
        clientsContainer.removeAllViews()
        val candidates = runtime.ipcAuthorization.candidateClients()
        if (candidates.isEmpty()) {
            clientsContainer.addView(TextView(this).apply {
                text = "No other application requests access."
                textSize = 12f
            })
            return
        }
        for (candidate in candidates) {
            val checkBox = CheckBox(this).apply {
                text = "${candidate.label} (${candidate.packageName})"
                isChecked = candidate.authorized
                setOnCheckedChangeListener { _, checked ->
                    runtime.settings.setAuthorizedClient(candidate.key, checked)
                }
            }
            clientsContainer.addView(checkBox)
        }
    }

    /** Lists the remote clients that hold a persistent credential, with a revoke action each. */
    private fun rebuildTrustedClients() {
        if (!::trustedContainer.isInitialized) return
        trustedContainer.removeAllViews()
        val clients = runtime.trustedClients()
        if (clients.isEmpty()) {
            trustedContainer.addView(TextView(this).apply {
                text = "No remote client has been authorised yet. A client appears here after " +
                    "the operator approves it, or after it enrols with the legacy access token."
                textSize = 12f
            })
            return
        }
        for (client in clients) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                text = "${client.name} (${client.clientId})\ntransports: ${client.transports.joinToString().ifEmpty { "none" }}"
                textSize = 12f
                setPadding(0, 8, 16, 8)
            })
            row.addView(button("Revoke") {
                val closed = runtime.revokeClient(client.clientId)
                Toast.makeText(
                    this,
                    "Revoked ${client.name}; $closed live session(s) closed",
                    Toast.LENGTH_SHORT,
                ).show()
                refresh()
            })
            trustedContainer.addView(row)
        }
    }

    /**
     * A `connectedDevice` foreground service needs a qualifying runtime permission. Without one
     * the platform refuses to start it, so the button asks for the permissions first.
     */
    private fun hasForegroundPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        val permissions = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(permissions.toTypedArray(), REQUEST_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            val denied = permissions.filterIndexed { index, _ ->
                grantResults.getOrNull(index) != PackageManager.PERMISSION_GRANTED
            }
            val message = if (denied.isEmpty()) {
                "All requested permissions granted"
            } else {
                "Missing permissions: ${denied.joinToString()}"
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            requestBackgroundLocationIfNeeded()
            runtime.refreshBluetoothDiscovery()
            refresh()
        } else if (requestCode == REQUEST_BACKGROUND_LOCATION) {
            runtime.refreshBluetoothDiscovery()
            refresh()
        }
    }

    /**
     * On Android 10/11, BLE scanning from a background service additionally needs background
     * location. It is requested only after fine location is granted, as Android 11 requires.
     */
    private fun requestBackgroundLocationIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        if (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED) return
        requestPermissions(
            arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            REQUEST_BACKGROUND_LOCATION,
        )
    }

    private fun copyConnectionDetails() {
        val network = runtime.networkInfo()
        val text = buildString {
            appendLine("server_id=${runtime.status()?.serverId ?: runtime.settings.serverId}")
            appendLine("server_name=${network.serverName}")
            appendLine("host=${network.address ?: "<phone LAN address>"}")
            appendLine("port=${network.port}")
            appendLine("legacy_token=${network.token}")
            append("fingerprint=${network.fingerprint ?: "<shown once the network binding starts>"}")
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("TRAMP connection", text))
        Toast.makeText(this, "Connection details copied", Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_REVIEW_LOCAL_ACCESS = "dev.tramp.action.REVIEW_LOCAL_ACCESS"
        private const val REQUEST_PERMISSIONS = 1001
        private const val REQUEST_BACKGROUND_LOCATION = 1002
    }
}
