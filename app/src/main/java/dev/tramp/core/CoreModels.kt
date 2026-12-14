package dev.tramp.core

import dev.tramp.backend.BackendDevice
import dev.tramp.backend.BackendDeviceHandle
import dev.tramp.backend.BackendInputPort
import dev.tramp.backend.BackendOutputPort
import dev.tramp.backend.BackendPort
import dev.tramp.backend.MidiBackend
import dev.tramp.protocol.Capabilities
import dev.tramp.protocol.Format
import dev.tramp.protocol.Limits
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.Timers
import dev.tramp.protocol.WireError
import dev.tramp.protocol.Json
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Two clocks, deliberately separate.
 *
 * MIDI timestamps and scheduling use the server's monotonic MIDI clock and are only meaningful
 * within one server epoch. Lease and connection expiry use a suspend-aware monotonic clock.
 * Values from the two clocks are never subtracted from one another.
 */
interface Clock {
    fun monoNs(): Long
    fun leaseNs(): Long
}

/** The process clock used by the foreground service. */
class SystemClock : Clock {
    override fun monoNs(): Long = System.nanoTime()

    override fun leaseNs(): Long = android.os.SystemClock.elapsedRealtimeNanos()
}

/** A clock implementation that does not depend on Android, used by tests and the JVM binding. */
class ManualClock(private var mono: Long = 0L, private var lease: Long = 0L) : Clock {
    @Synchronized
    override fun monoNs(): Long = mono

    @Synchronized
    override fun leaseNs(): Long = lease

    @Synchronized
    fun advance(nanos: Long) {
        require(nanos >= 0) { "time only moves forward" }
        mono += nanos
        lease += nanos
    }
}

/**
 * The link a session arrived over. The core treats every value identically: registry, leases,
 * routing and scheduling never depend on it; only the welcome reports it.
 */
enum class TransportKind(val wire: String) {
    LOCAL_IPC("local"),
    NETWORK("network"),
    BLUETOOTH("bluetooth"),
    USB("usb"),
}

/** Result of handing a record to a client transport. */
enum class SendResult {
    OK,

    /** The client is not consuming fast enough; control messages must not wait behind data. */
    CONGESTED,

    /** The transport is gone. */
    FAILED,
}

interface ConnectionSink {
    fun send(record: ByteArray): SendResult
    fun close()
}

/**
 * A connection request as established by a transport adapter.
 *
 * [authorizeHello] implements the transport's own authorization policy: the local Binder
 * adapter has already verified the caller UID/signature, while the network adapter compares the
 * access token carried in `hello`. The core never bypasses this check.
 */
class ConnectionRequest(
    val transport: TransportKind,
    val clientName: String,
    val authorized: Boolean,
    val authorizeHello: (Json.Obj) -> HelloAuthorization = { HelloAuthorization.Allowed },
    /** Platform link identity when the transport knows one (Bluetooth address, USB serial). */
    val transportIdentity: String? = null,
    /** True when the transport protects the link (TLS, encrypted Bluetooth). */
    val secureLink: Boolean = transport != TransportKind.LOCAL_IPC,
    /** Extra fields for the welcome, merged after the core's own (transport, credential). */
    val welcomeExtra: () -> Json.Obj = { Json.obj() },
    /** The trusted client this session authenticated as, once `hello` succeeded. */
    val grantedClientId: () -> String? = { null },
    /** True when this connection asked only to identify the server (§2.10). */
    val probeOnly: () -> Boolean = { false },
)

/**
 * The outcome of a transport's `hello` authorisation policy.
 *
 * [Allowed] and [Denied] are immediate. [Deferred] means the flow is interactive: the core sends
 * the pending event and waits for [DeferredHelloAuthorization.begin]'s callback before it either
 * completes negotiation or rejects the request. Nothing but `auth.cancel` and `connection.close`
 * is accepted while a connection is in that state.
 */
sealed class HelloAuthorization {
    object Allowed : HelloAuthorization()
    data class Denied(val error: WireError) : HelloAuthorization()
    data class Deferred(val authorization: DeferredHelloAuthorization) : HelloAuthorization()
}

