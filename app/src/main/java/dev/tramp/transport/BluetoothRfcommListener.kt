package dev.tramp.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import dev.tramp.core.AuthorisationGate
import dev.tramp.core.AuthorisationLedger
import dev.tramp.core.ClientTrustStore
import dev.tramp.core.RemoteAuthenticator
import dev.tramp.core.ServerCore
import dev.tramp.core.TransportKind
import dev.tramp.protocol.BluetoothTransport
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Bluetooth Classic RFCOMM listener.
 *
 * `listenUsingRfcommWithServiceRecord` publishes an SDP record for [serviceUuid] with the
 * platform-assigned channel and creates an *authenticated, encrypted* RFCOMM server socket, so
 * the link itself is protected by the Bluetooth pairing. Application authorisation is separate
 * and still mandatory: every session authenticates through [RemoteAuthenticator].
 */
class BluetoothRfcommListener(
    private val core: ServerCore,
    private val adapterProvider: () -> BluetoothAdapter?,
    private val trust: ClientTrustStore,
    private val tokenProvider: () -> String,
    private val clockNs: () -> Long,
    private val serviceUuid: UUID = UUID.fromString(BluetoothTransport.SERVICE_UUID),
    private val serviceName: String = BluetoothTransport.SERVICE_NAME,
    private val maxFrameBytes: Int = FrameDecoder.DEFAULT_MAX_FRAME_BYTES,
    private val serverId: String = "",
    private val serverName: String = "",
    private val gate: AuthorisationGate? = null,
    private val ledger: AuthorisationLedger? = null,
    private val authorisationMs: Long = 120_000,
    private val log: (String) -> Unit = {},
) : RemoteListener {
    override val kind: TransportKind = TransportKind.BLUETOOTH

    private var serverSocket: BluetoothServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var lastError: String? = null

    private val sessions = CopyOnWriteArrayList<StreamSession>()

    override fun isRunning(): Boolean = running

    override fun clientCount(): Int = sessions.size

    override fun lastError(): String? = lastError

    fun describe(): String =
        if (running) "RFCOMM service ${BluetoothTransport.SERVICE_UUID}" else lastError ?: "not listening"

    @SuppressLint("MissingPermission") // The service checks BLUETOOTH_CONNECT before starting.
    override fun start() {
        if (running) return
        val adapter = adapterProvider()
        if (adapter == null) {
            lastError = "this device has no Bluetooth adapter"
            return
        }
        if (!adapter.isEnabled) {
            lastError = "Bluetooth is turned off"
            return
        }
        val socket = try {
            // The secure variant: the platform requires an authenticated, encrypted link.
            adapter.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
        } catch (e: SecurityException) {
            lastError = "BLUETOOTH_CONNECT permission is missing"
            log("bluetooth listener refused: ${e.message}")
            return
        } catch (e: IOException) {
            lastError = "the RFCOMM listener could not start: ${e.message}"
            return
        }
        serverSocket = socket
        running = true
        lastError = null
        acceptThread = thread(name = "tramp-bt-accept", isDaemon = true) { acceptLoop(socket) }
        log("bluetooth RFCOMM listening as ${BluetoothTransport.SERVICE_UUID}")
    }

    override fun stop() {
        if (!running && serverSocket == null) return
        running = false
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            log("closing the RFCOMM listener failed: ${e.message}")
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        sessions.toList().forEach { it.close("bluetooth listener stopped") }
        sessions.clear()
    }

    private fun acceptLoop(socket: BluetoothServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running) {
                    lastError = "the RFCOMM listener stopped accepting: ${e.message}"
                    log("bluetooth accept failed: ${e.message}")
                }
                break
            }
            if (client == null) continue
            try {
                accept(client)
            } catch (e: IOException) {
                log("bluetooth session setup failed: ${e.message}")
                try {
                    client.close()
                } catch (ignored: IOException) {
                    // Already closed.
                }
            } catch (e: SecurityException) {
                log("bluetooth session refused by the platform: ${e.message}")
                try {
                    client.close()
                } catch (ignored: IOException) {
                    // Already closed.
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun accept(socket: android.bluetooth.BluetoothSocket) {
        val device: BluetoothDevice = socket.remoteDevice
        val address = try {
            device.address
        } catch (e: SecurityException) {
            null
        }
        val name = try {
            device.name ?: address ?: "bluetooth client"
        } catch (e: SecurityException) {
            address ?: "bluetooth client"
        }
        val authenticator = RemoteAuthenticator(
            trust = trust,
            accessToken = tokenProvider(),
            transport = TransportKind.BLUETOOTH,
            transportIdentity = address,
            clockNs = clockNs,
            log = { message -> log(message) },
            serverId = serverId,
            serverName = serverName,
            gate = gate,
            ledger = ledger,
            authorisationMs = authorisationMs,
        )
        val session = StreamSession(
            core = core,
            transport = TransportKind.BLUETOOTH,
            clientName = "bluetooth:$name",
            identity = address,
            authenticator = authenticator,
            input = socket.inputStream,
            output = socket.outputStream,
            link = socket,
            maxFrameBytes = maxFrameBytes,
            log = log,
        )
        sessions.add(session)
        if (!session.start()) {
            sessions.remove(session)
            return
        }
        log("bluetooth client accepted from ${address ?: "unknown address"}")
    }
}
