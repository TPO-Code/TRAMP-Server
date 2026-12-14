package dev.tramp.backend

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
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
import android.hardware.usb.UsbDevice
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

/**
 * The Android MIDI backend.
 *
 * Discovery uses `MidiManager`'s device callbacks plus a bounded Bluetooth LE scan for MIDI
 * service advertisements; nothing is opened until a client asks for access. It exposes the
 * platform's byte-stream and UMP transports as distinct endpoints and reports unknown metadata
 * honestly, because an unopened Bluetooth LE peripheral may not publish its ports or protocol.
 */
class AndroidMidiBackend(
    private val context: Context,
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
    private var listener: BackendListener? = null
    private val devices = LinkedHashMap<String, MidiDeviceInfo>()
    private val formats = HashMap<String, Format>()
    private val openHandles = HashMap<String, AndroidDeviceHandle>()
    private val bleDevices = HashMap<String, BluetoothDevice>()
    private var scanner: BleMidiScanner? = null
    private var started = false

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) = refreshDiscovery()

        override fun onDeviceRemoved(device: MidiDeviceInfo) = refreshDiscovery()

        override fun onDeviceStatusChanged(status: MidiDeviceStatus) {
            publishPortStatus(status)
        }
    }

    override fun start(listener: BackendListener) {
        this.listener = listener
        if (started) return
        started = true
        midiManager?.registerDeviceCallback(deviceCallback, handler)
        refreshDiscovery()
        startBleScan()
    }

    override fun stop() {
        if (!started) return
        started = false
        scanner?.stop()
        scanner = null
        try {
            midiManager?.unregisterDeviceCallback(deviceCallback)
        } catch (e: IllegalArgumentException) {
            // Already unregistered.
        }
        openHandles.values.toList().forEach { it.close() }
        openHandles.clear()
        listenersClear()
    }

    private fun listenersClear() {
        devices.clear()
        formats.clear()
        bleDevices.clear()
    }

    override fun rescan(durationMs: Int) {
        refreshDiscovery()
        startBleScan()
        handler.postDelayed({
            scanner?.stop()
            scanner = null
            listener?.onScanFinished(true, null)
        }, durationMs.toLong().coerceIn(100, 10000))
    }

    override fun deviceSnapshot(): List<BackendDevice> {
        val snapshot = ArrayList<BackendDevice>()
        for ((id, info) in devices) {
            snapshot.add(describe(id, info, formats[id] ?: Format.MIDI1_BYTES))
        }
        for ((id, device) in bleDevices) {
            if (devices.containsKey(id)) continue
            snapshot.add(
                BackendDevice(
                    id = id,
                    name = device.name,
                    transport = "bluetooth_le",
                    identityStability = IdentityStability.PERSISTENT,
                    format = Format.MIDI1_BYTES,
                    defaultProtocol = MidiProtocol.MIDI1,
                    nativeProtocolCode = null,
                    metadataState = MetadataState.PARTIAL,
                    ports = null,
                    identity = HardwareIdentity.bluetooth(
                        device.address,
                        device.bondState == BluetoothDevice.BOND_BONDED,
                        device.name,
                    ),
                ),
            )
        }
        return snapshot
    }

    override fun openDevice(deviceId: String, callback: (BackendOpenResult) -> Unit) {
        val manager = midiManager
            ?: return callback(BackendOpenResult.Failure(ErrorCode.NATIVE_FAILURE, "MIDI service is not available"))
        val info = devices[deviceId]
        if (info != null) {
            if (openHandles.containsKey(deviceId)) {
                return callback(BackendOpenResult.Failure(ErrorCode.NATIVE_FAILURE, "device is already open"))
            }
            manager.openDevice(
                info,
                { device ->
                    if (device == null) {
                        callback(
                            BackendOpenResult.Failure(
                                ErrorCode.DEVICE_UNAVAILABLE,
                                "the native MIDI device could not be opened",
                            ),
                        )
                    } else {
                        val format = formats[deviceId] ?: Format.MIDI1_BYTES
                        val handle = AndroidDeviceHandle(deviceId, device, format)
                        openHandles[deviceId] = handle
                        val refreshed = describe(deviceId, info, format).copy(
                            metadataState = MetadataState.COMPLETE,
                            nativeConnection = NativeConnection.CONNECTED,
                        )
                        callback(BackendOpenResult.Success(handle, refreshed))
                    }
                },
                handler,
            )
            return
        }
        val bluetoothDevice = bleDevices[deviceId]
            ?: return callback(BackendOpenResult.Failure(ErrorCode.UNKNOWN_DEVICE, "unknown MIDI endpoint"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return callback(
                BackendOpenResult.Failure(
                    ErrorCode.PERMISSION_DENIED,
                    "BLUETOOTH_CONNECT is required to open a Bluetooth LE MIDI peripheral",
                ),
            )
        }
        try {
            manager.openBluetoothDevice(
                bluetoothDevice,
                { device ->
                    if (device == null) {
                        callback(
                            BackendOpenResult.Failure(
                                ErrorCode.DEVICE_UNAVAILABLE,
                                "the Bluetooth LE MIDI peripheral could not be opened",
                            ),
                        )
                    } else {
                        val handle = AndroidDeviceHandle(deviceId, device, Format.MIDI1_BYTES)
                        openHandles[deviceId] = handle
                        val described = describeBluetooth(deviceId, bluetoothDevice, device)
                        callback(BackendOpenResult.Success(handle, described))
                    }
                },
                handler,
            )
        } catch (e: SecurityException) {
            callback(BackendOpenResult.Failure(ErrorCode.PERMISSION_DENIED, e.message ?: "Bluetooth permission missing"))
        }
    }

    // ---------------------------------------------------------------------------------------
    // Discovery
    // ---------------------------------------------------------------------------------------

    private fun refreshDiscovery() {
        val manager = midiManager ?: return
        val found = LinkedHashMap<String, Pair<MidiDeviceInfo, Format>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for ((transport, format) in listOf(
                MidiManager.TRANSPORT_MIDI_BYTE_STREAM to Format.MIDI1_BYTES,
                MidiManager.TRANSPORT_UNIVERSAL_MIDI_PACKETS to Format.UMP,
            )) {
                val transportDevices = try {
                    manager.getDevicesForTransport(transport)
                } catch (e: SecurityException) {
                    emptySet<MidiDeviceInfo>()
                }
                for (info in transportDevices) {
                    val id = endpointId(identify(info), info.id, format)
                    found[id] = info to format
                }
            }
        } else {
            for (info in manager.devices) {
                found[endpointId(identify(info), info.id, Format.MIDI1_BYTES)] = info to Format.MIDI1_BYTES
            }
        }
        val previous = devices.keys.toSet()
        devices.clear()
        formats.clear()
        for ((id, pair) in found) {
            devices[id] = pair.first
            formats[id] = pair.second
        }
        // A native Bluetooth endpoint supersedes the advertisement-only record for the same
        // link identity: one peripheral remains one user-facing device.
        bleDevices.keys.toList().forEach { advertised ->
            if (devices.containsKey(advertised)) bleDevices.remove(advertised)
        }
        val current = devices.keys
        for (id in previous - current) {
            openHandles.remove(id)?.close()
            listener?.onDeviceLost(id)
        }
        for ((id, info) in devices) {
            val described = describe(id, info, formats[id] ?: Format.MIDI1_BYTES)
            if (previous.contains(id)) {
                listener?.onDeviceUpdated(described)
            } else {
                listener?.onDeviceFound(described)
            }
        }
    }

    private fun describe(deviceId: String, info: MidiDeviceInfo, format: Format): BackendDevice {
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

    private fun describeBluetooth(deviceId: String, device: BluetoothDevice, midi: MidiDevice): BackendDevice {
        val info = midi.info
        val identity = HardwareIdentity.bluetooth(
            device.address,
            device.bondState == BluetoothDevice.BOND_BONDED,
            device.name,
        )
        val ports = info.ports.map { port ->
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
            name = device.name,
            transport = "bluetooth_le",
            identityStability = stabilityOf(identity),
            format = Format.MIDI1_BYTES,
            defaultProtocol = MidiProtocol.MIDI1,
            nativeProtocolCode = null,
            metadataState = MetadataState.COMPLETE,
            nativeConnection = NativeConnection.CONNECTED,
            ports = ports,
            identity = identity,
        )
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

    /**
     * Builds the persistent hardware identity of one native endpoint.
     *
     * Only reliable hardware descriptors are used. The transient `MidiDeviceInfo` id is never part
     * of a persistent key; it is used only to build the endpoint id, which is explicitly
     * connection-scoped.
     */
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
                val device = bluetoothDevice(info)
                val bonded = device?.bondState == BluetoothDevice.BOND_BONDED
                HardwareIdentity.bluetooth(
                    device?.address,
                    bonded,
                    device?.name ?: properties.getString(MidiDeviceInfo.PROPERTY_NAME),
                )
            }
            MidiDeviceInfo.TYPE_VIRTUAL -> HardwareIdentity.virtual(
                properties.getString(MidiDeviceInfo.PROPERTY_NAME),
            )
            else -> HardwareIdentity.endpoint("midi-type-${info.type}")
        }
    }

    /** Reads `PROPERTY_USB_DEVICE` without opening the device or requesting permission. */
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

    /**
     * Reads the advertised serial when one is genuinely present.
     *
     * The descriptor's serial string is used first. `UsbDevice.serialNumber` may require a USB
     * permission grant that discovery must not request, so a refusal is treated as absent.
     */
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
        null
    } catch (e: RuntimeException) {
        null
    }

    /**
     * A server-scoped endpoint id: unique per current native endpoint, never persistent identity.
     *
     * Two identical serial-less instruments share one identity key but always keep distinct
     * endpoint ids, so they are never merged into one communication endpoint.
     */
    private fun endpointId(identity: BackendIdentity, nativeId: Int, format: Format): String {
        if (identity.scope == IdentityScope.BLUETOOTH) return identity.key
        val suffix = if (format == Format.UMP) ":ump" else ":bytes"
        return "${identity.key}#$nativeId$suffix"
    }

    private fun stabilityOf(identity: BackendIdentity): IdentityStability =
        if (identity.stable) IdentityStability.PERSISTENT else IdentityStability.EPHEMERAL


    private fun publishPortStatus(status: MidiDeviceStatus) {
        val info = status.deviceInfo
        val matching = devices.filterValues { it.id == info.id }.keys.toList()
        if (matching.isEmpty()) return
        for (deviceId in matching) {
            val handle = openHandles[deviceId]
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

    private fun startBleScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (scanner != null) return
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter: BluetoothAdapter = manager.adapter ?: return
        if (!adapter.isEnabled) return
        val bleScanner = BleMidiScanner(adapter) { device ->
            val identity = HardwareIdentity.bluetooth(
                device.address,
                device.bondState == BluetoothDevice.BOND_BONDED,
                device.name,
            )
            // The link identity is the user-facing endpoint: a later native endpoint for the same
            // peripheral replaces this advertisement record instead of adding a duplicate device.
            if (!bleDevices.containsKey(identity.key) && !devices.containsKey(identity.key)) {
                bleDevices[identity.key] = device
                listener?.onDeviceFound(
                    BackendDevice(
                        id = identity.key,
                        name = device.name,
                        transport = "bluetooth_le",
                        identityStability = stabilityOf(identity),
                        format = Format.MIDI1_BYTES,
                        defaultProtocol = MidiProtocol.MIDI1,
                        nativeProtocolCode = null,
                        metadataState = MetadataState.PARTIAL,
                        ports = null,
                        identity = identity,
                    ),
                )
            }
        }
        scanner = bleScanner
        bleScanner.start()
    }

    // ---------------------------------------------------------------------------------------

    private inner class AndroidDeviceHandle(
        override val deviceId: String,
        private val device: MidiDevice,
        override val format: Format,
    ) : BackendDeviceHandle {
        private val inputPorts = HashMap<Int, MidiInputPort>()
        private val outputPorts = HashMap<Int, MidiOutputPort>()
        private val readerCounts = HashMap<Int, Int>()
        private var closed = false

        fun holdsInput(portNumber: Int): Boolean = inputPorts.containsKey(portNumber)

        fun readersOf(portNumber: Int): Int = readerCounts[portNumber] ?: 0

        override fun openInputPort(port: BackendPort): BackendInputPort {
            val number = port.number
                ?: throw BackendException(ErrorCode.UNSUPPORTED_OPERATION, "port has no native number")
            if (closed) throw BackendException(ErrorCode.NATIVE_FAILURE, "device is closed")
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

        override fun openOutputPort(port: BackendPort, receiver: BackendReceiver): BackendOutputPort {
            val number = port.number
                ?: throw BackendException(ErrorCode.UNSUPPORTED_OPERATION, "port has no native number")
            if (closed) throw BackendException(ErrorCode.NATIVE_FAILURE, "device is closed")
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
                    // UMP arrives as big-endian words; hold a partial word until the next callback.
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
            try {
                device.close()
            } catch (e: Exception) {
                // Nothing else to release.
            }
            openHandles.remove(deviceId)
        }

        private inner class NativeInput(
            override val portId: String,
            private val native: MidiInputPort,
        ) : BackendInputPort {
            private var portClosed = false

            override fun send(payload: Payload, timestampNs: Long) {
                if (portClosed) {
                    throw BackendException(ErrorCode.NATIVE_FAILURE, "input port is closed")
                }
                val bytes = when (payload) {
                    is Payload.Bytes -> payload.bytes
                    is Payload.Words -> Ump.wordsToBytes(payload.words)
                }
                try {
                    native.send(bytes, 0, bytes.size, timestampNs)
                } catch (e: IllegalStateException) {
                    // The native pipe rejected the data after possibly accepting part of it.
                    throw BackendException(ErrorCode.WRITE_UNCERTAIN, e.message ?: "native write failed", uncertain = true)
                } catch (e: Exception) {
                    throw BackendException(ErrorCode.WRITE_UNCERTAIN, e.message ?: "native write failed", uncertain = true)
                }
            }

            override fun close() {
                if (portClosed) return
                portClosed = true
                // The device may remain open for readers after the last writer expires.
                // Forget this closed port so a later explicit write can reacquire it.
                inputPorts.entries.removeAll { it.value === native }
                try {
                    native.close()
                } catch (e: Exception) {
                    // Already closed.
                }
            }
        }
    }
}

/**
 * A bounded scan for Bluetooth LE devices advertising the MIDI service. Scanner lifecycle and
 * permissions stay inside the server; an emitted device is only a discovery result.
 */
private class BleMidiScanner(
    private val adapter: BluetoothAdapter,
    private val onFound: (BluetoothDevice) -> Unit,
) {
    private var scanning = false

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            onFound(device)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
        }
    }

    fun start() {
        if (scanning) return
        val scanner = adapter.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, callback)
            scanning = true
        } catch (e: SecurityException) {
            scanning = false
        }
    }

    fun stop() {
        if (!scanning) return
        scanning = false
        try {
            adapter.bluetoothLeScanner?.stopScan(callback)
        } catch (e: SecurityException) {
            // Permission was withdrawn; the scan is already unusable.
        }
    }
}
