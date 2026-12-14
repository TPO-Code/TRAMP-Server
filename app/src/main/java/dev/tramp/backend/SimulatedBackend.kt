package dev.tramp.backend

import dev.tramp.core.Clock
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
import dev.tramp.protocol.WireError

/**
 * Deterministic MIDI backend for development, conformance and automated tests.
 *
 * It models exactly the situations the server must handle without hardware: several endpoints,
 * several ports per endpoint, both payload formats, incoming and outgoing traffic, appearance and
 * disappearance, external port ownership, connection and transmission failures, unknown
 * metadata, and injected timing. Devices are marked [BackendDevice.simulated], and the server
 * only exposes this backend when simulation is deliberately enabled.
 */
class SimulatedBackend(private val clock: Clock) : MidiBackend {
    override val id: String = "simulated"
    override val displayName: String = "Simulated MIDI endpoints"
    override val simulated: Boolean = true

    private var listener: BackendListener? = null
    private val devices = LinkedHashMap<String, BackendDevice>()
    private val resolveOnOpen = HashMap<String, (BackendDevice) -> BackendDevice>()
    private val openFailure = HashMap<String, ErrorCode>()
    private val externalInputOwner = HashSet<String>()
    private val externalOutputReaders = HashSet<String>()
    private val sendFailures = LinkedHashMap<String, SendFailure>()
    private val portOpenFailures = HashSet<String>()
    private val handles = LinkedHashMap<String, SimulatedDeviceHandle>()
    private val openInputs = HashSet<String>()
    private val openOutputReaders = HashMap<String, Int>()
    private val sent = ArrayList<RecordedSend>()

    override fun start(listener: BackendListener) {
        this.listener = listener
    }

    override fun stop() {
        handles.values.forEach { it.close() }
        handles.clear()
        openInputs.clear()
        openOutputReaders.clear()
        listener = null
    }

    override fun rescan(durationMs: Int) {
        val target = listener
        if (target == null) {
            return
        }
        // A simulated scan is instantaneous but still reports completion through the callback.
        target.onScanFinished(true, null)
    }

    override fun deviceSnapshot(): List<BackendDevice> = synchronized(this) { devices.values.toList() }

    override fun openDevice(deviceId: String, callback: (BackendOpenResult) -> Unit) {
        val result = synchronized(this) {
            val device = devices[deviceId]
            val failure = openFailure[deviceId]
            if (failure != null) {
                BackendOpenResult.Failure(failure, "simulated open failure for $deviceId")
            } else if (device == null) {
                BackendOpenResult.Failure(ErrorCode.UNKNOWN_DEVICE, "unknown simulated device $deviceId")
            } else if (handles.containsKey(deviceId)) {
                // The server reference-counts native devices; a second open is a programming error.
                BackendOpenResult.Failure(ErrorCode.NATIVE_FAILURE, "device is already open")
            } else {
                val resolved = resolveOnOpen[deviceId]?.invoke(device) ?: device
                if (resolved != device) devices[deviceId] = resolved
                val handle = SimulatedDeviceHandle(resolved)
                handles[deviceId] = handle
                BackendOpenResult.Success(handle, resolved.copy(nativeConnection = NativeConnection.CONNECTED))
            }
        }
        callback(result)
    }

    // -----------------------------------------------------------------------------------------
    // Test and development controls
    // -----------------------------------------------------------------------------------------

    fun addDevice(device: BackendDevice) {
        synchronized(this) { devices[device.id] = device }
        val target = listener ?: return
        target.onDeviceFound(device)
        // A simulated endpoint reports complete port status immediately: nothing is externally owned.
        device.ports?.forEach {
            target.onPortStatus(device.id, BackendPortStatus(known = true))
        }
    }

    fun removeDevice(deviceId: String) {
        synchronized(this) {
            devices.remove(deviceId)
            handles[deviceId]?.closeInternal()
            handles.remove(deviceId)
            openInputs.removeIf { it.startsWith("$deviceId/") }
            openOutputReaders.keys.removeIf { it.startsWith("$deviceId/") }
            externalInputOwner.removeIf { it.startsWith("$deviceId/") }
            externalOutputReaders.removeIf { it.startsWith("$deviceId/") }
        }
        listener?.onDeviceLost(deviceId)
    }

    fun updateDevice(device: BackendDevice) {
        synchronized(this) { devices[device.id] = device }
        listener?.onDeviceUpdated(device)
    }

    fun setResolveOnOpen(deviceId: String, resolve: (BackendDevice) -> BackendDevice) {
        synchronized(this) { resolveOnOpen[deviceId] = resolve }
    }

    fun setOpenFailure(deviceId: String, code: ErrorCode?) {
        synchronized(this) {
            if (code == null) openFailure.remove(deviceId) else openFailure[deviceId] = code
        }
    }

