package dev.tramp.backend

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiDeviceStatus
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import dev.tramp.protocol.Availability
import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Format
import dev.tramp.protocol.IdentityStability
import dev.tramp.protocol.IdentityScope
import dev.tramp.protocol.MetadataState
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.NativeConnection
import dev.tramp.protocol.Payload
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.Ump
import java.io.ByteArrayOutputStream
import java.util.UUID

private val BLE_MIDI_SERVICE_UUID: UUID = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")

/**
 * The Android MIDI backend.
 *
 * Discovery uses `MidiManager`'s device callbacks, Android Bluetooth adapter/ACL events and a
 * filtered low-power Bluetooth LE scan for the standard BLE MIDI service UUID. USB and other
 * native endpoints are only opened on client demand, while a confirmed BLE MIDI peripheral is
 * registered through `MidiManager.openBluetoothDevice()` and its `MidiDevice` handle is retained
 * independently of client port leases so the device stays visible to the Android MIDI subsystem.
 * It exposes the platform's byte-stream and UMP transports as distinct endpoints and reports
 * unknown metadata honestly.
 */
class AndroidMidiBackend(
    private val context: Context,
    private val log: (String) -> Unit = { message -> Log.d(TAG, message) },
    private val knownBluetoothIdentities: () -> List<KnownBluetoothMidiIdentity> = { emptyList() },
) : MidiBackend {
    override val id: String = "android-midi"
    override val displayName: String = "Android native MIDI"

    override val supportedFormats: Set<Format>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setOf(Format.MIDI1_BYTES, Format.UMP)
        } else {
            setOf(Format.MIDI1_BYTES)
        }

    private val midiManager: MidiManager? =
        context.getSystemService(Context.MIDI_SERVICE) as? MidiManager
    private val handler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    private var listener: BackendListener? = null
    private val devices = LinkedHashMap<String, MidiDeviceInfo>()
    private val formats = HashMap<String, Format>()
    private val openHandles = HashMap<String, AndroidDeviceHandle>()
    private val peerByMidiInfoId = HashMap<Int, BluetoothMidiPeer>()
    private val peerByEndpointId = HashMap<String, BluetoothMidiPeer>()
    private val announcedBluetoothEndpoints = HashSet<String>()
    private val advertisedLogged = HashSet<String>()
    private var scanner: BleMidiScanner? = null
    private var adapterReceiver: BroadcastReceiver? = null
    private var deviceReceiver: BroadcastReceiver? = null
    private var started = false
    private var stopping = false
    private var adapterAvailable = false
    private var permissionWarningLogged = false
    private var backgroundLocationWarningLogged = false
    private val rescanRunnables = ArrayList<Runnable>()

    private val scheduler = object : BluetoothMidiScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): BluetoothMidiTask {
            val runnable = Runnable { task() }
            handler.postDelayed(runnable, delayMs)
            return object : BluetoothMidiTask {
                override fun cancel() {
                    handler.removeCallbacks(runnable)
                }
            }
        }
    }

    private val registrationBridge = object : BluetoothMidiRegistrationBridge<MidiDevice> {
        override fun open(
            peer: BluetoothMidiPeer,
            kind: BluetoothMidiOpenKind,
            callback: (BluetoothMidiOpenOutcome<MidiDevice>) -> Unit,
        ) {
            requestNativeOpen(peer, kind, callback)
        }

        override fun close(resource: MidiDevice, reason: String) {
            try {
                resource.close()
            } catch (e: Throwable) {
                log("closing retained Bluetooth MIDI MidiDevice failed: ${e.message}")
            }
        }
    }

    private val registrationListener = object : BluetoothMidiRegistrationListener<MidiDevice> {
        override fun onRegistrationAvailable(peer: BluetoothMidiPeer, resource: MidiDevice, adopted: Boolean) {
            handleRegistrationAvailable(peer, resource, adopted)
        }

        override fun onRegistrationReleased(peer: BluetoothMidiPeer, resource: MidiDevice, reason: String) {
            handleRegistrationReleased(peer, reason)
        }
    }

    private val registrations = BluetoothMidiRegistrationCoordinator(
        bridge = registrationBridge,
        scheduler = scheduler,
        nowMs = { SystemClock.elapsedRealtime() },
        listener = registrationListener,
        log = log,
    )

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            log("Android MIDI device registered: type=${transportName(device.type)} id=${device.id}")
            refreshDiscovery("MIDI device added")
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            log("Android MIDI device removed: type=${transportName(device.type)} id=${device.id}")
            refreshDiscovery("MIDI device removed")
        }

        override fun onDeviceStatusChanged(status: MidiDeviceStatus) {
            publishPortStatus(status)
        }
    }

    override fun start(listener: BackendListener) {
        synchronized(stateLock) {
            this.listener = listener
            if (started) return
            started = true
            stopping = false
            adapterAvailable = adapterIsEnabled(bluetoothAdapter())
        }
        try {
            midiManager?.registerDeviceCallback(deviceCallback, handler)
        } catch (e: Throwable) {
            log("MIDI device callback registration failed: ${e.message}")
        }
        registerBluetoothReceivers()
        log(
            "Android MIDI backend started: Bluetooth adapter " +
                (if (adapterAvailable) "enabled" else "disabled or unavailable"),
        )
        logBluetoothPermissionState()
        registrations.onAdapterState(adapterAvailable)
        refreshDiscovery("startup")
        reconcileKnownBluetoothDevices("startup")
        if (adapterAvailable) startScanIfPossible("startup")
    }

    override fun stop() {
        synchronized(stateLock) {
            if (!started) return
            started = false
            stopping = true
            listener = null
        }
        try {
            midiManager?.unregisterDeviceCallback(deviceCallback)
        } catch (e: IllegalArgumentException) {
            // Already unregistered.
        } catch (e: Throwable) {
            // The MIDI service is gone.
        }
        unregisterBluetoothReceivers()
        val pendingScans = synchronized(stateLock) {
            rescanRunnables.toList().also { rescanRunnables.clear() }
        }
        pendingScans.forEach { handler.removeCallbacks(it) }
        scanner?.stop("backend stopped")
        scanner = null
        val handles = synchronized(stateLock) {
            openHandles.values.toList().also { openHandles.clear() }
        }
        handles.forEach { closeHandleQuietly(it) }
        registrations.stop()
        synchronized(stateLock) {
            devices.clear()
            formats.clear()
            peerByMidiInfoId.clear()
            peerByEndpointId.clear()
            announcedBluetoothEndpoints.clear()
            advertisedLogged.clear()
        }
    }

    override fun rescan(durationMs: Int) {
        refreshDiscovery("client scan")
        if (adapterAvailable) {
            if (hasScanPermission()) {
                startScanIfPossible("client scan")
                reconcileKnownBluetoothDevices("client scan")
                registrations.rearmConfirmedPeers()
            } else {
                logBluetoothPermissionState()
            }
        }
        val bounded = durationMs.toLong().coerceIn(100, 10000)
        val runnable = object : Runnable {
            override fun run() {
                synchronized(stateLock) { rescanRunnables.remove(this) }
                val active = synchronized(stateLock) { started && !stopping }
                if (active) listener?.onScanFinished(true, null)
            }
        }
        synchronized(stateLock) { rescanRunnables.add(runnable) }
        handler.postDelayed(runnable, bounded)
    }

    override fun deviceSnapshot(): List<BackendDevice> {
        val entries = synchronized(stateLock) {
            devices.entries.map { entry ->
                entry.key to (entry.value to (formats[entry.key] ?: Format.MIDI1_BYTES))
            }
        }
        return entries.map { (id, pair) -> describe(id, pair.first, pair.second) }
    }

    override fun openDevice(deviceId: String, callback: (BackendOpenResult) -> Unit) {
        val manager = midiManager
            ?: return callback(BackendOpenResult.Failure(ErrorCode.NATIVE_FAILURE, "MIDI service is not available"))
        var info: MidiDeviceInfo? = null
        var existing: AndroidDeviceHandle? = null
        var peer: BluetoothMidiPeer? = null
        synchronized(stateLock) {
            info = devices[deviceId]
            existing = openHandles[deviceId]
            peer = peerByEndpointId[deviceId] ?: info?.let { peerByMidiInfoId[it.id] }
        }
        if (existing != null) {
            return callback(BackendOpenResult.Failure(ErrorCode.NATIVE_FAILURE, "device is already open"))
        }
        val currentInfo = info
        if (currentInfo != null && currentInfo.type == MidiDeviceInfo.TYPE_BLUETOOTH) {
            val bluetoothPeer = peer ?: bluetoothPeerForInfo(currentInfo)
            if (bluetoothPeer != null) {
                val borrowed = registrations.borrow(bluetoothPeer.key)
                if (borrowed != null) {
                    deliverBorrowedHandle(deviceId, bluetoothPeer, currentInfo, borrowed, callback)
                    return
                }
                registrations.acquire(
                    bluetoothPeer.key,
                    BluetoothMidiOpenKind.REGISTERED_DEVICE,
                ) { acquired, error ->
                    if (acquired == null) {
                        callback(
                            BackendOpenResult.Failure(
                                error?.code ?: ErrorCode.DEVICE_UNAVAILABLE,
                                error?.message ?: "Bluetooth MIDI device is unavailable",
                            ),
                        )
                    } else {
                        val latest = synchronized(stateLock) { devices[deviceId] } ?: currentInfo
                        deliverBorrowedHandle(deviceId, bluetoothPeer, latest, acquired, callback)
                    }
                }
                return
            }
        }
        if (currentInfo != null) {
            try {
                manager.openDevice(
                    currentInfo,
                    { device ->
                        if (device == null) {
                            callback(
                                BackendOpenResult.Failure(
                                    ErrorCode.DEVICE_UNAVAILABLE,
                                    "the native MIDI device could not be opened",
                                ),
                            )
                        } else {
                            val format = synchronized(stateLock) { formats[deviceId] } ?: Format.MIDI1_BYTES
                            val handle = AndroidDeviceHandle(deviceId, device, format, borrow = null)
                            val duplicate = synchronized(stateLock) {
                                if (openHandles.containsKey(deviceId)) {
                                    true
                                } else {
                                    openHandles[deviceId] = handle
                                    false
                                }
                            }
                            if (duplicate) {
                                closeHandleQuietly(handle)
                                callback(
                                    BackendOpenResult.Failure(ErrorCode.NATIVE_FAILURE, "device is already open"),
                                )
                            } else {
                                val refreshed = describe(deviceId, currentInfo, format).copy(
                                    metadataState = MetadataState.COMPLETE,
                                    nativeConnection = NativeConnection.CONNECTED,
                                )
                                callback(BackendOpenResult.Success(handle, refreshed))
                            }
                        }
                    },
                    handler,
                )
            } catch (e: SecurityException) {
                callback(
                    BackendOpenResult.Failure(
                        ErrorCode.PERMISSION_DENIED,
                        e.message ?: "MIDI permission denied",
                    ),
                )
            } catch (e: RuntimeException) {
                callback(
                    BackendOpenResult.Failure(
                        ErrorCode.NATIVE_FAILURE,
                        e.message ?: "native MIDI open failed",
                    ),
                )
            }
            return
        }
        val knownPeer = peer
        if (knownPeer != null) {
            registrations.acquire(knownPeer.key, BluetoothMidiOpenKind.BLUETOOTH_DEVICE) { acquired, error ->
                if (acquired == null) {
                    callback(
                        BackendOpenResult.Failure(
                            error?.code ?: ErrorCode.DEVICE_UNAVAILABLE,
                            error?.message ?: "Bluetooth MIDI device is unavailable",
                        ),
                    )
                } else {
                    val latest = synchronized(stateLock) { devices[deviceId] }
                    deliverBorrowedHandle(deviceId, knownPeer, latest, acquired, callback)
                }
            }
            return
        }
        callback(BackendOpenResult.Failure(ErrorCode.UNKNOWN_DEVICE, "unknown MIDI endpoint"))
    }

    private fun deliverBorrowedHandle(
        deviceId: String,
        peer: BluetoothMidiPeer,
        info: MidiDeviceInfo?,
        borrow: BluetoothMidiBorrow<MidiDevice>,
        callback: (BackendOpenResult) -> Unit,
    ) {
        if (!borrow.isAvailable) {
            borrow.close()
            callback(
                BackendOpenResult.Failure(
                    ErrorCode.DEVICE_UNAVAILABLE,
                    "Bluetooth MIDI registration is no longer active",
                ),
            )
            return
        }
        val handle = AndroidDeviceHandle(deviceId, borrow.resource, Format.MIDI1_BYTES, borrow)
        val currentInfo = info ?: safeInfo(borrow.resource)
        val duplicate = synchronized(stateLock) {
            if (!started || stopping || openHandles.containsKey(deviceId)) {
                true
            } else {
                openHandles[deviceId] = handle
                false
            }
        }
        if (duplicate) {
            closeHandleQuietly(handle)
            callback(
                BackendOpenResult.Failure(
                    ErrorCode.DEVICE_UNAVAILABLE,
                    "device is already open or unavailable",
                ),
            )
            return
        }
        callback(BackendOpenResult.Success(handle, describeBluetooth(deviceId, peer, currentInfo)))
    }

    // ---------------------------------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------------------------------

    private fun refreshDiscovery(reason: String) {
        val manager = midiManager ?: return
        val discovered = ArrayList<Pair<MidiDeviceInfo, Format>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for ((transport, format) in listOf(
                MidiManager.TRANSPORT_MIDI_BYTE_STREAM to Format.MIDI1_BYTES,
                MidiManager.TRANSPORT_UNIVERSAL_MIDI_PACKETS to Format.UMP,
            )) {
                val transportDevices = try {
                    manager.getDevicesForTransport(transport)
                } catch (e: SecurityException) {
                    logBluetoothPermissionState()
                    emptySet<MidiDeviceInfo>()
                } catch (e: RuntimeException) {
                    emptySet<MidiDeviceInfo>()
                }
                for (device in transportDevices) discovered.add(device to format)
            }
        } else {
            val all: Array<MidiDeviceInfo> = try {
                manager.devices
            } catch (e: SecurityException) {
                logBluetoothPermissionState()
                emptyArray()
            } catch (e: RuntimeException) {
                emptyArray()
            }
            for (device in all) discovered.add(device to Format.MIDI1_BYTES)
        }
        val found = LinkedHashMap<String, Pair<MidiDeviceInfo, Format>>()
        val bluetoothPeers = ArrayList<BluetoothMidiPeer>()
        for ((info, format) in discovered) {
            var peer: BluetoothMidiPeer? = null
            if (info.type == MidiDeviceInfo.TYPE_BLUETOOTH) {
                peer = synchronized(stateLock) { peerByMidiInfoId[info.id] }
                    ?: bluetoothDevice(info)?.let { peerOf(it) }
                if (peer != null) {
                    synchronized(stateLock) {
                        peerByMidiInfoId[info.id] = peer
                        peerByEndpointId[peer.key] = peer
                    }
                    bluetoothPeers.add(peer)
                }
            }
            val id = peer?.key ?: endpointId(identify(info), info.id, format)
            found[id] = info to format
        }
        val removed = ArrayList<Pair<String, MidiDeviceInfo>>()
        val added = ArrayList<Pair<String, Pair<MidiDeviceInfo, Format>>>()
        val updated = ArrayList<Pair<String, Pair<MidiDeviceInfo, Format>>>()
        synchronized(stateLock) {
            val previous = LinkedHashMap(devices)
            val previousIds = previous.keys.toSet()
            devices.clear()
            formats.clear()
            for ((id, pair) in found) {
                devices[id] = pair.first
                formats[id] = pair.second
            }
            for ((id, info) in previous) {
                if (!found.containsKey(id)) removed.add(id to info)
            }
            for ((id, pair) in found) {
                if (previousIds.contains(id)) updated.add(id to pair) else added.add(id to pair)
            }
        }
        for ((id, info) in removed) {
            handleNativeEndpointRemoved(id, info, reason)
        }
        for (peer in bluetoothPeers) {
            val present = synchronized(stateLock) { peerByEndpointId[peer.key] != null }
            if (present) registrations.onAndroidDeviceAdded(peer)
        }
        for ((id, pair) in added) {
            val described = describe(id, pair.first, pair.second)
            log("Android MIDI endpoint available: id=$id transport=${described.transport}")
            listener?.onDeviceFound(described)
        }
        for ((id, pair) in updated) {
            listener?.onDeviceUpdated(describe(id, pair.first, pair.second))
        }
    }

    private fun handleNativeEndpointRemoved(deviceId: String, info: MidiDeviceInfo, reason: String) {
        val handle: AndroidDeviceHandle?
        val peer: BluetoothMidiPeer?
        synchronized(stateLock) {
            handle = openHandles.remove(deviceId)
            peer = peerByEndpointId.remove(deviceId) ?: peerByMidiInfoId.remove(info.id)
            peerByMidiInfoId.entries.removeAll { it.value.key == deviceId || it.key == info.id }
            formats.remove(deviceId)
            announcedBluetoothEndpoints.remove(deviceId)
        }
        closeHandleQuietly(handle)
        if (info.type == MidiDeviceInfo.TYPE_BLUETOOTH) {
            val key = peer?.key ?: deviceId
            registrations.onAndroidDeviceRemoved(key, reason)
            log("Bluetooth MIDI endpoint $deviceId became unavailable: $reason")
        } else {
            log("Android MIDI endpoint removed: id=$deviceId transport=${transportName(info.type)} ($reason)")
        }
        if (!stopping) listener?.onDeviceLost(deviceId)
    }

    private fun handleRegistrationAvailable(peer: BluetoothMidiPeer, resource: MidiDevice, adopted: Boolean) {
        val info = safeInfo(resource)
        val endpointId = peer.key
        var wasPresent = false
        var active = false
        synchronized(stateLock) {
            if (started && !stopping) {
                active = true
                if (info != null) peerByMidiInfoId[info.id] = peer
                peerByEndpointId[endpointId] = peer
                wasPresent = devices.containsKey(endpointId)
                if (info != null) {
                    devices[endpointId] = info
                    formats[endpointId] = Format.MIDI1_BYTES
                } else {
                    announcedBluetoothEndpoints.add(endpointId)
                }
            }
        }
        if (!active) return
        val described = describeBluetooth(endpointId, peer, info)
        log(
            "Bluetooth MIDI registration active: ${peer.address} identity=$endpointId " +
                "adopted=$adopted Android MIDI id=${info?.id ?: "?"}",
        )
        if (wasPresent) {
            listener?.onDeviceUpdated(described)
        } else {
            listener?.onDeviceFound(described)
        }
    }

    private fun handleRegistrationReleased(peer: BluetoothMidiPeer, reason: String) {
        val key = peer.key
        val handle: AndroidDeviceHandle?
        var hadEndpoint = false
        synchronized(stateLock) {
            hadEndpoint = devices.remove(key) != null || announcedBluetoothEndpoints.remove(key)
            formats.remove(key)
            peerByEndpointId.remove(key)
            peerByMidiInfoId.entries.removeAll { it.value.key == key }
            handle = openHandles.remove(key)
        }
        closeHandleQuietly(handle)
        if (hadEndpoint) {
            log("Bluetooth MIDI endpoint $key became unavailable: $reason")
            if (!stopping) listener?.onDeviceLost(key)
        }
    }

    private fun describe(deviceId: String, info: MidiDeviceInfo, format: Format): BackendDevice {
        if (info.type == MidiDeviceInfo.TYPE_BLUETOOTH) {
            val peer = bluetoothPeerForInfo(info)
            if (peer != null) return describeBluetooth(deviceId, peer, info)
        }
        val identity = identify(info)
        val ports = info.ports.map { port ->
            BackendPort(
                id = portId(port),
                direction = when (port.type) {
                    MidiDeviceInfo.PortInfo.TYPE_INPUT -> PortDirection.INPUT
                    MidiDeviceInfo.PortInfo.TYPE_OUTPUT -> PortDirection.OUTPUT
                    else -> PortDirection.INPUT
                },
                number = port.portNumber,
                name = port.name,
            )
        }
        return BackendDevice(
            id = deviceId,
            name = info.properties.getString(MidiDeviceInfo.PROPERTY_NAME),
            transport = when (info.type) {
                MidiDeviceInfo.TYPE_USB -> "usb"
                MidiDeviceInfo.TYPE_BLUETOOTH -> "bluetooth_le"
                MidiDeviceInfo.TYPE_VIRTUAL -> "virtual"
                else -> "other"
            },
            identityStability = stabilityOf(identity),
            format = format,
            defaultProtocol = defaultProtocol(info),
            nativeProtocolCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                info.defaultProtocol
            } else {
                null
            },
            metadataState = MetadataState.COMPLETE,
            nativeConnection = NativeConnection.UNKNOWN,
            ports = ports,
            identity = identity,
        )
    }

    private fun describeBluetooth(deviceId: String, peer: BluetoothMidiPeer, info: MidiDeviceInfo?): BackendDevice {
        val identity = HardwareIdentity.bluetooth(peer.address, peer.bonded, peer.name)
        val ports = info?.ports?.map { port ->
            BackendPort(
                id = portId(port),
                direction = if (port.type == MidiDeviceInfo.PortInfo.TYPE_INPUT) {
                    PortDirection.INPUT
                } else {
                    PortDirection.OUTPUT
                },
                number = port.portNumber,
                name = port.name,
            )
        }
        return BackendDevice(
            id = deviceId,
            name = peer.name ?: info?.properties?.getString(MidiDeviceInfo.PROPERTY_NAME),
            transport = "bluetooth_le",
            identityStability = stabilityOf(identity),
            format = Format.MIDI1_BYTES,
            defaultProtocol = MidiProtocol.MIDI1,
            nativeProtocolCode = null,
            metadataState = if (info != null) MetadataState.COMPLETE else MetadataState.PARTIAL,
            nativeConnection = NativeConnection.CONNECTED,
            ports = ports,
            identity = identity,
        )
    }

    private fun safeInfo(device: MidiDevice): MidiDeviceInfo? = try {
        device.info
    } catch (e: Throwable) {
        null
    }

    private fun portId(port: MidiDeviceInfo.PortInfo): String =
        (if (port.type == MidiDeviceInfo.PortInfo.TYPE_INPUT) "in" else "out") + port.portNumber

    private fun defaultProtocol(info: MidiDeviceInfo): MidiProtocol {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return MidiProtocol.MIDI1
        return when (info.defaultProtocol) {
            MidiDeviceInfo.PROTOCOL_UNKNOWN -> MidiProtocol.UNKNOWN
            MidiDeviceInfo.PROTOCOL_UMP_MIDI_2_0,
            MidiDeviceInfo.PROTOCOL_UMP_MIDI_2_0_AND_JRTS,
            -> MidiProtocol.MIDI2
            else -> MidiProtocol.MIDI1
        }
    }

    private fun identify(info: MidiDeviceInfo): BackendIdentity {
        val properties = info.properties
        return when (info.type) {
            MidiDeviceInfo.TYPE_USB -> {
                val usb = usbDevice(info)
                val manufacturer = properties.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER)
                val product = properties.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
                val serial = usbSerial(info, usb)
                if (usb != null) {
                    HardwareIdentity.usb(usb.vendorId, usb.productId, serial, manufacturer, product)
                } else {
                    HardwareIdentity.usb(null, null, serial, manufacturer, product)
                }
            }
            MidiDeviceInfo.TYPE_BLUETOOTH -> {
                val peer = bluetoothPeerForInfo(info)
                if (peer != null) {
                    HardwareIdentity.bluetooth(peer.address, peer.bonded, peer.name)
                } else {
                    val device = bluetoothDevice(info)
                    val bonded = try {
                        device?.bondState == BluetoothDevice.BOND_BONDED
                    } catch (e: SecurityException) {
                        false
                    }
                    HardwareIdentity.bluetooth(
                        try {
                            device?.address
                        } catch (e: SecurityException) {
                            null
                        },
                        bonded,
                        properties.getString(MidiDeviceInfo.PROPERTY_NAME),
                    )
                }
            }
            MidiDeviceInfo.TYPE_VIRTUAL -> HardwareIdentity.virtual(
                properties.getString(MidiDeviceInfo.PROPERTY_NAME),
            )
            else -> HardwareIdentity.endpoint("midi-type-${info.type}")
        }
    }

    private fun bluetoothPeerForInfo(info: MidiDeviceInfo): BluetoothMidiPeer? {
        val mapped = synchronized(stateLock) { peerByMidiInfoId[info.id] }
        if (mapped != null) return mapped
        return bluetoothDevice(info)?.let { peerOf(it) }
    }

    private fun usbDevice(info: MidiDeviceInfo): UsbDevice? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            info.properties.getParcelable(MidiDeviceInfo.PROPERTY_USB_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            info.properties.getParcelable(MidiDeviceInfo.PROPERTY_USB_DEVICE)
        }
    } catch (e: RuntimeException) {
        null
    }

    private fun usbSerial(info: MidiDeviceInfo, usb: UsbDevice?): String? {
        val declared = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.properties.getString(MidiDeviceInfo.PROPERTY_SERIAL_NUMBER)
        } else {
            null
        }
        val fromDevice = try {
            usb?.serialNumber
        } catch (e: SecurityException) {
            null
        } catch (e: RuntimeException) {
            null
        }
        return HardwareIdentity.usableSerial(declared)
            ?: HardwareIdentity.usableSerial(fromDevice)
    }

    private fun bluetoothDevice(info: MidiDeviceInfo): BluetoothDevice? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            info.properties.getParcelable(MidiDeviceInfo.PROPERTY_BLUETOOTH_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            info.properties.getParcelable(MidiDeviceInfo.PROPERTY_BLUETOOTH_DEVICE)
        }
    } catch (e: SecurityException) {
        logBluetoothPermissionState()
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun endpointId(identity: BackendIdentity, nativeId: Int, format: Format): String {
        if (identity.scope == IdentityScope.BLUETOOTH) return identity.key
        val suffix = if (format == Format.UMP) ":ump" else ":bytes"
        return "${identity.key}#$nativeId$suffix"
    }

    private fun stabilityOf(identity: BackendIdentity): IdentityStability =
        if (identity.stable) IdentityStability.PERSISTENT else IdentityStability.EPHEMERAL

    private fun transportName(type: Int): String = when (type) {
        MidiDeviceInfo.TYPE_USB -> "usb"
        MidiDeviceInfo.TYPE_BLUETOOTH -> "bluetooth_le"
        MidiDeviceInfo.TYPE_VIRTUAL -> "virtual"
        else -> "type-$type"
    }

    private fun publishPortStatus(status: MidiDeviceStatus) {
        val info = status.deviceInfo
        val ids = ArrayList<String>()
        val handles = HashMap<String, AndroidDeviceHandle?>()
        synchronized(stateLock) {
            for ((deviceId, deviceInfo) in devices) {
                if (deviceInfo.id != info.id) continue
                ids.add(deviceId)
                handles[deviceId] = openHandles[deviceId]
            }
        }
        for (deviceId in ids) {
            val handle = handles[deviceId]
            val inputPort = info.ports.firstOrNull { it.type == MidiDeviceInfo.PortInfo.TYPE_INPUT }
            val outputPort = info.ports.firstOrNull { it.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT }
            val externalInput = inputPort?.let {
                status.isInputPortOpen(it.portNumber) && handle?.holdsInput(it.portNumber) != true
            } ?: false
            val externalReaders = outputPort?.let {
                status.getOutputPortOpenCount(it.portNumber) > (handle?.readersOf(it.portNumber) ?: 0)
            } ?: false
            listener?.onPortStatus(
                deviceId,
                BackendPortStatus(
                    externalInputOwner = externalInput,
                    externalOutputReaders = externalReaders,
                    known = true,
                ),
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // Bluetooth events, permissions and BLE MIDI registration
    // ---------------------------------------------------------------------------------------

    private fun onAdapterChanged(enabled: Boolean) {
        val running = synchronized(stateLock) { started && !stopping }
        if (!running) return
        val previous = synchronized(stateLock) {
            val was = adapterAvailable
            adapterAvailable = enabled
            was
        }
        if (previous == enabled) return
        if (enabled) {
            log("Bluetooth adapter turned on")
            logBluetoothPermissionState()
            registrations.onAdapterState(true)
            refreshDiscovery("adapter turned on")
            reconcileKnownBluetoothDevices("adapter turned on")
            startScanIfPossible("adapter turned on")
        } else {
            log("Bluetooth adapter turned off")
            stopScan("adapter turned off")
            registrations.onAdapterState(false)
            invalidateRemainingBluetoothEndpoints("Bluetooth adapter turned off")
        }
    }

    private fun onAclConnected(device: BluetoothDevice) {
        val peer = peerOf(device) ?: return
        log("Bluetooth connection notification received: ${peer.address} name=${peer.name ?: "?"}")
        val supported = isConfirmedBleMidi(device, peer)
        if (!supported) {
            log("Bluetooth device ${peer.address} has no confirmed BLE MIDI service; not opened as MIDI")
            return
        }
        registrations.onAclConnected(peer, confirmed = true)
    }

    private fun onAclDisconnected(device: BluetoothDevice) {
        val peer = peerOf(device) ?: return
        log("Bluetooth disconnection notification received: ${peer.address}")
        invalidateBluetoothEndpoint(peer.key, "Bluetooth disconnected")
        registrations.onAclDisconnected(peer.key)
        startScanIfPossible("Bluetooth disconnected")
    }

    private fun onBondStateChanged(device: BluetoothDevice) {
        val peer = peerOf(device) ?: return
        val known = registrations.isConfirmed(peer.key) || isKnownBleMidi(peer.key)
        if (!known) return
        log("Bluetooth bond state changed: ${peer.address} bonded=${peer.bonded}")
        val info = synchronized(stateLock) {
            peerByEndpointId[peer.key] = peer
            devices[peer.key]?.also { peerByMidiInfoId[it.id] = peer }
        }
        if (info != null) {
            val described = describeBluetooth(peer.key, peer, info)
            if (!stopping) listener?.onDeviceUpdated(described)
        } else if (peer.bonded && adapterAvailable) {
            registrations.onAclConnected(peer, confirmed = true)
        }
    }

    private fun invalidateBluetoothEndpoint(key: String, reason: String) {
        val handle: AndroidDeviceHandle?
        var hadEndpoint = false
        synchronized(stateLock) {
            val info = devices.remove(key)
            hadEndpoint = info != null
            formats.remove(key)
            peerByEndpointId.remove(key)
            announcedBluetoothEndpoints.remove(key)
            if (info != null) peerByMidiInfoId.remove(info.id)
            peerByMidiInfoId.entries.removeAll { it.value.key == key }
            handle = openHandles.remove(key)
        }
        closeHandleQuietly(handle)
        if (hadEndpoint) {
            log("Bluetooth MIDI endpoint $key became unavailable ($reason)")
            if (!stopping) listener?.onDeviceLost(key)
        }
    }

    private fun invalidateRemainingBluetoothEndpoints(reason: String) {
        val removed = ArrayList<Pair<String, MidiDeviceInfo>>()
        val handles = ArrayList<AndroidDeviceHandle?>()
        synchronized(stateLock) {
            val endpointIds = devices.filterValues { it.type == MidiDeviceInfo.TYPE_BLUETOOTH }.keys.toList()
            for (id in endpointIds) {
                val info = devices.remove(id) ?: continue
                formats.remove(id)
                peerByEndpointId.remove(id)
                announcedBluetoothEndpoints.remove(id)
                peerByMidiInfoId.remove(info.id)
                removed.add(id to info)
                handles.add(openHandles.remove(id))
            }
            peerByMidiInfoId.clear()
        }
        for (index in removed.indices) {
            val id = removed[index].first
            closeHandleQuietly(handles[index])
            registrations.onAndroidDeviceRemoved(id, reason)
            log("Bluetooth MIDI endpoint $id became unavailable: $reason")
            if (!stopping) listener?.onDeviceLost(id)
        }
    }

    private fun isConfirmedBleMidi(device: BluetoothDevice, peer: BluetoothMidiPeer): Boolean {
        if (registrations.isConfirmed(peer.key)) return true
        if (isKnownBleMidi(peer.key)) return true
        return hasMidiServiceUuid(device)
    }

    private fun isKnownBleMidi(key: String): Boolean {
        val identities = try {
            knownBluetoothIdentities()
        } catch (e: Throwable) {
            log("known Bluetooth identity lookup failed: ${e.message}")
            emptyList()
        }
        return identities.any { it.key.equals(key, ignoreCase = true) }
    }

    private fun hasMidiServiceUuid(device: BluetoothDevice): Boolean = try {
        device.uuids?.any { it.uuid == BLE_MIDI_SERVICE_UUID } == true
    } catch (e: SecurityException) {
        logBluetoothPermissionState()
        false
    } catch (e: RuntimeException) {
        false
    }

    /**
     * Reconnects previously known Bluetooth MIDI identities that already exist in the TRAMP
     * identity store. The persisted identity is itself evidence that the address was observed as
     * a BLE MIDI endpoint; arbitrary Bluetooth peripherals are never opened.
     */
    private fun reconcileKnownBluetoothDevices(reason: String) {
        val adapter = bluetoothAdapter() ?: return
        if (!adapterIsEnabled(adapter)) return
        if (!hasConnectPermission()) {
            logBluetoothPermissionState()
            return
        }
        val identities = try {
            knownBluetoothIdentities()
        } catch (e: Throwable) {
            log("known Bluetooth identity lookup failed: ${e.message}")
            emptyList()
        }
        val peers = LinkedHashMap<String, BluetoothMidiPeer>()
        for (identity in identities) {
            if (!identity.key.startsWith("bt:")) continue
            val address = identity.key.removePrefix("bt:")
            val device = try {
                adapter.getRemoteDevice(address.uppercase())
            } catch (e: IllegalArgumentException) {
                continue
            } catch (e: SecurityException) {
                logBluetoothPermissionState()
                return
            } catch (e: RuntimeException) {
                continue
            }
            val peer = peerOf(device) ?: continue
            peers[peer.key] = peer
        }
        // A peripheral that was already connected before TRAMP started does not advertise and
        // does not replay an ACL broadcast. A currently connected GATT device whose cached UUIDs
        // include the BLE MIDI service is confirmed evidence and is reconciled on startup.
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val candidates = LinkedHashMap<String, BluetoothDevice>()
        try {
            adapter.bondedDevices?.forEach { device ->
                val address = try {
                    device.address
                } catch (e: SecurityException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
                if (address != null) candidates[address.uppercase()] = device
            }
        } catch (e: SecurityException) {
            logBluetoothPermissionState()
        } catch (e: RuntimeException) {
            // Bonded enumeration is best effort.
        }
        try {
            manager?.getConnectedDevices(BluetoothProfile.GATT)?.forEach { device ->
                val address = try {
                    device.address
                } catch (e: SecurityException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
                if (address != null) candidates[address.uppercase()] = device
            }
        } catch (e: SecurityException) {
            logBluetoothPermissionState()
        } catch (e: RuntimeException) {
            // The GATT profile service is not always available for direct enumeration.
        }
        for ((address, device) in candidates) {
            val peer = peerOf(device) ?: continue
            if (peers.containsKey(peer.key)) continue
            if (!hasMidiServiceUuid(device) && !isKnownBleMidi(peer.key)) continue
            if (!isGattConnected(manager, device, address)) continue
            peers[peer.key] = peer
        }
        if (peers.isNotEmpty()) {
            log("Bluetooth MIDI reconnect ($reason): ${peers.size} known or already-connected peer(s)")
            registrations.reconnectKnown(peers.values.toList())
        }
    }

    private fun isGattConnected(manager: BluetoothManager?, device: BluetoothDevice, address: String): Boolean {
        if (manager == null) return false
        return try {
            if (manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED) {
                return true
            }
            manager.getConnectedDevices(BluetoothProfile.GATT).any { connected ->
                try {
                    connected.address.equals(address, ignoreCase = true)
                } catch (e: RuntimeException) {
                    false
                }
            }
        } catch (e: SecurityException) {
            logBluetoothPermissionState()
            false
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val peer = peerOf(device) ?: return
        val first = synchronized(stateLock) { advertisedLogged.add(peer.address) }
        if (first) {
            log("BLE MIDI peripheral discovered: ${peer.address} name=${peer.name ?: "?"} rssi=${result.rssi}")
        }
        // The scan filter is the standard BLE MIDI service UUID; a delivered result is direct
        // evidence that this peripheral supports BLE MIDI.
        registrations.onBleAdvertised(peer)
    }

    private fun peerOf(device: BluetoothDevice): BluetoothMidiPeer? {
        val address = try {
            device.address
        } catch (e: SecurityException) {
            logBluetoothPermissionState()
            return null
        } catch (e: RuntimeException) {
            return null
        }
        val bonded = try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (e: SecurityException) {
            false
        } catch (e: RuntimeException) {
            false
        }
        val name = try {
            device.name
        } catch (e: SecurityException) {
            null
        } catch (e: RuntimeException) {
            null
        }
        return BluetoothMidiPeer.from(address, name, bonded)
    }

    private fun requestNativeOpen(
        peer: BluetoothMidiPeer,
        kind: BluetoothMidiOpenKind,
        callback: (BluetoothMidiOpenOutcome<MidiDevice>) -> Unit,
    ) {
        val manager = midiManager
        if (manager == null) {
            callback(BluetoothMidiOpenOutcome.Failure("MIDI service is not available"))
            return
        }
        when (kind) {
            BluetoothMidiOpenKind.BLUETOOTH_DEVICE -> {
                if (!hasConnectPermission()) {
                    logBluetoothPermissionState()
                    callback(
                        BluetoothMidiOpenOutcome.Failure(
                            "BLUETOOTH_CONNECT is required to open a Bluetooth MIDI device",
                            permissionDenied = true,
                        ),
                    )
                    return
                }
                val adapter = bluetoothAdapter()
                if (!adapterIsEnabled(adapter)) {
                    callback(BluetoothMidiOpenOutcome.Failure("Bluetooth adapter is unavailable"))
                    return
                }
                val device = try {
                    adapter!!.getRemoteDevice(peer.address)
                } catch (e: IllegalArgumentException) {
                    callback(BluetoothMidiOpenOutcome.Failure("invalid Bluetooth address ${peer.address}"))
                    return
                } catch (e: SecurityException) {
                    callback(
                        BluetoothMidiOpenOutcome.Failure(
                            "BLUETOOTH_CONNECT is required to open a Bluetooth MIDI device",
                            permissionDenied = true,
                        ),
                    )
                    return
                } catch (e: RuntimeException) {
                    callback(BluetoothMidiOpenOutcome.Failure(e.message ?: "Bluetooth device unavailable"))
                    return
                }
                try {
                    manager.openBluetoothDevice(
                        device,
                        { midiDevice ->
                            if (midiDevice == null) {
                                callback(
                                    BluetoothMidiOpenOutcome.Failure(
                                        "MidiManager.openBluetoothDevice returned no device",
                                    ),
                                )
                            } else {
                                callback(BluetoothMidiOpenOutcome.Success(midiDevice))
                            }
                        },
                        handler,
                    )
                } catch (e: SecurityException) {
                    callback(
                        BluetoothMidiOpenOutcome.Failure(
                            e.message ?: "Bluetooth permission denied",
                            permissionDenied = true,
                        ),
                    )
                } catch (e: IllegalArgumentException) {
                    callback(
                        BluetoothMidiOpenOutcome.Failure(
                            e.message ?: "Bluetooth device cannot be opened as a MIDI device",
                        ),
                    )
                } catch (e: RuntimeException) {
                    callback(BluetoothMidiOpenOutcome.Failure(e.message ?: "openBluetoothDevice failed"))
                }
            }

            BluetoothMidiOpenKind.REGISTERED_DEVICE -> {
                val info = synchronized(stateLock) { devices[peer.key] }
                    ?: findRegisteredBluetoothInfo(peer)
                if (info == null) {
                    callback(
                        BluetoothMidiOpenOutcome.Failure(
                            "the registered Bluetooth MIDI device is no longer listed",
                        ),
                    )
                    return
                }
                try {
                    manager.openDevice(
                        info,
                        { midiDevice ->
                            if (midiDevice == null) {
                                callback(
                                    BluetoothMidiOpenOutcome.Failure(
                                        "MidiManager.openDevice returned no device for the Bluetooth endpoint",
                                    ),
                                )
                            } else {
                                callback(BluetoothMidiOpenOutcome.Success(midiDevice))
                            }
                        },
                        handler,
                    )
                } catch (e: SecurityException) {
                    callback(
                        BluetoothMidiOpenOutcome.Failure(
                            e.message ?: "MIDI permission denied",
                            permissionDenied = !hasConnectPermission(),
                        ),
                    )
                } catch (e: RuntimeException) {
                    callback(BluetoothMidiOpenOutcome.Failure(e.message ?: "openDevice failed"))
                }
            }
        }
    }

    private fun findRegisteredBluetoothInfo(peer: BluetoothMidiPeer): MidiDeviceInfo? {
        val manager = midiManager ?: return null
        val infos: Array<MidiDeviceInfo> = try {
            manager.devices
        } catch (e: SecurityException) {
            logBluetoothPermissionState()
            emptyArray()
        } catch (e: RuntimeException) {
            emptyArray()
        }
        return infos.firstOrNull { info ->
            if (info.type != MidiDeviceInfo.TYPE_BLUETOOTH) return@firstOrNull false
            val mapped = synchronized(stateLock) { peerByMidiInfoId[info.id] }
            val candidate = mapped ?: bluetoothDevice(info)?.let { peerOf(it) }
            candidate?.key?.equals(peer.key, ignoreCase = true) == true
        }
    }

    /** Called by the runtime when permissions may have been granted or revoked. */
    fun onPermissionsChanged() {
        val running = synchronized(stateLock) { started && !stopping }
        if (!running) return
        permissionWarningLogged = false
        backgroundLocationWarningLogged = false
        log("Bluetooth permission state refreshed; reconciling MIDI discovery")
        val adapter = bluetoothAdapter()
        val enabled = adapterIsEnabled(adapter)
        synchronized(stateLock) { adapterAvailable = enabled }
        logBluetoothPermissionState()
        if (!enabled) {
            stopScan("Bluetooth unavailable")
            registrations.onAdapterState(false)
            invalidateRemainingBluetoothEndpoints("Bluetooth unavailable")
            return
        }
        if (!hasConnectPermission()) {
            stopScan("Bluetooth connection permission unavailable")
            registrations.releaseAll("Bluetooth permission revoked")
            invalidateRemainingBluetoothEndpoints("Bluetooth permission revoked")
            return
        }
        if (!hasScanPermission()) {
            scanner?.stop("scan permission unavailable")
        }
        registrations.onAdapterState(true)
        refreshDiscovery("permission refresh")
        reconcileKnownBluetoothDevices("permission refresh")
        registrations.rearmConfirmedPeers()
        if (hasScanPermission()) startScanIfPossible("permission refresh")
    }

    private fun startScanIfPossible(reason: String) {
        val running = synchronized(stateLock) { started && !stopping }
        if (!running) return
        if (!hasScanPermission()) {
            logBluetoothPermissionState()
            return
        }
        if (!adapterAvailable) return
        val current = synchronized(stateLock) {
            scanner ?: BleMidiScanner(
                adapterProvider = { bluetoothAdapter() },
                adapterEnabled = { adapter -> adapterIsEnabled(adapter) },
                hasScanPermission = { hasScanPermission() },
                handler = handler,
                log = log,
                onPermissionMissing = { logBluetoothPermissionState() },
                onResult = { result -> handleScanResult(result) },
            ).also { scanner = it }
        }
        current.start(reason)
    }

    private fun stopScan(reason: String) {
        val current = synchronized(stateLock) { scanner }
        current?.stop(reason)
    }

    private fun bluetoothAdapter(): BluetoothAdapter? = try {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    } catch (e: RuntimeException) {
        null
    }

    private fun adapterIsEnabled(adapter: BluetoothAdapter?): Boolean = try {
        adapter?.isEnabled == true
    } catch (e: SecurityException) {
        logBluetoothPermissionState()
        false
    } catch (e: RuntimeException) {
        false
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasScanPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    } else {
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun logBluetoothPermissionState() {
        val missing = ArrayList<String>()
        if (!hasScanPermission()) {
            missing.add(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Manifest.permission.BLUETOOTH_SCAN
                } else {
                    Manifest.permission.ACCESS_FINE_LOCATION
                },
            )
        }
        if (!hasConnectPermission()) missing.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (missing.isNotEmpty()) {
            if (!permissionWarningLogged) {
                permissionWarningLogged = true
                log(
                    "Bluetooth permissions missing: ${missing.joinToString()}; " +
                        "BLE MIDI discovery and automatic registration are paused until granted",
                )
            }
            return
        }
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.Q..Build.VERSION_CODES.R &&
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            !backgroundLocationWarningLogged
        ) {
            backgroundLocationWarningLogged = true
            log(
                "Bluetooth permission note: on Android 10/11 background BLE scanning also requires " +
                    "ACCESS_BACKGROUND_LOCATION; foreground BLE MIDI discovery remains active",
            )
        }
    }

    private fun registerBluetoothReceivers() {
        if (adapterReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val state = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) ?: return
                    when (state) {
                        BluetoothAdapter.STATE_ON -> onAdapterChanged(true)
                        BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> onAdapterChanged(false)
                    }
                }
            }
            adapterReceiver = receiver
            registerSystemReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        }
        if (deviceReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    val device = intent.bluetoothDevice() ?: return
                    when (action) {
                        BluetoothDevice.ACTION_ACL_CONNECTED -> onAclConnected(device)
                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> onAclDisconnected(device)
                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> onBondStateChanged(device)
                    }
                }
            }
            deviceReceiver = receiver
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            registerSystemReceiver(receiver, filter)
        }
    }

    private fun unregisterBluetoothReceivers() {
        val adapter = adapterReceiver
        adapterReceiver = null
        if (adapter != null) {
            try {
                context.unregisterReceiver(adapter)
            } catch (e: IllegalArgumentException) {
                // Not registered.
            }
        }
        val device = deviceReceiver
        deviceReceiver = null
        if (device != null) {
            try {
                context.unregisterReceiver(device)
            } catch (e: IllegalArgumentException) {
                // Not registered.
            }
        }
    }

    private fun registerSystemReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        } catch (e: RuntimeException) {
            log("Bluetooth receiver registration failed: ${e.message}")
        }
    }

    private fun Intent.bluetoothDevice(): BluetoothDevice? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    } catch (e: SecurityException) {
        logBluetoothPermissionState()
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun closeHandleQuietly(handle: AndroidDeviceHandle?) {
        if (handle == null) return
        try {
            handle.close()
        } catch (e: Throwable) {
            log("closing MIDI device handle ${handle.deviceId} failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------------------------

    private inner class AndroidDeviceHandle(
        override val deviceId: String,
        private val device: MidiDevice,
        override val format: Format,
        private val borrow: BluetoothMidiBorrow<MidiDevice>? = null,
    ) : BackendDeviceHandle {
        private val inputPorts = HashMap<Int, MidiInputPort>()
        private val outputPorts = HashMap<Int, MidiOutputPort>()
        private val readerCounts = HashMap<Int, Int>()
        private var closed = false

        private fun usable(): Boolean = !closed && (borrow == null || borrow.isAvailable)

        @Synchronized
        fun holdsInput(portNumber: Int): Boolean = inputPorts.containsKey(portNumber)

        @Synchronized
        fun readersOf(portNumber: Int): Int = readerCounts[portNumber] ?: 0

        @Synchronized
        override fun openInputPort(port: BackendPort): BackendInputPort {
            val number = port.number
                ?: throw BackendException(ErrorCode.UNSUPPORTED_OPERATION, "port has no native number")
            if (!usable()) {
                throw BackendException(
                    if (closed) ErrorCode.NATIVE_FAILURE else ErrorCode.DEVICE_UNAVAILABLE,
                    if (closed) "device is closed" else "Bluetooth MIDI registration is no longer active",
                )
            }
            if (inputPorts.containsKey(number)) {
                throw BackendException(ErrorCode.DEVICE_BUSY, "input port is already open")
            }
            val native = try {
                device.openInputPort(number)
            } catch (e: IllegalArgumentException) {
                throw BackendException(ErrorCode.PERMISSION_DENIED, e.message ?: "input port refused")
            } catch (e: Exception) {
                throw BackendException(
                    ErrorCode.DEVICE_BUSY,
                    e.message ?: "input port is occupied by another application",
                )
            } ?: throw BackendException(ErrorCode.DEVICE_BUSY, "input port could not be opened")
            inputPorts[number] = native
            return NativeInput(port.id, native)
        }

        @Synchronized
        override fun openOutputPort(port: BackendPort, receiver: BackendReceiver): BackendOutputPort {
            val number = port.number
                ?: throw BackendException(ErrorCode.UNSUPPORTED_OPERATION, "port has no native number")
            if (!usable()) {
                throw BackendException(
                    if (closed) ErrorCode.NATIVE_FAILURE else ErrorCode.DEVICE_UNAVAILABLE,
                    if (closed) "device is closed" else "Bluetooth MIDI registration is no longer active",
                )
            }
            val native = try {
                device.openOutputPort(number)
            } catch (e: Exception) {
                throw BackendException(ErrorCode.DEVICE_UNAVAILABLE, e.message ?: "output port could not be opened")
            } ?: throw BackendException(ErrorCode.DEVICE_UNAVAILABLE, "output port could not be opened")
            val carriesUmp = format == Format.UMP
            val carry = ByteArrayOutputStream()
            native.connect(object : MidiReceiver() {
                override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                    if (!carriesUmp) {
                        receiver.onData(Payload.Bytes(msg.copyOfRange(offset, offset + count)), timestamp)
                        return
                    }
                    carry.write(msg, offset, count)
                    val buffered = carry.toByteArray()
                    val whole = buffered.size - buffered.size % 4
                    if (whole == 0) return
                    receiver.onData(Payload.Words(Ump.wordsFromBytes(buffered, 0, whole)), timestamp)
                    carry.reset()
                    carry.write(buffered, whole, buffered.size - whole)
                }

                override fun onFlush() {
                    carry.reset()
                    receiver.onFlush()
                }
            })
            outputPorts[number] = native
            readerCounts[number] = (readerCounts[number] ?: 0) + 1
            return object : BackendOutputPort {
                @Synchronized
                override fun close() {
                    readerCounts[number] = (readerCounts[number] ?: 1) - 1
                    outputPorts.remove(number)
                    try {
                        native.close()
                    } catch (e: Exception) {
                        // Already closed.
                    }
                }
            }
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            inputPorts.values.forEach {
                try {
                    it.close()
                } catch (e: Exception) {
                    // Nothing else to release.
                }
            }
            outputPorts.values.forEach {
                try {
                    it.close()
                } catch (e: Exception) {
                    // Nothing else to release.
                }
            }
            inputPorts.clear()
            outputPorts.clear()
            readerCounts.clear()
            if (borrow == null) {
                try {
                    device.close()
                } catch (e: Exception) {
                    // Nothing else to release.
                }
            } else {
                // Closing a client handle releases only its logical lease; the retained native
                // MidiDevice registration stays alive until the registration coordinator closes it.
                borrow.close()
            }
            synchronized(stateLock) {
                if (openHandles[deviceId] === this) openHandles.remove(deviceId)
            }
        }

        private inner class NativeInput(
            override val portId: String,
            private val native: MidiInputPort,
        ) : BackendInputPort {
            private var portClosed = false

            @Synchronized
            override fun send(payload: Payload, timestampNs: Long) {
                if (portClosed) {
                    throw BackendException(ErrorCode.NATIVE_FAILURE, "input port is closed")
                }
                if (!usable()) {
                    throw BackendException(ErrorCode.DEVICE_UNAVAILABLE, "device is no longer available")
                }
                val bytes = when (payload) {
                    is Payload.Bytes -> payload.bytes
                    is Payload.Words -> Ump.wordsToBytes(payload.words)
                }
                try {
                    native.send(bytes, 0, bytes.size, timestampNs)
                } catch (e: IllegalStateException) {
                    throw BackendException(ErrorCode.WRITE_UNCERTAIN, e.message ?: "native write failed", uncertain = true)
                } catch (e: Exception) {
                    throw BackendException(ErrorCode.WRITE_UNCERTAIN, e.message ?: "native write failed", uncertain = true)
                }
            }

            @Synchronized
            override fun close() {
                if (portClosed) return
                portClosed = true
                inputPorts.entries.removeAll { it.value === native }
                try {
                    native.close()
                } catch (e: Exception) {
                    // Already closed.
                }
            }
        }
    }

    companion object {
        private const val TAG = "TrampAndroidMidi"
    }
}

/**
 * A filtered low-power scan for Bluetooth LE peripherals advertising the standard BLE MIDI
 * service. One scan session is kept while the server runs; failures use bounded exponential
 * backoff and never restart the scan aggressively or on every duplicate advertisement.
 */
private class BleMidiScanner(
    private val adapterProvider: () -> BluetoothAdapter?,
    private val adapterEnabled: (BluetoothAdapter?) -> Boolean,
    private val hasScanPermission: () -> Boolean,
    private val handler: Handler,
    private val log: (String) -> Unit,
    private val onPermissionMissing: () -> Unit,
    private val onResult: (ScanResult) -> Unit,
) {
    private var wantScanning = false
    private var scanning = false
    private var retryAttempt = 0
    private var retryRunnable: Runnable? = null
    private var scanAdapter: BluetoothAdapter? = null

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            retryAttempt = 0
            if (!hasScanPermission()) {
                stop("scan permission revoked")
                onPermissionMissing()
                return
            }
            onResult(result)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            if (!wantScanning) return
            log("BLE MIDI scan failed: error=$errorCode")
            scheduleRetry()
        }
    }

    fun start(reason: String) {
        if (!hasScanPermission()) {
            onPermissionMissing()
            return
        }
        val adapter = adapterProvider() ?: return
        if (!adapterEnabled(adapter)) return
        if (wantScanning) return
        wantScanning = true
        retryAttempt = 0
        attemptStart(adapter, reason)
    }

    fun stop(reason: String) {
        if (!wantScanning && !scanning && retryRunnable == null) return
        wantScanning = false
        retryRunnable?.let { handler.removeCallbacks(it) }
        retryRunnable = null
        val adapter = scanAdapter ?: adapterProvider()
        scanAdapter = null
        if (scanning) {
            scanning = false
            try {
                adapter?.bluetoothLeScanner?.stopScan(callback)
            } catch (e: SecurityException) {
                // Permission was withdrawn; the scan is already unusable.
            } catch (e: RuntimeException) {
                // The adapter was turned off.
            }
            log("BLE MIDI scan stopped ($reason)")
        }
    }

    private fun attemptStart(adapter: BluetoothAdapter, reason: String) {
        if (!wantScanning) return
        if (!hasScanPermission()) {
            wantScanning = false
            onPermissionMissing()
            return
        }
        val bleScanner = try {
            adapter.bluetoothLeScanner
        } catch (e: SecurityException) {
            wantScanning = false
            onPermissionMissing()
            return
        } catch (e: RuntimeException) {
            null
        }
        if (bleScanner == null) {
            log("BLE MIDI scan unavailable: Android Bluetooth LE scanner is not available")
            scheduleRetry()
            return
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BLE_MIDI_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        try {
            bleScanner.startScan(listOf(filter), settings, callback)
            scanning = true
            scanAdapter = adapter
            log("BLE MIDI scan started: service=$BLE_MIDI_SERVICE_UUID mode=low_power ($reason)")
        } catch (e: SecurityException) {
            scanning = false
            wantScanning = false
            onPermissionMissing()
        } catch (e: IllegalStateException) {
            scanning = false
            log("BLE MIDI scan start failed: ${e.message ?: "scanner state error"}")
            scheduleRetry()
        } catch (e: RuntimeException) {
            scanning = false
            log("BLE MIDI scan start failed: ${e.message ?: "runtime error"}")
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (!wantScanning || retryRunnable != null) return
        retryAttempt += 1
        val shift = (retryAttempt - 1).coerceIn(0, 10)
        val delay = (5_000L shl shift).coerceAtMost(60_000L)
        val runnable = Runnable {
            retryRunnable = null
            if (!wantScanning) return@Runnable
            val adapter = adapterProvider() ?: return@Runnable
            if (!adapterEnabled(adapter)) return@Runnable
            attemptStart(adapter, "retry after $delay ms")
        }
        retryRunnable = runnable
        log("BLE MIDI scan retry scheduled in $delay ms (attempt $retryAttempt)")
        handler.postDelayed(runnable, delay)
    }
}
