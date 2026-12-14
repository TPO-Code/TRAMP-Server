package dev.tramp.service

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import dev.tramp.backend.AndroidMidiBackend
import dev.tramp.backend.KnownBluetoothMidiIdentity
import dev.tramp.backend.MidiBackend
import dev.tramp.backend.SimulatedBackend
import dev.tramp.core.ClientTrustStore
import dev.tramp.core.CoreSettings
import dev.tramp.core.CoreStatus
import dev.tramp.core.ServerCore
import dev.tramp.core.SystemClock
import dev.tramp.core.TrustedClient
import dev.tramp.core.singleThreadExecutor
import dev.tramp.ipc.IpcAuthorization
import dev.tramp.protocol.IdentityScope
import dev.tramp.transport.BluetoothRfcommListener
import dev.tramp.transport.GeneratedCertificate
import dev.tramp.transport.NsdAdvertiser
import dev.tramp.transport.TcpServer
import dev.tramp.transport.Tls
import dev.tramp.transport.TrampDiscovery
import dev.tramp.transport.UsbAccessoryListener
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Owns the one server core of this application, its backends, its transport listeners and the
 * periodic expiry tick.
 *
 * Transport listeners are interchangeable adapters: each one owns a platform link and framing and
 * hands sessions to the same core, so registry, leases and routing are shared. The runtime is the
 * only component that decides which listeners run, based on the persisted configuration and on
 * Bluetooth availability.
 *
 * Starting the runtime never connects to a MIDI device: backends register themselves and begin
 * discovery; hardware is opened exclusively on client demand.
 */
class ServerRuntime private constructor(context: Context) {
    private val appContext: Context = context.applicationContext
    val settings = ServerSettings(appContext)
    val ipcAuthorization = IpcAuthorization(appContext, settings)
    val trust: ClientTrustStore = FileClientTrustStore(appContext)
    /** Presents interactive authorisation requests and records their lifecycle states. */
    val authorisation = RemoteAuthorisationManager.get(appContext)
    val localAuthorisation = dev.tramp.ipc.LocalAuthorisationRequests(
        authorisation, ipcAuthorization::candidatesForUid, ipcAuthorization::ownsKey,
        { key -> settings.setAuthorizedClient(key, true) },
        { key -> settings.setAuthorizedClient(key, false) }, settings::isClientDenied,
        { settings.serverId }, { settings.serverName },
    )
    /** Remembered hardware identities; survives restarts, updates and reboots. */
    private val identityStore: FileIdentityPersistence by lazy { FileIdentityPersistence.default(appContext) }

    private var core: ServerCore? = null
    private var executor: ExecutorService? = null
    private var ticker: ScheduledExecutorService? = null
    /** One listener per site-local address, so a hotspot and a LAN interface both work. */
    private val networkServers = LinkedHashMap<String, TcpServer>()
    private var bluetoothServer: BluetoothRfcommListener? = null
    private var usbServer: UsbAccessoryListener? = null
    private var identity: GeneratedCertificate? = null
    private var androidBackend: AndroidMidiBackend? = null
    private var simulatedBackend: SimulatedBackend? = null
    private var adapterReceiver: BroadcastReceiver? = null
    private var advertiser: NsdAdvertiser? = null
    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkRefresh: ScheduledExecutorService? = null
    private var networkAddress: String? = null
    private var epoch: String = ""
    private var lastError: String? = null

    data class NetworkInfo(
        val enabled: Boolean,
        val running: Boolean,
        val address: String?,
        val port: Int,
        val token: String,
        val fingerprint: String?,
        val error: String?,
        val serverName: String,
        val advertised: Boolean,
        val advertisementName: String?,
        val advertisementError: String?,
    )

    /** One row of the transport table shown by the configuration interface. */
    data class TransportInfo(
        val kind: String,
        val enabled: Boolean,
        val running: Boolean,
        val detail: String,
        val clients: Int,
        val error: String?,
    )