    fun setExternalInputOwner(deviceId: String, portId: String, owned: Boolean) {
        val key = portKey(deviceId, portId)
        synchronized(this) {
            if (owned) externalInputOwner.add(key) else externalInputOwner.remove(key)
        }
        listener?.onPortStatus(
            deviceId,
            BackendPortStatus(
                externalInputOwner = owned,
                externalOutputReaders = synchronized(this) { externalOutputReaders.contains(key) },
                known = true,
            ),
        )
    }

    fun setExternalOutputReaders(deviceId: String, portId: String, readers: Boolean) {
        val key = portKey(deviceId, portId)
        synchronized(this) {
            if (readers) externalOutputReaders.add(key) else externalOutputReaders.remove(key)
        }
        listener?.onPortStatus(
            deviceId,
            BackendPortStatus(
                externalInputOwner = synchronized(this) { externalInputOwner.contains(key) },
                externalOutputReaders = readers,
                known = true,
            ),
        )
    }

    fun injectData(deviceId: String, portId: String, payload: Payload, timestampNs: Long? = clock.monoNs()) {
        val receivers = synchronized(this) {
            handles[deviceId]?.outputReceivers(portId)?.toList() ?: emptyList()
        }
        receivers.forEach { it.onData(payload, timestampNs) }
    }

    fun injectFlush(deviceId: String, portId: String) {
        val receivers = synchronized(this) {
            handles[deviceId]?.outputReceivers(portId)?.toList() ?: emptyList()
        }
        receivers.forEach { it.onFlush() }
    }

    /** Makes the next send on a port fail. `afterBytes > 0` means a partial, uncertain write. */
    fun failNextSend(deviceId: String, portId: String, afterBytes: Int = 0, code: ErrorCode = ErrorCode.NATIVE_FAILURE) {
        synchronized(this) {
            sendFailures[portKey(deviceId, portId)] = SendFailure(afterBytes, code)
        }
    }

    /** Makes opening a native port fail, as an externally occupied port does. */
    fun setPortOpenFailure(deviceId: String, portId: String, code: ErrorCode?) {
        val key = portKey(deviceId, portId)
        synchronized(this) {
            if (code == null) portOpenFailures.remove(key) else portOpenFailures.add(key)
        }
    }

    fun sentTransactions(deviceId: String? = null, portId: String? = null): List<RecordedSend> =
        synchronized(this) {
            sent.filter { (deviceId == null || it.deviceId == deviceId) && (portId == null || it.portId == portId) }
        }

    fun clearSent() {
        synchronized(this) { sent.clear() }
    }

    fun openDeviceIds(): Set<String> = synchronized(this) { handles.keys.toSet() }

    fun openInputPortIds(): Set<String> = synchronized(this) { openInputs.toSet() }

    fun openOutputPortIds(): Set<String> = synchronized(this) { openOutputReaders.keys.toSet() }

    // -----------------------------------------------------------------------------------------

    private fun portKey(deviceId: String, portId: String) = "$deviceId/$portId"

    private data class SendFailure(val afterBytes: Int, val code: ErrorCode)

    data class RecordedSend(
        val deviceId: String,
        val portId: String,
        val payload: Payload,
        val timestampNs: Long,
    )