/**
 * One interactive authorisation request as the core sees it.
 *
 * [pendingEvent] is the `auth.pending` event body. [begin] starts the user-facing flow and must
 * invoke its callback exactly once, from any thread, with null when the request was approved or
 * the rejection to report. [cancel] withdraws the request when the connection ends or the client
 * cancels it; [expire] withdraws it when the server's deadline passes.
 */
class DeferredHelloAuthorization(
    val pendingEvent: Json.Obj,
    val begin: (complete: (WireError?) -> Unit) -> Unit,
    val cancel: () -> Unit,
    val expire: () -> Unit = cancel,
)

/** The terminal state of an interactive authorisation request. */
enum class AuthorisationState(val wire: String) {
    PENDING("pending"),
    APPROVED("approved"),
    DENIED("denied"),
    EXPIRED("expired"),
    CANCELLED("cancelled"),
}

data class CoreSettings(
    val serverId: String,
    val epoch: String,
    val limits: Limits = Limits(),
    val timers: Timers = Timers(),
    val maxConnections: Int = 32,
    val writeExecutionDeadlineMs: Long = 5000,
    val writeHistoryMax: Int = 4096,
    val writeHistoryTtlMs: Long = 60000,
    val lateSubmitGraceMs: Long = 5000,
    val tickIntervalMs: Long = 250,
    /** Remote transports that are listening now, reported as `capabilities.transports`. */
    val transports: List<String> = listOf("network"),
    /** Human-readable display name. Never an identity; clients key trust on `serverId`. */
    val serverName: String = "",
    /** How long an interactive authorisation request stays pending. */
    val authorisationMs: Long = 120_000,
    /** Re-requesting within this window reuses the existing request and notification. */
    val authorisationReaskMs: Long = 5_000,
    /** A denied identity is not offered again for this long. */
    val authorisationCooldownMs: Long = 30_000,
    /** Bounded number of simultaneously pending interactive requests. */
    val maxPendingAuthorisations: Int = 3,
    /** How long a lost endpoint stays listed as unavailable before it is removed. */
    val deviceRetentionMs: Long = 300_000L,
) {
    /** True when at least one simulated backend is present; the server then advertises it. */
    fun capabilities(backends: List<MidiBackend>): Capabilities = Capabilities(
        scheduledWrite = true,
        snapshot = false,
        deviceWatch = true,
        simulatedBackend = backends.any { it.simulated },
        transports = transports,
    )
}

/** Coarse status for the service UI and diagnostics. */
data class CoreStatus(
    val serverId: String,
    val epoch: String,
    val running: Boolean,
    val connections: Int,
    val knownDevices: Int,
    val availableDevices: Int,
    val openDevices: Int,
    val activeLeases: Int,
    val activeStreams: Int,
    val pendingWrites: Int,
    val revision: String,
    val backends: List<String>,
)

// ---------------------------------------------------------------------------------------------
// Per-device runtime state: native resources are reference-counted per port and released as
// soon as the last lease (input) or lease (output) that needs them is gone.
// ---------------------------------------------------------------------------------------------

internal class DeviceRuntime {
    var handle: BackendDeviceHandle? = null
    var opening = false
    var probeCount = 0
    val waiters = ArrayList<OpenWaiter>()
    val writers = LinkedHashMap<String, NativeWriter>()
    val readers = LinkedHashMap<String, NativeReader>()
}

internal class OpenWaiter(
    val connectionId: String,
    val deadlineLeaseNs: Long,
    val callback: (WireError?) -> Unit,
)

internal class NativeWriter(val port: BackendPort, val native: BackendInputPort) {
    var leaseCount = 0
    var broken = false
    val pending = ArrayList<PendingWrite>()
}

internal class NativeReader(val port: BackendPort, val native: BackendOutputPort) {
    var leaseCount = 0
    val streamIds = LinkedHashSet<String>()
    var closed = false
}