    @Synchronized
    fun start() {
        if (core != null) return
        lastError = null
        val clock = SystemClock()
        val backends = ArrayList<MidiBackend>()
        val native = AndroidMidiBackend(
            context = appContext,
            log = { message -> Log.d(TAG, message) },
            knownBluetoothIdentities = { knownBluetoothMidiIdentities() },
        )
        androidBackend = native
        backends.add(native)
        if (settings.simulationEnabled) {
            val simulated = SimulatedBackend(clock)
            simulatedBackend = simulated
            backends.add(simulated)
        }
        val coreExecutor = singleThreadExecutor()
        executor = coreExecutor
        epoch = "epoch-" + UUID.randomUUID().toString().substring(0, 12)
        val server = ServerCore(
            backends = backends,
            clock = clock,
            settings = CoreSettings(
                serverId = settings.serverId,
                serverName = settings.serverName,
                epoch = epoch,
                tickIntervalMs = 250,
                transports = enabledTransportKinds(),
            ),
            executor = coreExecutor,
            log = { message -> Log.d(TAG, message) },
            identityPersistence = identityStore,
        )
        core = server
        server.start()
        if (settings.simulationEnabled) {
            simulatedBackend?.let { simulated ->
                SimulatedBackend.standardTopology().forEach { simulated.addDevice(it) }
            }
        }
        val tick = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "tramp-tick").apply { isDaemon = true }
        }
        ticker = tick
        tick.scheduleWithFixedDelay(
            {
                try {
                    server.tick()
                } catch (e: Throwable) {
                    Log.w(TAG, "expiry tick failed: ${e.message}")
                }
            },
            250,
            250,
            TimeUnit.MILLISECONDS,
        )
        advertiser = NsdAdvertiser(appContext) { message -> Log.d(TAG, message) }
        startEnabledTransports()
        registerNetworkMonitoring()
        registerAdapterReceiver()
        Log.i(TAG, "server ${server.status().serverId} started (epoch $epoch)")
    }

    @Synchronized
    fun stop() {
        unregisterAdapterReceiver()
        unregisterNetworkMonitoring()
        stopNetwork()
        stopBluetooth()
        stopUsb()
        advertiser = null
        ticker?.shutdownNow()
        ticker = null
        core?.stop()
        core = null
        executor?.shutdownNow()
        executor = null
        simulatedBackend = null
        androidBackend = null
        Log.i(TAG, "server stopped")
    }

    /**
     * Applies the persisted transport configuration to the running server: enabling a transport
     * starts its listener, disabling it stops the listener and closes its sessions. The core keeps
     * running, so clients on other transports are unaffected.
     */
    @Synchronized
    fun applyTransportSettings() {
        val server = core ?: return
        if (settings.networkEnabled) startNetwork(server) else stopNetwork()
        if (settings.bluetoothEnabled) startBluetooth(server) else stopBluetooth()
        if (settings.usbEnabled) startUsb(server) else stopUsb()
        server.setEnabledTransports(enabledTransportKinds())
    }

    /**
     * Rebinds only the network listeners after a network configuration change.
     *
     * The core keeps running, so the MIDI registry, local Binder sessions and active MIDI
     * resources are untouched. Only remote network sessions of this listener are closed; their
     * clients reconnect explicitly.
     */
    @Synchronized
    fun reloadNetwork() {
        val server = core ?: return
        lastError = null
        stopNetwork()
        if (settings.networkEnabled) startNetwork(server)
        server.setEnabledTransports(enabledTransportKinds())
    }

    private fun enabledTransportKinds(): List<String> = buildList {
        if (settings.networkEnabled) add("network")
        if (settings.bluetoothEnabled) add("bluetooth")
        if (settings.usbEnabled) add("usb")
    }

    private fun startEnabledTransports() {
        val server = core ?: return
        if (settings.networkEnabled) startNetwork(server)
        if (settings.bluetoothEnabled) startBluetooth(server)
        if (settings.usbEnabled) startUsb(server)
    }

    private fun startNetwork(server: ServerCore) {
        if (networkServers.values.any { it.isRunning() }) return
        val candidates = LanAddress.candidates()
        if (candidates.isEmpty()) {
            lastError = "no LAN IPv4 address is available; connect to Wi-Fi to enable the network binding"
            return
        }
        val certificate = TlsIdentityStore.loadOrCreate(appContext)
        identity = certificate
        val context = Tls.serverContext(certificate)
        var listening: TcpServer? = null
        for (candidate in candidates.take(MAX_NETWORK_LISTENERS)) {
            val tcp = TcpServer(
                core = server,
                sslContext = context,
                tokenProvider = { settings.accessToken },
                trust = trust,
                clockNs = { System.nanoTime() },
                configuredPort = settings.networkPort,
                bindAddress = candidate.address,
                serverId = settings.serverId,
                serverName = settings.serverName,
                gate = authorisation,
                ledger = authorisation.ledger,
                channelBinding = certificate.fingerprintSha256,
                authorisationMs = AUTHORISATION_TIMEOUT_MS,
                log = { message -> Log.d(TAG, message) },
            )
            tcp.start()
            if (tcp.isRunning()) {
                networkServers[candidate.hostAddress] = tcp
                if (listening == null) listening = tcp
                Log.i(TAG, "network listener bound to ${candidate.hostAddress} (${candidate.interfaceName})")
            }
        }
        val primary = listening
        if (primary != null && primary.port > 0) {
            lastError = null
            networkAddress = candidates.firstOrNull { networkServers.containsKey(it.hostAddress) }?.hostAddress
            advertiser?.start(
                TrampDiscovery.build(
                    serverId = settings.serverId,
                    serverName = settings.serverName,
                    port = primary.port,
                    wireVersions = listOf(1 to 0),
                    fingerprintSha256 = certificate.fingerprintSha256,
                ),
            )
        } else {
            lastError = "the network listener could not bind port ${settings.networkPort}"
        }
    }

    private fun stopNetwork() {
        advertiser?.stop()
        networkAddress = null
        networkServers.values.forEach { it.stop() }
        networkServers.clear()
    }

    /**
     * Re-registers the DNS-SD advertisement and rebinds the network listener when the LAN address
     * changes (Wi-Fi reconnect, DHCP lease change, hotspot switch).
     *
     * A rebind closes only the network listener's sessions; clients on Bluetooth and USB are
     * unaffected, and a network client reconnects explicitly.
     */
    private fun registerNetworkMonitoring() {
        if (networkCallback != null) return
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "tramp-network").apply { isDaemon = true }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkRefresh()
            override fun onLost(network: Network) = scheduleNetworkRefresh()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) =
                scheduleNetworkRefresh()

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) = scheduleNetworkRefresh()

            private fun scheduleNetworkRefresh() {
                try {
                    scheduler.schedule(
                        {
                            try {
                                onNetworkChanged()
                            } catch (e: Throwable) {
                                Log.w(TAG, "network refresh failed: ${e.message}")
                            }
                        },
                        500,
                        TimeUnit.MILLISECONDS,
                    )
                } catch (ignored: java.util.concurrent.RejectedExecutionException) {
                    // The runtime is stopping.
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        try {
            manager.registerNetworkCallback(request, callback)
            connectivity = manager
            networkCallback = callback
            networkRefresh = scheduler
        } catch (e: SecurityException) {
            scheduler.shutdownNow()
            Log.w(TAG, "network change monitoring is not permitted: ${e.message}")
        } catch (e: IllegalArgumentException) {
            scheduler.shutdownNow()
            Log.w(TAG, "network change monitoring is unavailable: ${e.message}")
        }
    }

    private fun unregisterNetworkMonitoring() {
        val callback = networkCallback
        networkCallback = null
        if (callback != null) {
            try {
                connectivity?.unregisterNetworkCallback(callback)
            } catch (ignored: IllegalArgumentException) {
                // Not registered.
            }
        }
        connectivity = null
        networkRefresh?.shutdownNow()
        networkRefresh = null
    }

    @Synchronized
    private fun onNetworkChanged() {
        val server = core ?: return
        if (!settings.networkEnabled) return
        val candidates = LanAddress.candidates()
        if (candidates.isEmpty()) {
            if (networkServers.isNotEmpty()) {
                stopNetwork()
                lastError =
                    "the LAN address disappeared; the network binding is disabled until an address returns"
            }
            return
        }
        val running = networkServers.values.any { it.isRunning() }
        if (running && !currentCandidatesMatch(candidates)) {
            stopNetwork()
            startNetwork(server)
            return
        }
        if (running) {
            advertiser?.refresh()
        } else {
            startNetwork(server)
        }
    }

    /** True when every bound listener's address is still present and no new candidate exists. */
    private fun currentCandidatesMatch(candidates: List<LanAddress.Candidate> = LanAddress.candidates()): Boolean {
        val bound = networkServers.keys
        if (bound.isEmpty()) return false
        val expected = candidates.take(MAX_NETWORK_LISTENERS).map { it.hostAddress }.toSet()
        return bound == expected
    }

    private fun startBluetooth(server: ServerCore) {
        if (bluetoothServer?.isRunning() == true) return
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        val listener = BluetoothRfcommListener(
            core = server,
            adapterProvider = { manager?.adapter },
            trust = trust,
            tokenProvider = { settings.accessToken },
            clockNs = { System.nanoTime() },
            serverId = settings.serverId,
            serverName = settings.serverName,
            gate = authorisation,
            ledger = authorisation.ledger,
            log = { message -> Log.d(TAG, message) },
        )
        bluetoothServer = listener
        listener.start()
    }

    private fun stopBluetooth() {
        bluetoothServer?.stop()
        bluetoothServer = null
    }

    private fun startUsb(server: ServerCore) {
        if (usbServer?.isRunning() == true) return
        val listener = UsbAccessoryListener(
            context = appContext,
            core = server,
            trust = trust,
            tokenProvider = { settings.accessToken },
            clockNs = { System.nanoTime() },
            serverId = settings.serverId,
            serverName = settings.serverName,
            gate = authorisation,
            ledger = authorisation.ledger,
            log = { message -> Log.d(TAG, message) },
        )
        usbServer = listener
        listener.start()
    }

    private fun stopUsb() {
        usbServer?.stop()
        usbServer = null
    }

    /** Restarts the Bluetooth listener when the adapter is switched on or off. */
    private fun registerAdapterReceiver() {
        if (adapterReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> onAdapterStateChanged(true)
                    BluetoothAdapter.STATE_OFF -> onAdapterStateChanged(false)
                }
            }
        }
        adapterReceiver = receiver
        appContext.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    private fun unregisterAdapterReceiver() {
        val receiver = adapterReceiver ?: return
        adapterReceiver = null
        try {
            appContext.unregisterReceiver(receiver)
        } catch (ignored: IllegalArgumentException) {
            // Not registered.
        }
    }

    @Synchronized
    fun onAdapterStateChanged(available: Boolean) {
        val server = core ?: return
        if (!settings.bluetoothEnabled) return
        if (available) {
            startBluetooth(server)
        } else {
            stopBluetooth()
            lastError = null
            // Keep a listener object so the UI reports "Bluetooth is turned off" until it returns.
            bluetoothServer = BluetoothRfcommListener(
                core = server,
                adapterProvider = { null },
                trust = trust,
                tokenProvider = { settings.accessToken },
                clockNs = { System.nanoTime() },
                log = { message -> Log.d(TAG, message) },
            ).also { it.start() }
        }
    }

    @Synchronized
    fun serverCore(): ServerCore? = core

    /**
     * Re-evaluates Bluetooth permissions and adapter state after a runtime permission decision
     * or when the configuration activity resumes. Safe when the server is not running.
     */
    @Synchronized
    fun refreshBluetoothDiscovery() {
        androidBackend?.onPermissionsChanged()
    }

    /** Persisted stable Bluetooth MIDI identities used for event-driven reconnection. */
    private fun knownBluetoothMidiIdentities(): List<KnownBluetoothMidiIdentity> {
        val stored = try {
            identityStore.load()
        } catch (e: Throwable) {
            Log.w(TAG, "identity store could not be read for Bluetooth reconciliation: ${e.message}")
            return emptyList()
        }
        return stored
            .filter { record ->
                record.scope == IdentityScope.BLUETOOTH &&
                    record.stable &&
                    record.key.startsWith("bt:")
            }
            .map { record -> KnownBluetoothMidiIdentity(record.key, record.remembered) }
    }

    @Synchronized
    fun status(): CoreStatus? = core?.status()

    @Synchronized
    fun isRunning(): Boolean = core != null

    @Synchronized
    fun epoch(): String = epoch

    @Synchronized
    fun networkInfo(): NetworkInfo {
        val tcp = networkServers.values.firstOrNull { it.isRunning() }
        val address = tcp?.address?.hostAddress
        return NetworkInfo(
            enabled = settings.networkEnabled,
            running = tcp != null && tcp.isRunning(),
            address = address,
            port = if (tcp != null && tcp.isRunning()) tcp.port else settings.networkPort,
            token = settings.accessToken,
            fingerprint = identity?.fingerprintSha256,
            error = lastError ?: tcp?.lastError(),
            serverName = settings.serverName,
            advertised = advertiser?.isRunning == true,
            advertisementName = advertiser?.registeredServiceName,
            advertisementError = advertiser?.lastError(),
        )
    }

    @Synchronized
    fun networkClients(): Int = networkServers.values.sumOf { it.clientCount() }

    @Synchronized
    fun transports(): List<TransportInfo> = listOf(
        TransportInfo(
            kind = "network",
            enabled = settings.networkEnabled,
            running = networkServers.values.any { it.isRunning() },
            detail = networkServers.values.filter { it.isRunning() }.joinToString(", ") { tcp ->
                "TLS/TCP ${tcp.address?.hostAddress ?: "?"}:${tcp.port}"
            }.ifEmpty { "port ${settings.networkPort}" } +
                if (advertiser?.isRunning == true) " · advertised" else " · not advertised",
            clients = networkServers.values.sumOf { it.clientCount() },
            error = networkServers.values.firstNotNullOfOrNull { it.lastError() } ?: lastError,
        ),
        TransportInfo(
            kind = "bluetooth",
            enabled = settings.bluetoothEnabled,
            running = bluetoothServer?.isRunning() == true,
            detail = bluetoothServer?.describe() ?: "not started",
            clients = bluetoothServer?.clientCount() ?: 0,
            error = bluetoothServer?.lastError(),
        ),
        TransportInfo(
            kind = "usb",
            enabled = settings.usbEnabled,
            running = usbServer?.isRunning() == true,
            detail = usbServer?.describe() ?: "not started",
            clients = usbServer?.clientCount() ?: 0,
            error = usbServer?.lastError(),
        ),
    )

    @Synchronized
    fun trustedClients(): List<TrustedClient> = trust.all()

    /** Revokes a trusted client: its credential is destroyed and its live sessions are closed. */
    @Synchronized
    fun revokeClient(clientId: String): Int {
        trust.remove(clientId)
        return core?.revokeClient(clientId) ?: 0
    }

    companion object {
        private const val TAG = "TrampServer"

        /** Interactive authorisation deadline, re-exported to every transport adapter. */
        const val AUTHORISATION_TIMEOUT_MS = 120_000L

        /** Bounded number of address-specific network listeners (hotspot plus LAN). */
        private const val MAX_NETWORK_LISTENERS = 3

        @Volatile
        private var instance: ServerRuntime? = null

        fun get(context: Context): ServerRuntime =
            instance ?: synchronized(this) {
                instance ?: ServerRuntime(context).also { instance = it }
            }
    }
}
