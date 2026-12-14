package dev.tramp.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import dev.tramp.core.AuthorisationGate
import dev.tramp.core.AuthorisationLedger
import dev.tramp.core.ClientTrustStore
import dev.tramp.core.RemoteAuthenticator
import dev.tramp.core.ServerCore
import dev.tramp.core.TransportKind
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Android Open Accessory (AOA) listener: the native USB desktop transport.
 *
 * The desktop host performs the AOA handshake and the phone exposes an accessory with the
 * TRAMP manufacturer/model strings. Android delivers the attach to this listener (manifest
 * receiver plus this runtime receiver for the running service); the first attach needs the
 * platform's accessory permission dialog, which is remembered afterwards. No ADB, developer
 * mode, network or root is involved.
 */
class UsbAccessoryListener(
    private val context: Context,
    private val core: ServerCore,
    private val trust: ClientTrustStore,
    private val tokenProvider: () -> String,
    private val clockNs: () -> Long,
    private val maxFrameBytes: Int = FrameDecoder.DEFAULT_MAX_FRAME_BYTES,
    private val serverId: String = "",
    private val serverName: String = "",
    private val gate: AuthorisationGate? = null,
    private val ledger: AuthorisationLedger? = null,
    private val authorisationMs: Long = 120_000,
    private val log: (String) -> Unit = {},
) : RemoteListener {
    override val kind: TransportKind = TransportKind.USB

    private val usbManager: UsbManager? = context.getSystemService(UsbManager::class.java)

    @Volatile
    private var running = false

    @Volatile
    private var lastError: String? = null

    private val sessions = CopyOnWriteArrayList<StreamSession>()
    private var current: UsbSession? = null

    private val permissionAction = "${context.packageName}.USB_ACCESSORY_PERMISSION"

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> attach(intent)
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> detach()
                permissionAction -> {
                    val accessory = intent.usbAccessory()
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (accessory != null && granted) open(accessory) else log("USB accessory permission refused")
                }
            }
        }
    }

    override fun isRunning(): Boolean = running

    override fun clientCount(): Int = sessions.size

    override fun lastError(): String? = lastError

    fun describe(): String = when {
        running && sessions.isNotEmpty() -> "accessory attached"
        running -> "waiting for an accessory"
        else -> lastError ?: "not listening"
    }

    override fun start() {
        if (running) return
        if (usbManager == null) {
            lastError = "this device has no USB host/accessory support"
            return
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(permissionAction)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        running = true
        lastError = null
        // An accessory may already be attached when the service starts.
        usbManager.accessoryList?.forEach { accessory -> if (accessory != null) attachAccessory(accessory) }
        log("usb accessory listener started")
    }

    override fun stop() {
        if (!running) return
        running = false
        try {
            context.unregisterReceiver(receiver)
        } catch (ignored: IllegalArgumentException) {
            // Not registered.
        }
        sessions.toList().forEach { it.close("usb listener stopped") }
        sessions.clear()
        current?.close()
        current = null
    }

    private fun attach(intent: Intent) {
        val accessory = intent.usbAccessory() ?: return
        attachAccessory(accessory)
    }

    private fun detach() {
        current?.close()
        current = null
        log("usb accessory detached")
    }

    private fun Intent.usbAccessory(): UsbAccessory? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }

    private fun attachAccessory(accessory: UsbAccessory) {
        if (current != null) return
        val manager = usbManager ?: return
        if (manager.hasPermission(accessory)) {
            open(accessory)
            return
        }
        val flags = PendingIntent.FLAG_MUTABLE
        val requestFlags = flags or PendingIntent.FLAG_UPDATE_CURRENT
        val intent = Intent(permissionAction).setPackage(context.packageName)
        val pending = PendingIntent.getBroadcast(context, 0, intent, requestFlags)
        manager.requestPermission(accessory, pending)
        log("requested USB accessory permission")
    }

    private fun open(accessory: UsbAccessory) {
        val manager = usbManager ?: return
        val descriptor = manager.openAccessory(accessory)
        if (descriptor == null) {
            lastError = "the USB accessory could not be opened"
            log(lastError!!)
            return
        }
        val identity = listOfNotNull(accessory.manufacturer, accessory.model, accessory.serial)
            .joinToString(" ")
            .ifEmpty { "TRAMP accessory" }
        val authenticator = RemoteAuthenticator(
            trust = trust,
            accessToken = tokenProvider(),
            transport = TransportKind.USB,
            transportIdentity = identity,
            clockNs = clockNs,
            log = { message -> log(message) },
            serverId = serverId,
            serverName = serverName,
            gate = gate,
            ledger = ledger,
            authorisationMs = authorisationMs,
        )
        val session = UsbSession(descriptor, accessory)
        val stream = StreamSession(
            core = core,
            transport = TransportKind.USB,
            clientName = "usb:$identity",
            identity = identity,
            authenticator = authenticator,
            input = FileInputStream(descriptor.fileDescriptor),
            output = FileOutputStream(descriptor.fileDescriptor),
            link = session,
            maxFrameBytes = maxFrameBytes,
            log = log,
        )
        current = session
        sessions.add(stream)
        if (!stream.start()) {
            sessions.remove(stream)
            session.close()
            current = null
            return
        }
        log("usb accessory session opened ($identity)")
    }

    /** Closes the accessory descriptor exactly once; the streams share its file descriptor. */
    private class UsbSession(
        private val descriptor: android.os.ParcelFileDescriptor,
        private val accessory: UsbAccessory,
    ) : java.io.Closeable {
        @Volatile
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            try {
                descriptor.close()
            } catch (ignored: IOException) {
                // The accessory is already gone.
            }
        }

        override fun toString(): String = accessory.model ?: "accessory"
    }
}