internal class DeviceEntry(
    val backend: MidiBackend,
    var device: BackendDevice,
) {
    val deviceId: String get() = device.id
    var revision: ULong = 0uL
    var lastSeenNs: ULong? = null
    var available: Boolean = false
    var removed: Boolean = false
    var externalInputOwner: Boolean = false
    var externalOutputReaders: Boolean = false
    var portStatusKnown: Boolean = false
    var refreshedFormat: Format? = null
    /** Lease-clock instant at which this endpoint became unavailable, used for retention. */
    var lostAtLeaseNs: Long? = null
    val runtime = DeviceRuntime()
    /** Persistent hardware identity of the endpoint; never the endpoint id. */
    val identityKey: String get() = device.identity.key
}

internal class Lease(
    val leaseId: String,
    val handleId: String,
    val portId: String,
    val direction: PortDirection,
    var deadlineLeaseNs: Long,
) {
    var active = true
    fun remainingMs(nowLeaseNs: Long): Long = maxOf(0L, (deadlineLeaseNs - nowLeaseNs) / 1_000_000L)
}

internal class HandleState(
    val handleId: String,
    val deviceId: String,
    val connectionId: String,
) {
    var closed = false
    val leases = LinkedHashMap<String, Lease>()
}

internal class StreamState(
    val streamId: String,
    val handleId: String,
    val deviceId: String,
    val portId: String,
    val format: Format,
) {
    var sequence = 0L
    var closed = false
    val reassembler = dev.tramp.protocol.UmpReassembler()
}

internal enum class WriteState(val wire: String) {
    STAGING("staging"),
    ACCEPTED("accepted"),
    SUBMITTING("submitting"),
    SUBMITTED("submitted"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    UNCERTAIN("uncertain");

    val terminal: Boolean
        get() = this == SUBMITTED || this == CANCELLED || this == FAILED || this == UNCERTAIN
}

internal class WriteEntry(
    val writeId: String,
    val handleId: String,
    val deviceId: String,
    val portId: String,
    val format: Format,
) {
    var state: WriteState = WriteState.STAGING
    var error: WireError? = null
    var completedLeaseNs: Long = 0L
    var acceptedSeq: Long = 0L
    var dueNs: Long = 0L
    var submittedAtNs: Long? = null
}

internal class PendingWrite(
    val writeId: String,
    val payload: dev.tramp.protocol.Payload,
    val dueNs: Long,
    val scheduled: Boolean,
)

internal class StagedWrite(
    val entry: WriteEntry,
    val totalBytes: Int,
    val atNs: Long?,
    val startedLeaseNs: Long,
) {
    var receivedBytes = 0
    var lastProgressLeaseNs: Long = startedLeaseNs
    var buffer = ByteArray(totalBytes)
    var cancelled = false
}

internal class ConnectionState(
    val connectionId: String,
    val request: ConnectionRequest,
    val sink: ConnectionSink,
) {
    var negotiated = false
    /** Set while an interactive `hello` waits for the operator's decision. */
    var pendingAuthorization: PendingHello? = null
    /** True once an identification probe answered; no other request is accepted afterwards. */
    var identifiedOnly = false
    var version: dev.tramp.protocol.Version? = null
    var formats: Set<Format> = emptySet()
    var lastActivityLeaseNs = 0L
    var closed = false
    /** The trusted client this session authenticated as, once `hello` succeeded. */
    var clientId: String? = null
    val handles = LinkedHashMap<String, HandleState>()
    val streams = LinkedHashMap<String, StreamState>()
    val staged = LinkedHashMap<String, StagedWrite>()
    val writes = LinkedHashMap<String, WriteEntry>()
    val scans = LinkedHashSet<String>()
}

/**
 * A deferred `hello` waiting for approval. Held by both the connection and the core so expiry,
 * cancellation and completion all have exactly one owner.
 */
internal class PendingHello(
    val connectionId: String,
    val requestId: String,
    val requestBody: Json.Obj,
    val deferred: DeferredHelloAuthorization,
    val deadlineLeaseNs: Long,
    val identityKey: String,
    val pendingId: String,
) {
    var completed = false
    var cancelled = false
}

/** Factory for the production single-threaded core executor. */
fun singleThreadExecutor(): ExecutorService =
    Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "tramp-core") }