    private inner class SimulatedDeviceHandle(private val info: BackendDevice) : BackendDeviceHandle {
        private val sdev = info
        private val inputPorts = LinkedHashMap<String, SimulatedInputPort>()
        private val outputPorts = LinkedHashMap<String, SimulatedOutputPort>()
        private var closed = false

        override val deviceId: String get() = sdev.id

        override val format: Format get() = sdev.format

        override fun openInputPort(port: BackendPort): BackendInputPort = synchronized(this@SimulatedBackend) {
            if (closed) throw BackendException(ErrorCode.NATIVE_FAILURE, "device is closed")
            val key = portKey(sdev.id, port.id)
            if (portOpenFailures.contains(key)) {
                throw BackendException(ErrorCode.DEVICE_BUSY, "injected native input open failure on ${port.id}")
            }
            if (externalInputOwner.contains(key)) {
                throw BackendException(ErrorCode.DEVICE_BUSY, "native input port is owned by another application")
            }
            if (openInputs.contains(key)) {
                throw BackendException(ErrorCode.DEVICE_BUSY, "native input port is already open")
            }
            openInputs.add(key)
            val portHandle = SimulatedInputPort(port.id)
            inputPorts[port.id] = portHandle
            portHandle
        }

        override fun openOutputPort(port: BackendPort, receiver: BackendReceiver): BackendOutputPort =
            synchronized(this@SimulatedBackend) {
                if (closed) throw BackendException(ErrorCode.NATIVE_FAILURE, "device is closed")
                val key = portKey(sdev.id, port.id)
                val count = openOutputReaders[key] ?: 0
                openOutputReaders[key] = count + 1
                val portHandle = SimulatedOutputPort(port.id, count, receiver)
                outputPorts["${port.id}#${portHandle.index}"] = portHandle
                portHandle
            }

        fun outputReceivers(portId: String): List<BackendReceiver> = synchronized(this) {
            outputPorts.values.filter { it.portId == portId && !it.closed }.map { it.receiver }
        }

        override fun close() {
            synchronized(this@SimulatedBackend) {
                if (closed) return
                closeInternal()
                handles.remove(sdev.id)
            }
        }

        fun closeInternal() {
            closed = true
            inputPorts.values.toList().forEach { it.closeInternal() }
            outputPorts.values.toList().forEach { it.closeInternal() }
            inputPorts.clear()
            outputPorts.clear()
        }

        private inner class SimulatedInputPort(override val portId: String) : BackendInputPort {
            private var portClosed = false

            override fun send(payload: Payload, timestampNs: Long) {
                val failure: SendFailure?
                synchronized(this@SimulatedBackend) {
                    if (portClosed) throw BackendException(ErrorCode.NATIVE_FAILURE, "input port is closed")
                    failure = sendFailures.remove(portKey(sdev.id, portId))
                    if (failure == null) {
                        sent.add(RecordedSend(sdev.id, portId, payload, timestampNs))
                    }
                }
                if (failure != null) {
                    throw BackendException(
                        failure.code,
                        "injected send failure on $portId after ${failure.afterBytes} bytes",
                        uncertain = failure.afterBytes > 0,
                    )
                }
            }

            override fun close() {
                closeInternal()
            }

            fun closeInternal() {
                portClosed = true
                synchronized(this@SimulatedBackend) {
                    openInputs.remove(portKey(sdev.id, portId))
                    inputPorts.remove(portId)
                }
            }
        }

        private inner class SimulatedOutputPort(
            val portId: String,
            val index: Int,
            val receiver: BackendReceiver,
        ) : BackendOutputPort {
            var closed = false

            override fun close() {
                closeInternal()
            }

            fun closeInternal() {
                synchronized(this@SimulatedBackend) {
                    if (closed) return
                    closed = true
                    val key = portKey(sdev.id, portId)
                    val count = (openOutputReaders[key] ?: 1) - 1
                    if (count <= 0) openOutputReaders.remove(key) else openOutputReaders[key] = count
                    outputPorts.remove("$portId#$index")
                }
            }
        }
    }

    companion object {
        /**
         * Standard deterministic topology used by tests, development builds and the first
         * hardware-free end-to-end run: a MIDI 1.0 byte-stream synth, a UMP synth and a partially
         * known Bluetooth endpoint.
         */
        fun standardTopology(): List<BackendDevice> = listOf(
            BackendDevice(
                id = "sim:synth-a",
                name = "Simulated synth A",
                transport = "simulated",
                identityStability = IdentityStability.PERSISTENT,
                format = Format.MIDI1_BYTES,
                defaultProtocol = MidiProtocol.MIDI1,
                nativeProtocolCode = null,
                metadataState = MetadataState.COMPLETE,
                nativeConnection = NativeConnection.UNKNOWN,
                availability = Availability.AVAILABLE,
                simulated = true,
                ports = listOf(
                    BackendPort("in0", PortDirection.INPUT, 0, "Sim in"),
                    BackendPort("out0", PortDirection.OUTPUT, 0, "Sim out"),
                ),
                identity = BackendIdentity(
                    key = "sim:synth-a",
                    scope = IdentityScope.VIRTUAL,
                    stable = true,
                    manufacturer = "TRAMP",
                    model = "Simulated synth A",
                ),
            ),
            BackendDevice(
                id = "sim:ump-b",
                name = "Simulated UMP synth B",
                transport = "simulated",
                identityStability = IdentityStability.PERSISTENT,
                format = Format.UMP,
                defaultProtocol = MidiProtocol.MIDI2,
                nativeProtocolCode = 17,
                metadataState = MetadataState.COMPLETE,
                nativeConnection = NativeConnection.UNKNOWN,
                availability = Availability.AVAILABLE,
                simulated = true,
                ports = listOf(
                    BackendPort("in0", PortDirection.INPUT, 0, "UMP in"),
                    BackendPort("in1", PortDirection.INPUT, 1, "UMP aux in"),
                    BackendPort("out0", PortDirection.OUTPUT, 0, "UMP out"),
                ),
                identity = BackendIdentity(
                    key = "sim:ump-b",
                    scope = IdentityScope.VIRTUAL,
                    stable = true,
                    manufacturer = "TRAMP",
                    model = "Simulated UMP synth B",
                ),
            ),
            BackendDevice(
                id = "sim:ble-c",
                name = null,
                transport = "simulated",
                identityStability = IdentityStability.UNCERTAIN,
                format = Format.UNKNOWN,
                defaultProtocol = MidiProtocol.UNKNOWN,
                nativeProtocolCode = null,
                metadataState = MetadataState.PARTIAL,
                nativeConnection = NativeConnection.UNKNOWN,
                availability = Availability.AVAILABLE,
                simulated = true,
                ports = null,
                identity = BackendIdentity(
                    key = "sim:ble-c",
                    scope = IdentityScope.VIRTUAL,
                    stable = true,
                    manufacturer = "TRAMP",
                    model = "Simulated partially known endpoint",
                ),
            ),
        )
    }
}
