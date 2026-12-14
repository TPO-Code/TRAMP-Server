package dev.tramp.backend

import dev.tramp.protocol.Availability
import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Format
import dev.tramp.protocol.IdentityStability
import dev.tramp.protocol.MetadataState
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.NativeConnection
import dev.tramp.protocol.Payload
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.WireError

/**
 * The boundary between the transport-independent server core and a native MIDI provider.
 *
 * Discovery never opens a device: [openDevice] is called only when a client explicitly asks for
 * access, a probe, or an operation that implies access. A backend never connects to hardware on
 * its own, and never reconnects a device that disappeared.
 */
interface MidiBackend {
    val id: String
    val displayName: String

    /** True for the deterministic simulated backend; it must not appear in normal production use. */
    val simulated: Boolean get() = false

    /** Formats this backend can actually expose. UMP is absent where the platform cannot support it. */
    val supportedFormats: Set<Format>
        get() = setOf(Format.MIDI1_BYTES, Format.UMP)

    fun start(listener: BackendListener)

    fun stop()

    /** Requests a bounded native discovery pass. Completion is reported by [BackendListener.onScanFinished]. */
    fun rescan(durationMs: Int)

    /** Current native endpoints, without opening any of them. */
    fun deviceSnapshot(): List<BackendDevice>

    /** Opens the native device on demand. The callback may run on any thread. */
    fun openDevice(deviceId: String, callback: (BackendOpenResult) -> Unit)
}

interface BackendListener {
    fun onDeviceFound(device: BackendDevice)

    /** The endpoint is no longer reachable. It stays known to clients with unavailable status. */
    fun onDeviceLost(deviceId: String)

    /** Metadata or availability changed without the endpoint disappearing. */
    fun onDeviceUpdated(device: BackendDevice)

    fun onPortStatus(deviceId: String, status: BackendPortStatus)

    fun onScanFinished(ok: Boolean, error: WireError?)
}

data class BackendPort(
    val id: String,
    val direction: PortDirection,
    val number: Int?,
    val name: String?,
)

/**
 * A native endpoint as the backend currently knows it.
 *
 * [ports] is null when ports are not yet known (unopened Bluetooth LE MIDI peripherals), and an
 * empty list when the endpoint is known to have none. [format] and [defaultProtocol] are reported
 * honestly, including [Format.UNKNOWN] and [MidiProtocol.UNKNOWN].
 */
data class BackendDevice(
    val id: String,
    val name: String?,
    val transport: String,
    val identityStability: IdentityStability,
    val format: Format,
    val defaultProtocol: MidiProtocol,
    val nativeProtocolCode: Int?,
    val metadataState: MetadataState,
    val nativeConnection: NativeConnection = NativeConnection.UNKNOWN,
    val availability: Availability = Availability.AVAILABLE,
    val simulated: Boolean = false,
    val ports: List<BackendPort>?,
    /** Persistent hardware identity observed by the backend; see [HardwareIdentity]. */
    val identity: BackendIdentity = BackendIdentity.ephemeral(id),
)

data class BackendPortStatus(
    /** An application outside TRAMP holds the native sending port. */
    val externalInputOwner: Boolean = false,
    /** Applications outside TRAMP are reading the native receiving port. */
    val externalOutputReaders: Boolean = false,
    val known: Boolean = false,
)

sealed class BackendOpenResult {
    data class Success(val handle: BackendDeviceHandle, val device: BackendDevice) : BackendOpenResult()
    data class Failure(val code: ErrorCode, val message: String) : BackendOpenResult()
}

/** A native error with a definite or uncertain submission outcome. */
class BackendException(
    val code: ErrorCode,
    message: String,
    val uncertain: Boolean = false,
) : Exception(message)

interface BackendDeviceHandle {
    val deviceId: String

    /** The format the native endpoint actually provides; may refine discovery metadata. */
    val format: Format

    /** Opens the native sending port. Throws [BackendException] when it cannot be acquired. */
    fun openInputPort(port: BackendPort): BackendInputPort

    /** Opens the native receiving port and attaches [receiver]. */
    fun openOutputPort(port: BackendPort, receiver: BackendReceiver): BackendOutputPort

    fun close()
}

interface BackendInputPort {
    val portId: String

    /**
     * Hands one complete transaction to the native API.
     *
     * Implementations must not accept partial data; a definite rejection before any byte is
     * handed off throws [BackendException] with `uncertain = false`, and a failure after data was
     * handed off throws with `uncertain = true`.
     */
    fun send(payload: Payload, timestampNs: Long)

    fun close()
}

interface BackendOutputPort {
    fun close()
}

/** Receives native MIDI data. Callbacks may arrive on any thread and are never packet boundaries. */
interface BackendReceiver {
    fun onData(payload: Payload, timestampNs: Long?)
    fun onFlush()
}
