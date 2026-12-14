package dev.tramp.core

import dev.tramp.backend.BackendDevice
import dev.tramp.backend.BackendDeviceHandle
import dev.tramp.backend.BackendException
import dev.tramp.backend.BackendInputPort
import dev.tramp.backend.BackendListener
import dev.tramp.backend.BackendOpenResult
import dev.tramp.backend.BackendOutputPort
import dev.tramp.backend.BackendPort
import dev.tramp.backend.BackendPortStatus
import dev.tramp.backend.BackendReceiver
import dev.tramp.backend.MidiBackend
import dev.tramp.protocol.Availability
import dev.tramp.protocol.Base64Codec
import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Format
import dev.tramp.protocol.DeviceIdentity
import dev.tramp.protocol.IdentityInfo
import dev.tramp.protocol.IdentityScope
import dev.tramp.protocol.Json
import dev.tramp.protocol.JsonError
import dev.tramp.protocol.LeaseInfo
import dev.tramp.protocol.LeaseState
import dev.tramp.protocol.Midi1Validator
import dev.tramp.protocol.MidiValidation
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.NativeConnection
import dev.tramp.protocol.Payload
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.PortInfo
import dev.tramp.protocol.PortOccupancy
import dev.tramp.protocol.ResolutionState
import dev.tramp.protocol.Protocol
import dev.tramp.protocol.Record
import dev.tramp.protocol.RecordError
import dev.tramp.protocol.U64
import dev.tramp.protocol.Ump
import dev.tramp.protocol.Version
import dev.tramp.protocol.Wire
import dev.tramp.protocol.WireError
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asBool
import dev.tramp.protocol.asLong
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.encode
import dev.tramp.protocol.optionalLong
import dev.tramp.protocol.optionalString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import dev.tramp.protocol.splitPayload
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService

/**
 * The transport-independent TRAMP server.
 *
 * All state is owned by a single logical thread. Transports and native callbacks post work to
 * that thread, which serialises every acquisition, release, write and expiry without locks. In
 * production the executor is a single-threaded service; tests construct the core without an
 * executor so everything runs inline and deterministically against a manual clock.
 *
 * Physical resources are reference-counted per native port: a native input port exists while at
 * least one write lease needs it, a native output port while at least one read lease needs it,
 * and the native device only while some port or probe needs it.
 */
class ServerCore(
    private val backends: List<MidiBackend>,
    private val clock: Clock,
    private var settings: CoreSettings,
    private val executor: ExecutorService? = null,
    private val log: (String) -> Unit = {},
    /** Persistent identity records. Only hardware identity and descriptive metadata are stored. */
    private val identityPersistence: IdentityPersistence = MemoryIdentityPersistence(),
) {
    private val coreThread = ThreadLocal.withInitial { false }
    private val connections = LinkedHashMap<String, ConnectionState>()
    private val devices = LinkedHashMap<String, DeviceEntry>()
    private val pendingScans = LinkedHashMap<String, PendingScan>()
    /**
     * Remembered and observed hardware identities. Never contains availability, handles or
     * resources; endpoint state lives only in [devices] and is never persisted.
     */
    private val identities = LinkedHashMap<String, IdentityRecord>()
    /** Last published identity JSON per key, so unchanged records do not emit events. */
    private val identitySignatures = HashMap<String, String>()
    private var revision: ULong = 0uL
    private var idCounter: Long = 0
    private var acceptanceCounter: Long = 0
    private var running = false
    private var identityStoreDirty = false

    private class PendingScan(val connectionId: String, val scanId: String, var remaining: Int)

    // -----------------------------------------------------------------------------------------
    // Threading
    // -----------------------------------------------------------------------------------------

    private fun <T> runCore(block: () -> T): T {
        val exec = executor
        if (exec == null || coreThread.get()) return block()
        return exec.submit(Callable { withCoreThread(block) }).get()
    }

    private fun <T> withCoreThread(block: () -> T): T {
        val previous = coreThread.get()
        coreThread.set(true)
        return try {
            block()
        } finally {
            coreThread.set(previous)
        }
    }

    private fun post(block: () -> Unit) {
        val exec = executor
        if (exec == null || coreThread.get()) {
            block()
            return
        }
        exec.execute { withCoreThread(block) }
    }

    private fun nextId(prefix: String): String = "$prefix${++idCounter}"

    // -----------------------------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------------------------

    fun start() = runCore {
        if (running) return@runCore
        running = true
        loadIdentityStore()
        for (backend in backends) {
            val listener = object : BackendListener {
                override fun onDeviceFound(device: BackendDevice) = post { upsertDevice(backend, device, lost = false) }

                override fun onDeviceLost(deviceId: String) = post { markDeviceLost(deviceId) }

                override fun onDeviceUpdated(device: BackendDevice) = post { upsertDevice(backend, device, lost = false) }

                override fun onPortStatus(deviceId: String, status: BackendPortStatus) =
                    post { applyPortStatus(deviceId, status) }

                override fun onScanFinished(ok: Boolean, error: WireError?) =
                    post { completeScan(backend.id, ok, error) }
            }
            backend.start(listener)
            for (device in backend.deviceSnapshot()) {
                upsertDevice(backend, device, lost = false)
            }
        }
    }

    fun stop() = runCore {
        if (!running) return@runCore
        for (connection in connections.values.toList()) {
            closeConnectionInternal(connection, "server stopping")
        }
        for (entry in devices.values.toList()) {
            releaseAllNative(entry)
        }
        for (backend in backends) {
            backend.stop()
        }
        persistIdentityStore(force = true)
        devices.clear()
        connections.clear()
        pendingScans.clear()
        running = false
    }

    fun isRunning(): Boolean = running

    /** Updates the advisory `capabilities.transports` list when listeners are enabled or stopped. */
    fun setEnabledTransports(transports: List<String>) = runCore {
        settings = settings.copy(transports = transports)
        Unit
    }

    // -----------------------------------------------------------------------------------------
    // Connection entry points (called from transport threads)
    // -----------------------------------------------------------------------------------------

    fun openConnection(request: ConnectionRequest, sink: ConnectionSink): String? = runCore {
        if (connections.size >= settings.maxConnections) {
            sink.close()
            return@runCore null
        }
        val connectionId = nextId("connection-")
        val connection = ConnectionState(connectionId, request, sink)
        connection.lastActivityLeaseNs = clock.leaseNs()
        connections[connectionId] = connection
        connectionId
    }

    fun handleRecord(connectionId: String, record: String) = runCore {
        val connection = connections[connectionId] ?: return@runCore
        if (connection.closed) return@runCore
        connection.lastActivityLeaseNs = clock.leaseNs()
        val decoded = try {
            Wire.decode(record)
        } catch (e: RecordError) {
            log("closing $connectionId: unreadable record (${e.reason})")
            closeConnectionInternal(connection, "unreadable record: ${e.reason}")
            return@runCore
        }
        when (decoded) {
            is Record.Request -> processRequest(connection, decoded)
            is Record.Response -> sendError(connection, decoded.id, WireError(ErrorCode.INVALID_REQUEST, "clients must not send responses"))
            is Record.Event -> closeConnectionInternal(connection, "client sent an event")
        }
    }

    fun handleRecord(connectionId: String, record: ByteArray) = runCore {
        val text = try {
            Json.parse(record).encode()
        } catch (e: JsonError) {
            val connection = connections[connectionId] ?: return@runCore
            closeConnectionInternal(connection, "unreadable record: ${e.reason}")
            return@runCore
        }
        handleRecord(connectionId, text)
    }

    fun closeConnection(connectionId: String, reason: String) = runCore {
        val connection = connections[connectionId] ?: return@runCore
        closeConnectionInternal(connection, reason)
    }

    /**
     * Closes every live session of a revoked trusted client. Other clients, other sessions and
     * the transports themselves are untouched; the transport adapter closes the underlying links
     * when the core closes the connection.
     */
    fun revokeClient(clientId: String): Int = runCore {
        val affected = connections.values.filter { !it.closed && it.clientId == clientId }
        affected.forEach { closeConnectionInternal(it, "client revoked") }
        affected.size
    }

    // -----------------------------------------------------------------------------------------
    // Dispatch
    // -----------------------------------------------------------------------------------------

    private fun processRequest(connection: ConnectionState, request: Record.Request) {
        // An identification probe is answered once; nothing else is ever accepted on it.
        if (connection.identifiedOnly) {
            sendError(
                connection,
                request.id,
                WireError(ErrorCode.INVALID_REQUEST, "this connection was identified and is closed"),
            )
            return
        }
        // A deferred `hello` leaves the connection unauthorised: only cancellation is accepted.
        if (connection.pendingAuthorization != null) {
            when (request.op) {
                "auth.cancel" -> cancelPendingAuthorisation(connection, request)
                "connection.close" -> {
                    cancelPendingAuthorisation(connection, null)
                    send(connection, Wire.okResponse(request.id, Json.obj()))
                    closeConnectionInternal(connection, "client closed during authorisation")
                }
                else -> sendError(
                    connection,
                    request.id,
                    WireError(
                        ErrorCode.UNAUTHORIZED,
                        "the client is not authorised until the request is approved",
                        mapOf("reason" to Json.str("APPROVAL_PENDING")),
                    ),
                )
            }
            return
        }
        if (request.op == "hello") {
            hello(connection, request)
            return
        }
        if (!connection.negotiated) {
            sendError(connection, request.id, WireError(ErrorCode.INVALID_REQUEST, "hello must be the first request"))
            return
        }
        try {
            when (request.op) {
                "devices.list" -> devicesList(connection, request)
                "devices.scan" -> devicesScan(connection, request)
                "device.get" -> deviceGet(connection, request)
                "devices.identities" -> devicesIdentities(connection, request)
                "devices.resolve" -> devicesResolve(connection, request)
                "devices.remember" -> devicesRemember(connection, request)
                "devices.forget" -> devicesForget(connection, request)
                "handle.open" -> handleOpen(connection, request)
                "handle.status" -> handleStatus(connection, request)
                "handle.probe" -> handleProbe(connection, request)
                "handle.close" -> handleClose(connection, request)
                "lease.acquire" -> leaseAcquire(connection, request)
                "lease.release" -> leaseRelease(connection, request)
                "heartbeat" -> heartbeat(connection, request)
                "read.start" -> readStart(connection, request)
                "read.stop" -> readStop(connection, request)
                "write.send" -> writeSend(connection, request)
                "write.begin" -> writeBegin(connection, request)
                "write.chunk" -> writeChunk(connection, request)
                "write.commit" -> writeCommit(connection, request)
                "write.cancel" -> writeCancel(connection, request)
                "write.status" -> writeStatus(connection, request)
                "clock.sync" -> clockSync(connection, request)
                "connection.close" -> connectionClose(connection, request)
                else -> throw WireError(
                    ErrorCode.UNSUPPORTED_OPERATION,
                    "unknown operation '${request.op}'",
                    mapOf("reason" to Json.str("UNKNOWN_OPERATION")),
                )
            }
        } catch (e: WireError) {
            sendError(connection, request.id, e)
        } catch (e: BackendException) {
            sendError(connection, request.id, WireError(e.code, e.message ?: "native failure"))
        } catch (e: Throwable) {
            log("internal error handling ${request.op}: ${e.message}")
            sendError(connection, request.id, WireError(ErrorCode.INTERNAL_ERROR, e.message ?: e.javaClass.simpleName))
        }
    }

    // -----------------------------------------------------------------------------------------
    // Negotiation
    // -----------------------------------------------------------------------------------------

    private fun hello(connection: ConnectionState, request: Record.Request) {
        if (connection.negotiated) {
            sendError(connection, request.id, WireError(ErrorCode.INVALID_REQUEST, "hello already completed"))
            return
        }
        if (!connection.request.authorized) {
            sendError(connection, request.id, WireError(ErrorCode.UNAUTHORIZED, "client is not authorized"))
            closeConnectionInternal(connection, "unauthorized")
            return
        }
        when (val policy = connection.request.authorizeHello(request.body)) {
            is HelloAuthorization.Allowed -> Unit
            is HelloAuthorization.Denied -> {
                sendError(connection, request.id, policy.error)
                closeConnectionInternal(connection, "unauthorized")
                return
            }
            is HelloAuthorization.Deferred -> {
                deferHello(connection, request, policy.authorization)
                return
            }
        }
        // A probe that asked only to identify the server gets identity, then the link is closed.
        if (connection.request.probeOnly()) {
            connection.identifiedOnly = true
            send(connection, Wire.okResponse(request.id, identificationBody(connection)))
            closeConnectionInternal(connection, "identification probe complete")
            return
        }
        finishHello(connection, request)
    }

    /** The welcome a probe receives: identity and capabilities only, never a credential. */
    private fun identificationBody(connection: ConnectionState): Json.Obj {
        val fields = linkedMapOf<String, Json>(
            "version" to Protocol.versionJson(Protocol.selectVersion(listOf(Version(1, 0))) ?: Version(1, 0)),
            "server_id" to Json.str(settings.serverId),
            "server_name" to Json.str(settings.serverName),
            "identified" to Json.bool(true),
            "formats" to Json.arr(supportedFormats().map { Json.str(it.wire) }),
            "capabilities" to settings.capabilities(backends).toJson(),
        )
        val transportFields = linkedMapOf<String, Json>(
            "kind" to Json.str(connection.request.transport.wire),
            "secure" to Json.bool(connection.request.secureLink),
        )
        connection.request.transportIdentity?.let { transportFields["identity"] = Json.str(it) }
        fields["transport"] = Json.Obj(transportFields)
        return Json.Obj(fields)
    }

    /**
     * Holds the `hello` open while the operator decides. The client learns the pending request
     * through one `auth.pending` event; the eventual decision arrives as the `hello` response.
     */
    private fun deferHello(
        connection: ConnectionState,
        request: Record.Request,
        deferred: DeferredHelloAuthorization,
    ) {
        val leaseNow = clock.leaseNs()
        val pendingId = (deferred.pendingEvent.fields["pending_id"] as? Json.Str)?.value ?: ""
        val identityKey = buildString {
            append(connection.request.transport.wire)
            append('|')
            append(connection.request.transportIdentity ?: "-")
            append('|')
            append(pendingId)
        }
        val pending = PendingHello(
            connectionId = connection.connectionId,
            requestId = request.id,
            requestBody = request.body,
            deferred = deferred,
            deadlineLeaseNs = leaseNow + settings.authorisationMs * 1_000_000L,
            identityKey = identityKey,
            pendingId = pendingId,
        )
        connection.pendingAuthorization = pending
        sendEvent(connection, "auth.pending", deferred.pendingEvent)
        deferred.begin { decision ->
            post { completePendingHello(connection.connectionId, pending, decision) }
        }
        log("connection ${connection.connectionId} awaits interactive authorisation ($pendingId)")
    }

    /** Applies the operator's decision to a deferred `hello`; safe to call once from any thread. */
    private fun completePendingHello(connectionId: String, pending: PendingHello, error: WireError?) {
        val connection = connections[connectionId] ?: return
        if (connection.pendingAuthorization !== pending) return
        synchronized(pending) {
            if (pending.completed || pending.cancelled) return
            pending.completed = true
        }
        connection.pendingAuthorization = null
        val original = Record.Request(pending.requestId, "hello", pending.requestBody)
        if (error != null) {
            sendError(connection, original.id, error)
            closeConnectionInternal(connection, "authorisation refused")
            return
        }
        try {
            finishHello(connection, original)
        } catch (e: WireError) {
            sendError(connection, original.id, e)
            closeConnectionInternal(connection, "authorisation completion failed")
        }
    }

    /** Withdraws a pending request; the operator's later decision is then ignored. */
    private fun cancelPendingAuthorisation(connection: ConnectionState, request: Record.Request?) {
        val pending = connection.pendingAuthorization ?: return
        synchronized(pending) {
            if (pending.completed || pending.cancelled) return
            pending.cancelled = true
        }
        connection.pendingAuthorization = null
        try {
            pending.deferred.cancel()
        } catch (e: Throwable) {
            log("cancelling ${pending.pendingId} failed: ${e.message}")
        }
        if (request != null) {
            send(connection, Wire.okResponse(request.id, Json.obj()))
            closeConnectionInternal(connection, "client cancelled authorisation")
        }
        log("interactive authorisation ${pending.pendingId} cancelled")
    }

    private fun expirePendingAuthorisations(now: Long) {
        for (connection in connections.values.toList()) {
            val pending = connection.pendingAuthorization ?: continue
            if (now < pending.deadlineLeaseNs) continue
            connection.pendingAuthorization = null
            var alreadyFinal = false
            synchronized(pending) {
                if (pending.completed || pending.cancelled) alreadyFinal = true
                pending.completed = true
            }
            if (alreadyFinal) continue
            try {
                pending.deferred.expire()
            } catch (e: Throwable) {
                log("expiring ${pending.pendingId} failed: ${e.message}")
            }
            sendError(
                connection,
                pending.requestId,
                WireError(
                    ErrorCode.UNAUTHORIZED,
                    "the authorisation request expired",
                    mapOf("reason" to Json.str("APPROVAL_EXPIRED")),
                ),
            )
            closeConnectionInternal(connection, "authorisation expired")
        }
    }

    private fun finishHello(connection: ConnectionState, request: Record.Request) {
        if (connection.negotiated) {
            sendError(connection, request.id, WireError(ErrorCode.INVALID_REQUEST, "hello already completed"))
            closeConnectionInternal(connection, "unauthorized")
            return
        }
        val body = request.body
        val versionsJson = body.requiredArray("versions")
        val versions = versionsJson.map { item ->
            val obj = item.asObj("version")
            val major = obj.required("major").asLong("major").toInt()
            val minor = obj.required("minor").asLong("minor").toInt()
            if (major < 0 || minor < 0) throw WireError(ErrorCode.INVALID_REQUEST, "version components must be nonnegative")
            Version(major, minor)
        }
        val clientFormats = body.requiredArray("formats").map { format ->
            Format.fromWire(format.asString("format"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "unknown format")
        }
        val serverFormats = supportedFormats()
        val selected = Protocol.selectVersion(versions)
        if (selected == null) {
            sendError(
                connection,
                request.id,
                WireError(
                    ErrorCode.VERSION_MISMATCH,
                    "no common protocol version",
                    mapOf("client_versions" to Json.arr(versions.map { Protocol.versionJson(it) })),
                ),
            )
            closeConnectionInternal(connection, "version mismatch")
            return
        }
        connection.negotiated = true
        connection.version = selected
        connection.formats = clientFormats.intersect(serverFormats.toSet())
        connection.clientId = connection.request.grantedClientId()
        val fields = linkedMapOf<String, Json>(
            "version" to Protocol.versionJson(selected),
            "server_id" to Json.str(settings.serverId),
            "epoch" to Json.str(settings.epoch),
            "connection_id" to Json.str(connection.connectionId),
            "formats" to Json.arr(serverFormats.map { Json.str(it.wire) }),
            "capabilities" to settings.capabilities(backends).toJson(),
            "limits" to settings.limits.toJson(),
            "timers" to settings.timers.toJson(),
        )
        // Display information only; clients key identity and trust on `server_id`.
        if (settings.serverName.isNotBlank()) {
            fields["server_name"] = Json.str(settings.serverName)
        }
        // The transport this session arrived over, reported exactly as the specification requires
        // for every remote binding; local IPC omits it.
        val transportFields = linkedMapOf<String, Json>(
            "kind" to Json.str(connection.request.transport.wire),
            "secure" to Json.bool(connection.request.secureLink),
        )
        connection.request.transportIdentity?.let { transportFields["identity"] = Json.str(it) }
        fields["transport"] = Json.Obj(transportFields)
        // Transport-specific welcome additions (a client credential issued by this enrolment).
        connection.request.welcomeExtra().fields.forEach { (name, value) -> fields[name] = value }
        send(connection, Wire.okResponse(request.id, Json.Obj(fields)))
    }

    private fun supportedFormats(): List<Format> {
        val formats = LinkedHashSet<Format>()
        for (backend in backends) formats.addAll(backend.supportedFormats)
        if (formats.isEmpty()) formats.add(Format.MIDI1_BYTES)
        return formats.sortedBy { it.wire }
    }

    // -----------------------------------------------------------------------------------------
    // Discovery and metadata
    // -----------------------------------------------------------------------------------------

    private fun devicesList(connection: ConnectionState, request: Record.Request) {
        val list = devices.values.filter { !it.removed }.map { deviceInfo(it) }
        val body = Json.obj(
            "revision" to Json.str(U64.format(revision)),
            "devices" to Json.arr(list.map { it.toJson() }),
        )
        sendChecked(connection, request.id, body)
    }

    private fun devicesScan(connection: ConnectionState, request: Record.Request) {
        val requested = request.body.optionalLong("duration_ms")?.toInt() ?: 3000
        val duration = requested.coerceIn(100, 10000)
        val scanId = nextId("scan-")
        pendingScans[scanId] = PendingScan(connection.connectionId, scanId, backends.size)
        connection.scans.add(scanId)
        send(connection, Wire.okResponse(request.id, Json.obj("scan_id" to Json.str(scanId))))
        for (backend in backends) {
            backend.rescan(duration)
        }
    }

    private fun deviceGet(connection: ConnectionState, request: Record.Request) {
        val deviceId = request.body.requiredString("device_id")
        val entry = devices[deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "unknown device '$deviceId'")
        send(connection, Wire.okResponse(request.id, Json.obj("device" to deviceInfo(entry).toJson())))
    }

    /**
     * Returns remembered and observed hardware identities, independent of current endpoints.
     *
     * A record with `available_endpoints: 0` is a remembered instrument that is not connected.
     * Listing never opens hardware.
     */
    private fun devicesIdentities(connection: ConnectionState, request: Record.Request) {
        val list = identities.values
            .sortedWith(compareByDescending<IdentityRecord> { it.remembered }.thenByDescending { it.lastSeenLeaseNs })
            .map { identityInfo(it) }
        val body = Json.obj(
            "revision" to Json.str(U64.format(revision)),
            "identities" to Json.arr(list.map { it.toJson() }),
        )
        sendChecked(connection, request.id, body)
    }

    /**
     * Resolves a persistent identity to its currently available endpoint.
     *
     * `resolved` means exactly one endpoint matches; `ambiguous` means several do and the caller
     * must choose one explicitly; `unavailable` means none does. No native resource is acquired.
     */
    private fun devicesResolve(connection: ConnectionState, request: Record.Request) {
        val identityKey = request.body.requiredString("identity_key")
        if (!identities.containsKey(identityKey)) {
            throw WireError(
                ErrorCode.UNKNOWN_DEVICE,
                "unknown identity '$identityKey'",
                mapOf("identity_key" to Json.str(identityKey)),
            )
        }
        val (format, requireInput, requireOutput) = requestedFilters(request.body)
        val matches = matchingEndpoints(identityKey, format, requireInput, requireOutput)
        val state = when {
            matches.isEmpty() -> ResolutionState.UNAVAILABLE
            matches.size == 1 -> ResolutionState.RESOLVED
            else -> ResolutionState.AMBIGUOUS
        }
        val body = Json.obj(
            "identity_key" to Json.str(identityKey),
            "state" to Json.str(state.wire),
            "endpoint" to (matches.singleOrNull()?.let { deviceInfo(it).toJson() } ?: Json.Null),
            "endpoints" to Json.arr(matches.map { deviceInfo(it).toJson() }),
        )
        sendChecked(connection, request.id, body)
    }

    private fun devicesRemember(connection: ConnectionState, request: Record.Request) {
        val identityKey = request.body.requiredString("identity_key")
        val record = identities[identityKey] ?: throw WireError(
            ErrorCode.UNKNOWN_DEVICE,
            "unknown identity '$identityKey'",
            mapOf("identity_key" to Json.str(identityKey)),
        )
        if (record.scope == IdentityScope.ENDPOINT || !record.stable) {
            throw WireError(
                ErrorCode.INVALID_REQUEST,
                "an endpoint-scoped identity cannot be remembered",
                mapOf("reason" to Json.str("UNSTABLE_IDENTITY")),
            )
        }
        markIdentityRemembered(identityKey)
        persistIdentityStore()
        send(connection, Wire.okResponse(request.id, Json.obj()))
    }

    private fun devicesForget(connection: ConnectionState, request: Record.Request) {
        val identityKey = request.body.requiredString("identity_key")
        if (!identities.containsKey(identityKey)) {
            throw WireError(
                ErrorCode.UNKNOWN_DEVICE,
                "unknown identity '$identityKey'",
                mapOf("identity_key" to Json.str(identityKey)),
            )
        }
        removeIdentity(identityKey, "explicitly forgotten")
        persistIdentityStore()
        send(connection, Wire.okResponse(request.id, Json.obj()))
    }

    // -----------------------------------------------------------------------------------------
    // Handles
    // -----------------------------------------------------------------------------------------

    /**
     * Opens a logical handle on one current endpoint.
     *
     * The caller names either an endpoint (`device_id`) or a persistent identity
     * (`identity_key` plus optional filters). An identity that resolves to several endpoints is
     * never guessed: the request fails `DEVICE_AMBIGUOUS` so the application can choose. Opening a
     * handle performs no native open and claims no port.
     */
    private fun handleOpen(connection: ConnectionState, request: Record.Request) {
        val body = request.body
        val deviceId = body.optionalString("device_id")
        val identityKey = body.optionalString("identity_key")
        if ((deviceId == null) == (identityKey == null)) {
            throw WireError(
                ErrorCode.INVALID_REQUEST,
                "exactly one of 'device_id' or 'identity_key' is required",
                mapOf("reason" to Json.str("AMBIGUOUS_TARGET")),
            )
        }
        val entry = if (deviceId != null) {
            devices[deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "unknown device '$deviceId'")
        } else {
            resolveIdentityEntry(body, identityKey!!)
        }
        if (connection.handles.size >= settings.limits.maxHandles) {
            throw WireError(ErrorCode.RESOURCE_LIMIT, "too many handles on this connection")
        }
        val handleId = nextId("handle-")
        val handle = HandleState(handleId, entry.deviceId, connection.connectionId)
        connection.handles[handleId] = handle
        // Opening a handle is an explicit expression of intent: remember the identity so it
        // survives reconnection, application restart and reboot.
        markIdentityRemembered(entry.identityKey)
        persistIdentityStore()
        send(
            connection,
            Wire.okResponse(
                request.id,
                Json.obj("handle_id" to Json.str(handleId), "device" to deviceInfo(entry).toJson()),
            ),
        )
    }

    /** Resolves an identity to exactly one available endpoint, or fails with a precise reason. */
    private fun resolveIdentityEntry(body: Json.Obj, identityKey: String): DeviceEntry {
        if (!identities.containsKey(identityKey)) {
            throw WireError(
                ErrorCode.UNKNOWN_DEVICE,
                "unknown identity '$identityKey'",
                mapOf("identity_key" to Json.str(identityKey)),
            )
        }
        val (format, requireInput, requireOutput) = requestedFilters(body)
        val matches = matchingEndpoints(identityKey, format, requireInput, requireOutput)
        return when (matches.size) {
            1 -> matches.single()
            0 -> throw WireError(
                ErrorCode.DEVICE_UNAVAILABLE,
                "no available endpoint currently matches this identity",
                mapOf("identity_key" to Json.str(identityKey)),
            )
            else -> throw WireError(
                ErrorCode.DEVICE_AMBIGUOUS,
                "several endpoints match this identity; choose one explicitly",
                mapOf(
                    "identity_key" to Json.str(identityKey),
                    "endpoint_ids" to Json.arr(matches.map { Json.str(it.deviceId) }),
                ),
            )
        }
    }


    private fun handleStatus(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val entry = devices[handle.deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "device disappeared")
        val leases = handle.leases.values.filter { it.active }.map { leaseInfo(it) }
        send(
            connection,
            Wire.okResponse(
                request.id,
                Json.obj(
                    "device" to deviceInfo(entry).toJson(),
                    "leases" to Json.arr(leases.map { it.toJson() }),
                ),
            ),
        )
    }

    private fun handleProbe(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val entry = devices[handle.deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "device disappeared")
        requireAvailable(entry)
        val runtime = entry.runtime
        runtime.probeCount++
        withDeviceOpen(entry, connection.connectionId) { error ->
            runtime.probeCount--
            if (error != null) {
                sendError(connection, request.id, error)
            } else {
                send(connection, Wire.okResponse(request.id, Json.obj("device" to deviceInfo(entry).toJson())))
            }
            checkIdle(entry)
        }
    }

    private fun handleClose(connection: ConnectionState, request: Record.Request) {
        val handleId = request.body.requiredString("handle_id")
        val handle = connection.handles[handleId]
        if (handle != null && !handle.closed) {
            closeHandle(connection, handle, "RELEASED")
        }
        send(connection, Wire.okResponse(request.id, Json.obj()))
    }

    private fun closeHandle(connection: ConnectionState, handle: HandleState, reason: String) {
        handle.closed = true
        for (stream in connection.streams.values.filter { it.handleId == handle.handleId }.toList()) {
            terminateStream(connection, stream, reason)
        }
        for (lease in handle.leases.values.toList()) {
            releaseLease(connection, handle, lease, reason)
        }
        for (staged in connection.staged.values.filter { it.entry.handleId == handle.handleId }.toList()) {
            connection.staged.remove(staged.entry.writeId)
            finishWrite(connection, staged.entry, WriteState.CANCELLED, WireError(ErrorCode.CANCELLED, "handle closed"))
        }
        cancelPendingWrites(connection, handle.handleId)
    }

    // -----------------------------------------------------------------------------------------
    // Leases
    // -----------------------------------------------------------------------------------------

    private fun leaseAcquire(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val portIds = request.body.requiredArray("port_ids").map { it.asString("port_ids[]") }
        if (portIds.isEmpty()) throw WireError(ErrorCode.INVALID_REQUEST, "port_ids must be a nonempty array")
        if (portIds.size > 64) throw WireError(ErrorCode.RESOURCE_LIMIT, "too many ports in one acquisition")
        if (portIds.size != portIds.toSet().size) throw WireError(ErrorCode.INVALID_REQUEST, "duplicate port_id")
        val entry = devices[handle.deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "device disappeared")
        requireAvailable(entry)
        val ports = portIds.map { portId ->
            resolvePort(entry, portId)
        }
        withDeviceOpen(entry, connection.connectionId) { error ->
            if (error != null) {
                sendError(connection, request.id, error)
                return@withDeviceOpen
            }
            val created = ArrayList<Lease>()
            try {
                val leases = ArrayList<Lease>()
                for (port in ports) {
                    val existing = handle.leases[port.id]
                    val lease = acquireLease(connection, handle, entry, port)
                    if (existing == null || !existing.active) created.add(lease)
                    leases.add(lease)
                }
                send(
                    connection,
                    Wire.okResponse(request.id, Json.obj("leases" to Json.arr(leases.map { leaseInfo(it).toJson() }))),
                )
            } catch (e: Throwable) {
                for (lease in created) {
                    releaseLease(connection, handle, lease, "RELEASED", notify = false)
                }
                val wireError = when (e) {
                    is WireError -> e
                    is BackendException -> WireError(
                        e.code,
                        e.message ?: "native failure",
                        mapOf("port_id" to Json.str(ports[created.size.coerceAtMost(ports.size - 1)].id)),
                    )
                    else -> WireError(ErrorCode.INTERNAL_ERROR, e.message ?: "internal error")
                }
                sendError(connection, request.id, wireError)
                checkIdle(entry)
            }
        }
    }

    private fun leaseRelease(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val requested = request.body.fields["port_ids"]
        val portIds: List<String>? = when (requested) {
            null, is Json.Null -> null
            else -> requested.asArray("port_ids").map { it.asString("port_ids[]") }
        }
        val targets = handle.leases.values.filter { portIds == null || portIds.contains(it.portId) }.toList()
        for (lease in targets) {
            for (stream in connection.streams.values.filter {
                it.handleId == handle.handleId && it.portId == lease.portId && !it.closed
            }.toList()) {
                terminateStream(connection, stream, "RELEASED")
            }
            cancelPendingWrites(connection, handle.handleId, lease.portId)
            releaseLease(connection, handle, lease, "RELEASED")
        }
        send(connection, Wire.okResponse(request.id, Json.obj()))
    }

    private fun heartbeat(connection: ConnectionState, request: Record.Request) {
        val ids = request.body.requiredArray("read_lease_ids").map { it.asString("read_lease_ids[]") }
        val now = clock.leaseNs()
        val renewed = ArrayList<Lease>()
        val expired = ArrayList<String>()
        for (leaseId in ids) {
            val lease = connection.handles.values.asSequence()
                .flatMap { it.leases.values.asSequence() }
                .firstOrNull { it.leaseId == leaseId && it.active }
            if (lease == null) {
                expired.add(leaseId)
                continue
            }
            if (lease.direction == PortDirection.OUTPUT) {
                lease.deadlineLeaseNs = now + settings.timers.readLeaseMs * 1_000_000L
                renewed.add(lease)
            }
            // Writing privileges are never extended by a heartbeat.
        }
        send(
            connection,
            Wire.okResponse(
                request.id,
                Json.obj(
                    "leases" to Json.arr(renewed.map { leaseInfo(it).toJson() }),
                    "expired_lease_ids" to Json.arr(expired.map { Json.str(it) }),
                ),
            ),
        )
    }

    private fun acquireLease(
        connection: ConnectionState,
        handle: HandleState,
        entry: DeviceEntry,
        port: BackendPort,
    ): Lease {
        val existing = handle.leases[port.id]
        if (existing != null && existing.active) {
            existing.deadlineLeaseNs = deadlineFor(port.direction)
            return existing
        }
        ensureNativePort(entry, port)
        val lease = Lease(
            leaseId = nextId("lease-"),
            handleId = handle.handleId,
            portId = port.id,
            direction = port.direction,
            deadlineLeaseNs = deadlineFor(port.direction),
        )
        handle.leases[port.id] = lease
        bumpNativeRef(entry, port)
        return lease
    }

    private fun deadlineFor(direction: PortDirection): Long {
        val now = clock.leaseNs()
        return if (direction == PortDirection.INPUT) {
            now + settings.timers.writeIdleMs * 1_000_000L
        } else {
            now + settings.timers.readLeaseMs * 1_000_000L
        }
    }

    private fun releaseLease(
        connection: ConnectionState,
        handle: HandleState,
        lease: Lease,
        reason: String,
        notify: Boolean = true,
    ) {
        if (!lease.active) return
        lease.active = false
        handle.leases.remove(lease.portId)
        val entry = devices[handle.deviceId]
        if (entry != null) {
            val runtime = entry.runtime
            when (lease.direction) {
                PortDirection.INPUT -> {
                    val writer = runtime.writers[lease.portId]
                    if (writer != null) {
                        writer.leaseCount--
                        if (writer.leaseCount <= 0 && writer.pending.isEmpty()) {
                            closeWriter(runtime, lease.portId)
                        }
                    }
                }
                PortDirection.OUTPUT -> {
                    val reader = runtime.readers[lease.portId]
                    if (reader != null) {
                        reader.leaseCount--
                        if (reader.leaseCount <= 0) closeReader(runtime, lease.portId)
                    }
                }
            }
            checkIdle(entry)
        }
        if (notify) {
            send(
                connection,
                Wire.event(
                    "lease.ended",
                    Json.obj(
                        "lease_id" to Json.str(lease.leaseId),
                        "handle_id" to Json.str(lease.handleId),
                        "port_id" to Json.str(lease.portId),
                        "reason" to Json.str(reason),
                    ),
                ),
            )
        }
    }

    private fun leaseInfo(lease: Lease): LeaseInfo = LeaseInfo(
        leaseId = lease.leaseId,
        handleId = lease.handleId,
        portId = lease.portId,
        direction = lease.direction,
        state = if (lease.active) LeaseState.ACTIVE else LeaseState.EXPIRED,
        remainingMs = lease.remainingMs(clock.leaseNs()),
    )

    // -----------------------------------------------------------------------------------------
    // Native resources
    // -----------------------------------------------------------------------------------------

    private fun ensureNativePort(entry: DeviceEntry, port: BackendPort) {
        val runtime = entry.runtime
        val handle = runtime.handle ?: throw WireError(ErrorCode.DEVICE_UNAVAILABLE, "native device is not open")
        when (port.direction) {
            PortDirection.INPUT -> {
                if (!runtime.writers.containsKey(port.id)) {
                    val native = try {
                        handle.openInputPort(port)
                    } catch (e: BackendException) {
                        throw WireError(
                            e.code,
                            e.message ?: "native input port could not be opened",
                            mapOf("device_id" to Json.str(entry.deviceId), "port_id" to Json.str(port.id)),
                        )
                    }
                    runtime.writers[port.id] = NativeWriter(port, native)
                }
            }
            PortDirection.OUTPUT -> {
                if (!runtime.readers.containsKey(port.id)) {
                    val receiver = CoreReceiver(entry.deviceId, port.id)
                    val native = try {
                        handle.openOutputPort(port, receiver)
                    } catch (e: BackendException) {
                        throw WireError(
                            e.code,
                            e.message ?: "native output port could not be opened",
                            mapOf("device_id" to Json.str(entry.deviceId), "port_id" to Json.str(port.id)),
                        )
                    }
                    runtime.readers[port.id] = NativeReader(port, native)
                }
            }
        }
    }

    private fun bumpNativeRef(entry: DeviceEntry, port: BackendPort) {
        when (port.direction) {
            PortDirection.INPUT -> {
                val writer = entry.runtime.writers[port.id] ?: return
                writer.leaseCount += 1
            }
            PortDirection.OUTPUT -> {
                val reader = entry.runtime.readers[port.id] ?: return
                reader.leaseCount += 1
            }
        }
    }

    private fun closeWriter(runtime: DeviceRuntime, portId: String) {
        val writer = runtime.writers.remove(portId) ?: return
        try {
            writer.native.close()
        } catch (e: Throwable) {
            log("closing native input port $portId failed: ${e.message}")
        }
    }

    private fun closeReader(runtime: DeviceRuntime, portId: String) {
        val reader = runtime.readers.remove(portId) ?: return
        reader.closed = true
        try {
            reader.native.close()
        } catch (e: Throwable) {
            log("closing native output port $portId failed: ${e.message}")
        }
    }

    private fun releaseAllNative(entry: DeviceEntry) {
        val runtime = entry.runtime
        runtime.writers.keys.toList().forEach { closeWriter(runtime, it) }
        runtime.readers.keys.toList().forEach { closeReader(runtime, it) }
        try {
            runtime.handle?.close()
        } catch (e: Throwable) {
            log("closing native device ${entry.deviceId} failed: ${e.message}")
        }
        runtime.handle = null
        runtime.opening = false
        runtime.waiters.clear()
    }

    private fun checkIdle(entry: DeviceEntry) {
        val runtime = entry.runtime
        if (runtime.handle == null || runtime.opening) return
        if (runtime.probeCount > 0) return
        if (runtime.writers.isNotEmpty() || runtime.readers.isNotEmpty()) return
        try {
            runtime.handle!!.close()
        } catch (e: Throwable) {
            log("closing idle native device ${entry.deviceId} failed: ${e.message}")
        }
        runtime.handle = null
    }

    private fun withDeviceOpen(entry: DeviceEntry, connectionId: String, callback: (WireError?) -> Unit) {
        val runtime = entry.runtime
        if (runtime.handle != null) {
            callback(null)
            return
        }
        runtime.waiters.add(
            OpenWaiter(
                connectionId,
                clock.leaseNs() + settings.timers.acquireTimeoutMs * 1_000_000L,
                callback,
            ),
        )
        if (runtime.opening) return
        runtime.opening = true
        entry.backend.openDevice(entry.deviceId) { result ->
            post { completeOpen(entry, result) }
        }
    }

    private fun completeOpen(entry: DeviceEntry, result: BackendOpenResult) {
        val runtime = entry.runtime
        runtime.opening = false
        val waiters = runtime.waiters.toList()
        runtime.waiters.clear()
        when (result) {
            is BackendOpenResult.Success -> {
                runtime.handle = result.handle
                applyRefreshedMetadata(entry, result.device)
                for (waiter in waiters) {
                    guardWaiter(waiter) { it(null) }
                }
                checkIdle(entry)
            }
            is BackendOpenResult.Failure -> {
                val error = WireError(
                    result.code,
                    result.message,
                    mapOf("device_id" to Json.str(entry.deviceId)),
                )
                for (waiter in waiters) {
                    guardWaiter(waiter) { it(error) }
                }
            }
        }
    }

    private fun guardWaiter(waiter: OpenWaiter, block: ((WireError?) -> Unit) -> Unit) {
        try {
            block(waiter.callback)
        } catch (e: Throwable) {
            log("open continuation failed: ${e.message}")
        }
    }

    private fun applyRefreshedMetadata(entry: DeviceEntry, refreshed: BackendDevice) {
        val before = entry.device
        entry.device = refreshed
        entry.refreshedFormat = refreshed.format
        if (before != refreshed) {
            entry.revision = ++revision
            entry.lastSeenNs = clock.monoNs().toULong()
            broadcastDeviceChanged(entry)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Reading
    // -----------------------------------------------------------------------------------------

    private inner class CoreReceiver(
        private val deviceId: String,
        private val portId: String,
    ) : BackendReceiver {
        override fun onData(payload: Payload, timestampNs: Long?) {
            post { routeIncoming(deviceId, portId, payload, timestampNs) }
        }

        override fun onFlush() {
            post { flushStreams(deviceId, portId) }
        }
    }

    private fun readStart(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val portId = request.body.requiredString("port_id")
        val entry = devices[handle.deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "device disappeared")
        requireAvailable(entry)
        val port = resolvePort(entry, portId)
        if (port.direction != PortDirection.OUTPUT) {
            throw WireError(
                ErrorCode.INVALID_REQUEST,
                "read.start requires an output port",
                mapOf("port_id" to Json.str(portId)),
            )
        }
        val existing = connection.streams.values.firstOrNull {
            it.handleId == handle.handleId && it.portId == portId && !it.closed
        }
        withDeviceOpen(entry, connection.connectionId) { error ->
            if (error != null) {
                sendError(connection, request.id, error)
                return@withDeviceOpen
            }
            try {
                if (existing != null) {
                    val lease = handle.leases[portId]
                    val format = endpointFormat(entry)
                    send(
                        connection,
                        Wire.okResponse(
                            request.id,
                            Json.obj(
                                "stream_id" to Json.str(existing.streamId),
                                "lease" to (lease?.let { leaseInfo(it).toJson() } ?: Json.Null),
                                "format" to Json.str(format.wire),
                            ),
                        ),
                    )
                    return@withDeviceOpen
                }
                val format = endpointFormat(entry)
                val lease = acquireLease(connection, handle, entry, port)
                val stream = StreamState(
                    streamId = nextId("stream-"),
                    handleId = handle.handleId,
                    deviceId = entry.deviceId,
                    portId = portId,
                    format = format,
                )
                connection.streams[stream.streamId] = stream
                entry.runtime.readers[portId]?.streamIds?.add(stream.streamId)
                send(
                    connection,
                    Wire.okResponse(
                        request.id,
                        Json.obj(
                            "stream_id" to Json.str(stream.streamId),
                            "lease" to leaseInfo(lease).toJson(),
                            "format" to Json.str(format.wire),
                        ),
                    ),
                )
            } catch (e: Throwable) {
                sendError(connection, request.id, errorFor(e))
            }
        }
    }

    private fun readStop(connection: ConnectionState, request: Record.Request) {
        val streamId = request.body.requiredString("stream_id")
        val stream = connection.streams[streamId]
        if (stream != null && !stream.closed) {
            terminateStream(connection, stream, "RELEASED")
            val handle = connection.handles[stream.handleId]
            val lease = handle?.leases?.get(stream.portId)
            if (handle != null && lease != null) {
                releaseLease(connection, handle, lease, "RELEASED")
            }
        }
        send(connection, Wire.okResponse(request.id, Json.obj()))
    }

    private fun routeIncoming(deviceId: String, portId: String, payload: Payload, timestampNs: Long?) {
        val entry = devices[deviceId] ?: return
        val reader = entry.runtime.readers[portId] ?: return
        if (reader.closed) return
        for (streamId in reader.streamIds.toList()) {
            val connectionId = findConnectionOfStream(streamId) ?: continue
            val connection = connections[connectionId] ?: continue
            val stream = connection.streams[streamId] ?: continue
            if (stream.closed) continue
            deliver(connection, stream, payload, timestampNs)
        }
    }

    private fun findConnectionOfStream(streamId: String): String? {
        for (connection in connections.values) {
            if (connection.streams.containsKey(streamId)) return connection.connectionId
        }
        return null
    }

    private fun deliver(connection: ConnectionState, stream: StreamState, payload: Payload, timestampNs: Long?) {
        if (stream.format != payload.format) {
            terminateStream(connection, stream, ErrorCode.UNSUPPORTED_FORMAT.wire)
            return
        }
        val chunks = try {
            when (payload) {
                is Payload.Words -> {
                    val packets = stream.reassembler.feed(
                        Ump.wordsToBytes(payload.words),
                        0,
                        payload.words.size * 4,
                    )
                    packets.flatMap { splitPayload(Format.UMP, Payload.Words(it), settings.limits.chunkBytes) }
                }
                is Payload.Bytes -> splitPayload(Format.MIDI1_BYTES, payload, settings.limits.chunkBytes)
            }
        } catch (e: WireError) {
            terminateStream(connection, stream, e.code.wire)
            return
        }
        for (chunk in chunks) {
            stream.sequence++
            val fields = LinkedHashMap<String, Json>()
            fields["stream_id"] = Json.str(stream.streamId)
            fields["sequence"] = Json.str(stream.sequence.toString())
            fields["timestamp_ns"] = timestampNs?.let { Json.str(it.toULong().toString()) } ?: Json.Null
            fields["format"] = Json.str(stream.format.wire)
            chunk.writeJsonBody(fields)
            val result = sendRaw(connection, Wire.event("midi.data", Json.obj(fields)))
            if (result == SendResult.CONGESTED) {
                terminateStream(connection, stream, ErrorCode.BUFFER_OVERFLOW.wire)
                val handle = connection.handles[stream.handleId]
                val lease = handle?.leases?.get(stream.portId)
                if (handle != null && lease != null) {
                    releaseLease(connection, handle, lease, ErrorCode.BUFFER_OVERFLOW.wire)
                }
                return
            }
            if (result == SendResult.FAILED) {
                closeConnectionInternal(connection, "transport failure")
                return
            }
        }
    }

    private fun flushStreams(deviceId: String, portId: String) {
        val entry = devices[deviceId] ?: return
        val reader = entry.runtime.readers[portId] ?: return
        for (streamId in reader.streamIds.toList()) {
            val connectionId = findConnectionOfStream(streamId) ?: continue
            val connection = connections[connectionId] ?: continue
            val stream = connection.streams[streamId] ?: continue
            terminateStream(connection, stream, ErrorCode.NATIVE_FAILURE.wire)
        }
    }

    private fun terminateStream(connection: ConnectionState, stream: StreamState, reason: String) {
        if (stream.closed) return
        stream.closed = true
        connection.streams.remove(stream.streamId)
        val entry = devices[stream.deviceId]
        entry?.runtime?.readers?.get(stream.portId)?.streamIds?.remove(stream.streamId)
        send(
            connection,
            Wire.event(
                "stream.ended",
                Json.obj(
                    "stream_id" to Json.str(stream.streamId),
                    "last_sequence" to Json.str(stream.sequence.toString()),
                    "reason" to Json.str(reason),
                ),
            ),
        )
    }

    // -----------------------------------------------------------------------------------------
    // Writing
    // -----------------------------------------------------------------------------------------

    private fun writeSend(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val portId = request.body.requiredString("port_id")
        val format = Format.fromWire(request.body.requiredString("format"))
            ?: throw WireError(ErrorCode.INVALID_REQUEST, "unknown format")
        if (!format.isPayloadFormat) throw WireError(ErrorCode.UNSUPPORTED_FORMAT, "format must be a payload format")
        val payload = Payload.decode(format, request.body)
        if (payload.sizeBytes > settings.limits.chunkBytes) {
            throw WireError(
                ErrorCode.RESOURCE_LIMIT,
                "write.send payload exceeds chunk_bytes; use write.begin/write.chunk/write.commit",
                mapOf("limit" to Json.num(settings.limits.chunkBytes.toLong())),
            )
        }
        val atNs = parseAtNs(request.body)
        submitTransaction(connection, request.id, handle, portId, format, payload, atNs)
    }

    private fun parseAtNs(body: Json.Obj): Long? {
        val value = body.fields["at_ns"] ?: return null
        if (value is Json.Null) return null
        val text = value.asString("at_ns")
        return U64.parseSigned(text)
            ?: throw WireError(ErrorCode.INVALID_REQUEST, "at_ns is not a canonical uint64 string")
    }

    private fun submitTransaction(
        connection: ConnectionState,
        requestId: String,
        handle: HandleState,
        portId: String,
        format: Format,
        payload: Payload,
        atNs: Long?,
        existingWrite: WriteEntry? = null,
    ) {
        val entry = devices[handle.deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "device disappeared")
        requireAvailable(entry)
        val port = resolvePort(entry, portId)
        if (port.direction != PortDirection.INPUT) {
            throw WireError(
                ErrorCode.INVALID_REQUEST,
                "writes target an input port",
                mapOf("port_id" to Json.str(portId)),
            )
        }
        withDeviceOpen(entry, connection.connectionId) { error ->
            if (error != null) {
                sendError(connection, requestId, error)
                return@withDeviceOpen
            }
            try {
                val endpointFormat = endpointFormat(entry)
                if (endpointFormat != format) {
                    throw WireError(
                        ErrorCode.UNSUPPORTED_FORMAT,
                        "transaction format does not match the endpoint format",
                        mapOf("reason" to Json.str("PAYLOAD_FORMAT_MISMATCH")),
                    )
                }
                validatePayload(format, payload)
                if (payload.sizeBytes > settings.limits.writeBytes) {
                    throw WireError(ErrorCode.RESOURCE_LIMIT, "transaction exceeds write_bytes")
                }
                val due = computeDue(atNs)
                checkOrdering(connection, handle, portId, due)
                val lease = acquireLease(connection, handle, entry, port)
                val write = existingWrite ?: WriteEntry(
                    nextId("write-"),
                    handle.handleId,
                    entry.deviceId,
                    portId,
                    format,
                )
                write.state = WriteState.ACCEPTED
                write.dueNs = due
                write.acceptedSeq = ++acceptanceCounter
                connection.writes[write.writeId] = write
                // The acceptance response must reach the client before any completion event.
                send(
                    connection,
                    Wire.okResponse(
                        requestId,
                        Json.obj("write_id" to Json.str(write.writeId), "state" to Json.str(WriteState.ACCEPTED.wire)),
                    ),
                )
                extendWriteLease(lease, due)
                enqueue(entry, portId, PendingWrite(write.writeId, payload, due, atNs != null))
            } catch (e: Throwable) {
                sendError(connection, requestId, errorFor(e))
            }
        }
    }

    private fun computeDue(atNs: Long?): Long {
        val now = clock.monoNs()
        if (atNs == null) return now
        if (atNs < now) {
            throw WireError(ErrorCode.TIME_IN_PAST, "scheduled time already passed", mapOf("now_ns" to Json.str(now.toULong().toString())))
        }
        val horizon = now + settings.limits.maxScheduleAheadMs * 1_000_000L
        if (atNs > horizon) {
            throw WireError(ErrorCode.SCHEDULE_RANGE, "scheduled time exceeds the horizon")
        }
        return atNs
    }

    private fun checkOrdering(connection: ConnectionState, handle: HandleState, portId: String, due: Long) {
        val overtaken = connection.writes.values.any { write ->
            write.handleId == handle.handleId &&
                write.portId == portId &&
                !write.state.terminal &&
                write.state != WriteState.STAGING &&
                write.dueNs > due
        }
        if (overtaken) {
            throw WireError(ErrorCode.SCHEDULE_RANGE, "transaction would overtake an earlier accepted write")
        }
    }

    private fun extendWriteLease(lease: Lease, due: Long) {
        if (lease.direction != PortDirection.INPUT) return
        val idle = settings.timers.writeIdleMs * 1_000_000L
        val target = if (due > clock.monoNs()) due + idle else clock.leaseNs() + idle
        if (target > lease.deadlineLeaseNs) lease.deadlineLeaseNs = target
    }

    private fun validatePayload(format: Format, payload: Payload) {
        val result = when (payload) {
            is Payload.Bytes -> Midi1Validator.validate(payload.bytes)
            is Payload.Words -> Ump.validate(payload.words)
        }
        if (result is MidiValidation.Invalid) {
            throw WireError(
                ErrorCode.MALFORMED_MIDI,
                "transaction is not valid ${format.wire}",
                mapOf("reason" to Json.str(result.reason)),
            )
        }
    }

    private fun enqueue(entry: DeviceEntry, portId: String, pending: PendingWrite) {
        val writer = entry.runtime.writers[portId]
            ?: throw WireError(ErrorCode.NATIVE_FAILURE, "native input port is not open")
        writer.pending.add(pending)
        writer.pending.sortWith(compareBy({ it.dueNs }, { it.writeId }))
        pumpWriter(entry, portId)
    }

    private fun pumpWriter(entry: DeviceEntry, portId: String) {
        val writer = entry.runtime.writers[portId] ?: return
        if (writer.broken) return
        val now = clock.monoNs()
        while (writer.pending.isNotEmpty()) {
            val next = writer.pending.first()
            if (next.dueNs > now) return
            writer.pending.removeAt(0)
            submitWrite(entry, writer, next, now)
            if (writer.broken) return
        }
    }

    private fun submitWrite(entry: DeviceEntry, writer: NativeWriter, pending: PendingWrite, nowMono: Long) {
        val connectionId = findConnectionOfWrite(pending.writeId)
        val connection = connectionId?.let { connections[it] }
        val write = connection?.writes?.get(pending.writeId)
        if (write != null) write.state = WriteState.SUBMITTING
        val deadline = pending.dueNs + settings.lateSubmitGraceMs * 1_000_000L
        if (nowMono > deadline) {
            if (connection != null) {
                finishWrite(
                    connection,
                    write,
                    WriteState.FAILED,
                    WireError(ErrorCode.TIMEOUT, "scheduled transaction missed its execution deadline"),
                )
            }
            return
        }
        try {
            for (chunk in splitPayload(pending.payload.format, pending.payload, settings.limits.chunkBytes)) {
                writer.native.send(chunk, nowMono)
            }
            if (connection != null && write != null) {
                write.submittedAtNs = nowMono
                finishWrite(connection, write, WriteState.SUBMITTED, null)
                refreshWriteLeaseAfterSubmit(connection, write)
            }
        } catch (e: BackendException) {
            writer.broken = true
            if (connection != null && write != null) {
                if (e.uncertain) {
                    finishWrite(
                        connection,
                        write,
                        WriteState.UNCERTAIN,
                        WireError(ErrorCode.WRITE_UNCERTAIN, e.message ?: "partial native submission"),
                    )
                } else {
                    finishWrite(
                        connection,
                        write,
                        WriteState.FAILED,
                        WireError(e.code, e.message ?: "native submission rejected"),
                    )
                }
            }
            invalidateInputPort(entry, writer, if (e.uncertain) ErrorCode.WRITE_UNCERTAIN else e.code)
        } catch (e: Throwable) {
            writer.broken = true
            if (connection != null && write != null) {
                finishWrite(
                    connection,
                    write,
                    WriteState.UNCERTAIN,
                    WireError(ErrorCode.WRITE_UNCERTAIN, e.message ?: "unexpected native failure"),
                )
            }
            invalidateInputPort(entry, writer, ErrorCode.NATIVE_FAILURE)
        }
    }

    private fun refreshWriteLeaseAfterSubmit(connection: ConnectionState, write: WriteEntry) {
        val handle = connection.handles[write.handleId] ?: return
        val lease = handle.leases[write.portId] ?: return
        val target = clock.leaseNs() + settings.timers.writeIdleMs * 1_000_000L
        if (target > lease.deadlineLeaseNs) lease.deadlineLeaseNs = target
    }

    private fun invalidateInputPort(entry: DeviceEntry, writer: NativeWriter, reason: ErrorCode) {
        val portId = writer.port.id
        closeWriter(entry.runtime, portId)
        for (connection in connections.values.toList()) {
            for (handle in connection.handles.values.toList()) {
                val lease = handle.leases[portId] ?: continue
                if (lease.direction != PortDirection.INPUT) continue
                if (handle.deviceId != entry.deviceId) continue
                releaseLease(connection, handle, lease, reason.wire)
            }
        }
        checkIdle(entry)
    }

    private fun finishWrite(connection: ConnectionState, write: WriteEntry?, state: WriteState, error: WireError?) {
        if (write == null) return
        if (write.state.terminal) return
        write.state = state
        write.error = error
        write.completedLeaseNs = clock.leaseNs()
        send(
            connection,
            Wire.event(
                "write.completed",
                Json.obj(
                    "write_id" to Json.str(write.writeId),
                    "state" to Json.str(state.wire),
                    "error" to (error?.let { Wire.errorJson(it) } ?: Json.Null),
                ),
            ),
        )
        evictWriteHistory(connection)
    }

    private fun evictWriteHistory(connection: ConnectionState) {
        val now = clock.leaseNs()
        val ttl = settings.writeHistoryTtlMs * 1_000_000L
        val iterator = connection.writes.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (!entry.state.terminal) continue
            if (now - entry.completedLeaseNs > ttl) {
                iterator.remove()
            }
        }
        while (connection.writes.size > settings.writeHistoryMax) {
            val oldest = connection.writes.entries.firstOrNull { it.value.state.terminal } ?: break
            connection.writes.remove(oldest.key)
        }
    }

    private fun findConnectionOfWrite(writeId: String): String? {
        for (connection in connections.values) {
            if (connection.writes.containsKey(writeId)) return connection.connectionId
        }
        return null
    }

    private fun cancelPendingWrites(connection: ConnectionState, handleId: String, portId: String? = null) {
        for (entry in devices.values) {
            val runtime = entry.runtime
            for (writer in runtime.writers.values.toList()) {
                if (portId != null && writer.port.id != portId) continue
                val toCancel = writer.pending.filter { pending ->
                    val write = connection.writes[pending.writeId]
                    write != null && write.handleId == handleId &&
                        (portId == null || write.portId == portId) &&
                        write.state == WriteState.ACCEPTED
                }
                for (pending in toCancel) {
                    writer.pending.remove(pending)
                    val write = connection.writes[pending.writeId] ?: continue
                    finishWrite(connection, write, WriteState.CANCELLED, WireError(ErrorCode.CANCELLED, "access released"))
                }
                if (writer.pending.isEmpty()) {
                    val remainingLeases = countLeasesForPort(entry.deviceId, writer.port.id, PortDirection.INPUT)
                    if (remainingLeases <= 0 && writer.leaseCount <= 0) closeWriter(runtime, writer.port.id)
                }
            }
        }
    }

    private fun writeBegin(connection: ConnectionState, request: Record.Request) {
        val handle = requireHandle(connection, request.body)
        val portId = request.body.requiredString("port_id")
        val format = Format.fromWire(request.body.requiredString("format"))
            ?: throw WireError(ErrorCode.INVALID_REQUEST, "unknown format")
        if (!format.isPayloadFormat) throw WireError(ErrorCode.UNSUPPORTED_FORMAT, "format must be a payload format")
        val totalBytes = request.body.required("total_bytes").asLong("total_bytes")
        if (totalBytes <= 0) throw WireError(ErrorCode.INVALID_REQUEST, "total_bytes must be positive")
        if (totalBytes > settings.limits.writeBytes) throw WireError(ErrorCode.RESOURCE_LIMIT, "total_bytes exceeds write_bytes")
        if (format == Format.UMP && totalBytes % 4 != 0L) {
            throw WireError(ErrorCode.INVALID_REQUEST, "UMP transactions are measured in whole words")
        }
        val atNs = parseAtNs(request.body)
        val entry = devices[handle.deviceId] ?: throw WireError(ErrorCode.UNKNOWN_DEVICE, "device disappeared")
        requireAvailable(entry)
        val port = resolvePort(entry, portId)
        if (port.direction != PortDirection.INPUT) {
            throw WireError(ErrorCode.INVALID_REQUEST, "writes target an input port")
        }
        if (connection.staged.size >= settings.limits.maxWritesPerConnection) {
            throw WireError(ErrorCode.RESOURCE_LIMIT, "too many staged transactions")
        }
        var stagedBytes = 0L
        for (staged in connection.staged.values) stagedBytes += staged.totalBytes
        if (stagedBytes + totalBytes > settings.limits.maxStagingBytes) {
            throw WireError(ErrorCode.RESOURCE_LIMIT, "staging limit exceeded")
        }
        val writeId = nextId("write-")
        val write = WriteEntry(writeId, handle.handleId, entry.deviceId, portId, format)
        connection.writes[writeId] = write
        connection.staged[writeId] = StagedWrite(write, totalBytes.toInt(), atNs, clock.leaseNs())
        send(connection, Wire.okResponse(request.id, Json.obj("write_id" to Json.str(writeId))))
    }

    private fun writeChunk(connection: ConnectionState, request: Record.Request) {
        val writeId = request.body.requiredString("write_id")
        val staged = connection.staged[writeId]
            ?: throw WireError(
                ErrorCode.STALE_SESSION,
                "staged transaction is not active",
                mapOf("write_id" to Json.str(writeId)),
            )
        val offset = request.body.required("offset_bytes").asLong("offset_bytes")
        if (offset < 0) throw WireError(ErrorCode.INVALID_REQUEST, "offset_bytes must be nonnegative")
        val payload = Payload.decode(staged.entry.format, request.body)
        if (payload.sizeBytes == 0) throw WireError(ErrorCode.INVALID_REQUEST, "chunk must not be empty")
        if (staged.entry.format == Format.UMP && (offset % 4 != 0L || payload.sizeBytes % 4 != 0)) {
            throw WireError(ErrorCode.INVALID_REQUEST, "UMP chunks are measured in whole words")
        }
        if (offset != staged.receivedBytes.toLong()) {
            throw WireError(
                ErrorCode.INVALID_REQUEST,
                "chunk offset does not continue the transaction",
                mapOf("reason" to Json.str("OFFSET_MISMATCH")),
            )
        }
        if (staged.receivedBytes + payload.sizeBytes > staged.totalBytes) {
            throw WireError(ErrorCode.RESOURCE_LIMIT, "chunk exceeds total_bytes")
        }
        when (payload) {
            is Payload.Bytes -> System.arraycopy(
                payload.bytes,
                0,
                staged.buffer,
                staged.receivedBytes,
                payload.bytes.size,
            )
            is Payload.Words -> {
                val bytes = Ump.wordsToBytes(payload.words)
                System.arraycopy(bytes, 0, staged.buffer, staged.receivedBytes, bytes.size)
            }
        }
        staged.receivedBytes += payload.sizeBytes
        staged.lastProgressLeaseNs = clock.leaseNs()
        send(
            connection,
            Wire.okResponse(
                request.id,
                Json.obj("received_bytes" to Json.num(staged.receivedBytes.toLong())),
            ),
        )
    }

    private fun writeCommit(connection: ConnectionState, request: Record.Request) {
        val writeId = request.body.requiredString("write_id")
        val existing = connection.writes[writeId]
        if (existing != null && existing.state != WriteState.STAGING) {
            send(
                connection,
                Wire.okResponse(
                    request.id,
                    Json.obj("write_id" to Json.str(writeId), "state" to Json.str(existing.state.wire)),
                ),
            )
            return
        }
        val staged = connection.staged.remove(writeId)
            ?: throw WireError(
                ErrorCode.STALE_SESSION,
                "staged transaction is not active",
                mapOf("write_id" to Json.str(writeId)),
            )
        if (staged.receivedBytes != staged.totalBytes) {
            connection.staged[writeId] = staged
            throw WireError(
                ErrorCode.INVALID_REQUEST,
                "staged transaction is incomplete",
                mapOf("received_bytes" to Json.num(staged.receivedBytes.toLong())),
            )
        }
        val handle = connection.handles[staged.entry.handleId]
            ?: throw WireError(ErrorCode.STALE_SESSION, "handle is gone")
        val payload: Payload = if (staged.entry.format == Format.UMP) {
            Payload.Words(Ump.wordsFromBytes(staged.buffer))
        } else {
            Payload.Bytes(staged.buffer)
        }
        submitTransaction(
            connection,
            request.id,
            handle,
            staged.entry.portId,
            staged.entry.format,
            payload,
            staged.atNs,
            existingWrite = staged.entry,
        )
    }

    private fun writeCancel(connection: ConnectionState, request: Record.Request) {
        val writeId = request.body.requiredString("write_id")
        val staged = connection.staged.remove(writeId)
        if (staged != null) {
            finishWrite(connection, staged.entry, WriteState.CANCELLED, WireError(ErrorCode.CANCELLED, "cancelled before submission"))
            send(
                connection,
                Wire.okResponse(request.id, Json.obj("state" to Json.str(WriteState.CANCELLED.wire))),
            )
            return
        }
        val write = connection.writes[writeId]
            ?: throw WireError(
                ErrorCode.UNKNOWN_WRITE,
                "unknown write id",
                mapOf("write_id" to Json.str(writeId)),
            )
        if (!write.state.terminal) {
            val removed = removePendingWrite(writeId)
            if (removed) {
                finishWrite(connection, write, WriteState.CANCELLED, WireError(ErrorCode.CANCELLED, "cancelled before submission"))
            }
        }
        val body = Json.obj("state" to Json.str(write.state.wire))
        if (write.state == WriteState.SUBMITTING) {
            body.fields["cancellation_uncertain"] = Json.bool(true)
        }
        send(connection, Wire.okResponse(request.id, body))
    }

    private fun removePendingWrite(writeId: String): Boolean {
        for (entry in devices.values) {
            for (writer in entry.runtime.writers.values) {
                val pending = writer.pending.firstOrNull { it.writeId == writeId } ?: continue
                writer.pending.remove(pending)
                return true
            }
        }
        return false
    }

    private fun writeStatus(connection: ConnectionState, request: Record.Request) {
        val writeId = request.body.requiredString("write_id")
        val write = connection.writes[writeId]
            ?: throw WireError(
                ErrorCode.UNKNOWN_WRITE,
                "unknown or evicted write id",
                mapOf("write_id" to Json.str(writeId)),
            )
        send(
            connection,
            Wire.okResponse(
                request.id,
                Json.obj(
                    "write_id" to Json.str(writeId),
                    "state" to Json.str(write.state.wire),
                    "error" to (write.error?.let { Wire.errorJson(it) } ?: Json.Null),
                ),
            ),
        )
    }

    // -----------------------------------------------------------------------------------------
    // Clock and connection close
    // -----------------------------------------------------------------------------------------

    private fun clockSync(connection: ConnectionState, request: Record.Request) {
        val clientSend = request.body.requiredString("client_send_ns")
        if (U64.parse(clientSend) == null) throw WireError(ErrorCode.INVALID_REQUEST, "client_send_ns must be canonical")
        val receive = clock.monoNs()
        val sendAt = clock.monoNs()
        send(
            connection,
            Wire.okResponse(
                request.id,
                Json.obj(
                    "client_send_ns" to Json.str(clientSend),
                    "server_receive_ns" to Json.str(receive.toULong().toString()),
                    "server_send_ns" to Json.str(sendAt.toULong().toString()),
                ),
            ),
        )
    }

    private fun connectionClose(connection: ConnectionState, request: Record.Request) {
        send(connection, Wire.okResponse(request.id, Json.obj()))
        closeConnectionInternal(connection, "client closed the connection")
    }

    // -----------------------------------------------------------------------------------------
    // Periodic work
    // -----------------------------------------------------------------------------------------

    fun tick() = runCore {
        if (!running) return@runCore
        val leaseNow = clock.leaseNs()
        expireLeases(leaseNow)
        expireStaging(leaseNow)
        expireOpenWaiters(leaseNow)
        pumpScheduledWrites()
        expireConnections(leaseNow)
        expirePendingAuthorisations(leaseNow)
        expireDevices(leaseNow)
        persistIdentityStore()
        for (connection in connections.values) evictWriteHistory(connection)
    }

    /**
     * Drops endpoint records whose retention window has elapsed.
     *
     * A lost endpoint stays listed as unavailable for a bounded window so applications can show
     * "unplugged", then it is removed. Nothing is ever restored from the registry.
     */
    private fun expireDevices(nowLeaseNs: Long) {
        val retention = settings.deviceRetentionMs.coerceAtLeast(0L) * 1_000_000L
        for (entry in devices.values.toList()) {
            val lostAt = entry.lostAtLeaseNs ?: continue
            if (nowLeaseNs - lostAt < retention) continue
            removeEndpoint(entry, "unavailable beyond the retention window")
        }
    }

    private fun expireLeases(now: Long) {
        for (connection in connections.values.toList()) {
            for (handle in connection.handles.values.toList()) {
                for (lease in handle.leases.values.toList()) {
                    if (!lease.active) continue
                    if (now < lease.deadlineLeaseNs) continue
                    for (stream in connection.streams.values.filter {
                        it.handleId == handle.handleId && it.portId == lease.portId && !it.closed
                    }.toList()) {
                        terminateStream(connection, stream, ErrorCode.LEASE_EXPIRED.wire)
                    }
                    cancelPendingWrites(connection, handle.handleId, lease.portId)
                    releaseLease(connection, handle, lease, ErrorCode.LEASE_EXPIRED.wire)
                }
            }
        }
    }

    private fun expireStaging(now: Long) {
        val idle = settings.timers.stagingIdleMs * 1_000_000L
        val max = settings.timers.stagingMaxMs * 1_000_000L
        for (connection in connections.values.toList()) {
            for (staged in connection.staged.values.toList()) {
                val idleExpired = now - staged.lastProgressLeaseNs > idle
                val maxExpired = now - staged.startedLeaseNs > max
                if (!idleExpired && !maxExpired) continue
                connection.staged.remove(staged.entry.writeId)
                finishWrite(
                    connection,
                    staged.entry,
                    WriteState.FAILED,
                    WireError(
                        ErrorCode.STALE_SESSION,
                        "staged transaction expired",
                        mapOf("write_id" to Json.str(staged.entry.writeId)),
                    ),
                )
            }
        }
    }

    private fun expireOpenWaiters(now: Long) {
        for (entry in devices.values) {
            val runtime = entry.runtime
            val expired = runtime.waiters.filter { it.deadlineLeaseNs <= now }
            for (waiter in expired) {
                runtime.waiters.remove(waiter)
                guardWaiter(waiter) {
                    it(
                        WireError(
                            ErrorCode.TIMEOUT,
                            "native device did not open in time",
                            mapOf("device_id" to Json.str(entry.deviceId)),
                        ),
                    )
                }
            }
        }
    }

    private fun pumpScheduledWrites() {
        for (entry in devices.values) {
            for (portId in entry.runtime.writers.keys.toList()) {
                pumpWriter(entry, portId)
            }
        }
    }

    private fun expireConnections(now: Long) {
        val idle = settings.timers.connectionIdleMs * 1_000_000L
        for (connection in connections.values.toList()) {
            // A connection waiting for the operator is not idle: its own authorisation deadline
            // governs it, otherwise a slow decision would be reported as a transport timeout.
            if (connection.pendingAuthorization != null) continue
            if (now - connection.lastActivityLeaseNs > idle) {
                closeConnectionInternal(connection, "connection idle timeout")
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Device registry
    // -----------------------------------------------------------------------------------------

    private fun upsertDevice(backend: MidiBackend, device: BackendDevice, lost: Boolean) {
        val existing = devices[device.id]
        if (existing != null && existing.backend !== backend) {
            log("ignoring duplicate device id ${device.id} from ${backend.id}")
            return
        }
        // The same native endpoint id may now describe different hardware (the platform reused
        // it). Retire the previous record instead of silently changing what the id means.
        if (existing != null && existing.identityKey != device.identity.key) {
            removeEndpoint(existing, "the endpoint now describes different hardware")
        }
        // A newly observed endpoint supersedes an unavailable retained endpoint with the same
        // identity, so a reconnection never leaves two indistinguishable unavailable entries.
        if (devices[device.id] == null) {
            devices.values
                .filter { it.identityKey == device.identity.key && !it.available }
                .toList()
                .forEach { stale -> removeEndpoint(stale, "superseded by a newly observed endpoint") }
        }
        val previous = devices[device.id]
        val entry = previous ?: DeviceEntry(backend, device).also { devices[device.id] = it }
        val nowLease = clock.leaseNs()
        val nowMidi = clock.monoNs().toULong()
        val changed = previous == null || previous.device != device || !previous.available
        val identityKnown = identities.containsKey(device.identity.key)
        entry.device = device
        entry.available = !lost
        entry.removed = false
        entry.lostAtLeaseNs = if (lost) nowLease else null
        reconcileIdentity(device, nowLease, nowMidi)
        if (changed) {
            entry.revision = ++revision
            entry.lastSeenNs = nowMidi
            val notified = broadcastDeviceChanged(entry)
            when {
                previous == null -> log(
                    "endpoint ${device.id} available (transport=${device.transport}, " +
                        "identity=${device.identity.key}, " +
                        (if (identityKnown) "existing TRAMP identity" else "new TRAMP identity") +
                        "); device.changed dispatched to $notified client(s)",
                )
                !previous.available -> log(
                    "endpoint ${device.id} available again (identity=${device.identity.key}, " +
                        (if (identityKnown) "existing TRAMP identity" else "new TRAMP identity") +
                        "); device.changed dispatched to $notified client(s)",
                )
                else -> log(
                    "endpoint ${device.id} updated (identity=${device.identity.key}); " +
                        "device.changed dispatched to $notified client(s)",
                )
            }
        }
        publishIdentity(device.identity.key)
    }

    /**
     * Records or refreshes the persistent identity of an observed endpoint.
     *
     * Only descriptors are stored. Nothing about availability, handles or resources enters the
     * record, and an unstable (endpoint-scoped) identity is never written to persistent storage.
     */
    private fun reconcileIdentity(device: BackendDevice, nowLease: Long, nowMidi: ULong) {
        val identity = device.identity
        val existing = identities[identity.key]
        val previousMetrics = existing?.let { Triple(it.manufacturer, it.model, it.name) }
        val record = existing ?: IdentityRecord(
            key = identity.key,
            scope = identity.scope,
            stable = identity.stable,
            vendorId = identity.vendorId,
            productId = identity.productId,
            serialPresent = identity.serialPresent,
        ).also { identities[identity.key] = it }
        record.lastSeenLeaseNs = nowLease
        record.lastSeenNs = nowMidi
        identity.manufacturer?.let { record.manufacturer = it }
        identity.model?.let { record.model = it }
        device.name?.let { record.name = it }
        val metricsChanged = previousMetrics != Triple(record.manufacturer, record.model, record.name)
        if (existing == null) {
            if (record.stable) markIdentityDirty()
            enforceIdentityBound()
        } else if (metricsChanged && record.stable) {
            markIdentityDirty()
        }
    }


    /**
     * Removes an endpoint record and announces its removal.
     *
     * This is a registry removal, not a temporary unavailability: clients that still hold a
     * logical handle keep it, but it can no longer address this endpoint.
     */
    private fun removeEndpoint(entry: DeviceEntry, reason: String) {
        if (devices[entry.deviceId] !== entry) return
        invalidateDevice(entry, ErrorCode.DEVICE_UNAVAILABLE)
        devices.remove(entry.deviceId)
        log("device ${entry.deviceId} removed: $reason")
        entry.revision = ++revision
        broadcastDeviceRemoved(entry.deviceId)
        publishIdentity(entry.identityKey)
        if (!entry.device.identity.stable) pruneIdentityIfUnobserved(entry.identityKey)
    }


    // -----------------------------------------------------------------------------------------
    // Persistent identity records
    // -----------------------------------------------------------------------------------------

    private fun availableEndpoints(identityKey: String): List<DeviceEntry> =
        devices.values.filter { it.identityKey == identityKey && it.available && !it.removed }

    private fun identityInfo(record: IdentityRecord): IdentityInfo {
        val endpoints = availableEndpoints(record.key)
        return IdentityInfo(
            key = record.key,
            scope = record.scope,
            stable = record.stable,
            remembered = record.remembered,
            name = record.name,
            manufacturer = record.manufacturer,
            model = record.model,
            vendorId = record.vendorId,
            productId = record.productId,
            serialPresent = record.serialPresent,
            collision = record.scope == IdentityScope.SERIAL && endpoints.size > 1,
            lastSeenNs = record.lastSeenNs,
            endpointIds = endpoints.map { it.deviceId },
        )
    }

    /**
     * Publishes an identity record when its observable state changed.
     *
     * Availability counts and collision state are derived from the current endpoints, so an
     * `identity.changed` event is emitted whenever an endpoint appears or disappears even though
     * the stored record itself did not change.
     */
    private fun publishIdentity(identityKey: String) {
        val record = identities[identityKey] ?: return
        val info = identityInfo(record)
        // `last_seen_ns` advances on every observation and is not a state change, so it is
        // excluded from the signature that decides whether an event is emitted.
        val signature = listOf(
            info.scope.wire, info.stable, info.remembered, info.name, info.manufacturer,
            info.model, info.vendorId, info.productId, info.serialPresent, info.collision,
            info.endpointIds.joinToString(","),
        ).joinToString("|")
        if (identitySignatures[identityKey] == signature) return
        identitySignatures[identityKey] = signature
        revision += 1uL
        broadcastIdentityChanged(info)
    }

    private fun markIdentityDirty() {
        identityStoreDirty = true
    }

    /**
     * Removes an identity record and its persistent entry.
     *
     * Endpoints that are currently available stay usable; they are re-recorded as unremembered
     * observations by the next discovery callback. Unavailable endpoints of that identity are
     * dropped with their endpoint record.
     */
    private fun removeIdentity(identityKey: String, reason: String) {
        val record = identities.remove(identityKey) ?: return
        identitySignatures.remove(identityKey)
        markIdentityDirty()
        log("identity ${record.key} removed: $reason")
        revision += 1uL
        broadcastIdentityRemoved(identityKey)
        devices.values.filter { it.identityKey == identityKey }.toList().forEach { entry ->
            if (!entry.available) removeEndpoint(entry, "its identity was forgotten")
        }
    }

    /** Drops an endpoint-scoped identity once no endpoint uses it. */
    private fun pruneIdentityIfUnobserved(identityKey: String) {
        val record = identities[identityKey] ?: return
        if (record.stable || record.remembered) return
        if (devices.values.any { it.identityKey == identityKey }) return
        identities.remove(identityKey)
        identitySignatures.remove(identityKey)
        revision += 1uL
        broadcastIdentityRemoved(identityKey)
    }

    /**
     * Bounds registry growth.
     *
     * Endpoint-scoped identities are dropped first, then unremembered observations least recently
     * seen. Explicitly remembered identities are retained until they are forgotten.
     */
    private fun enforceIdentityBound() {
        val max = settings.limits.maxKnownIdentities.coerceAtLeast(1)
        if (identities.size <= max) return
        val victims = identities.values
            .filter { !it.remembered }
            .sortedWith(compareBy({ it.stable }, { it.lastSeenLeaseNs }))
        for (record in victims.toList()) {
            if (identities.size <= max) break
            identities.remove(record.key)
            identitySignatures.remove(record.key)
            markIdentityDirty()
            revision += 1uL
            broadcastIdentityRemoved(record.key)
        }
    }

    private fun loadIdentityStore() {
        val stored = try {
            identityPersistence.load()
        } catch (e: Exception) {
            log("identity store could not be read: ${e.message}")
            emptyList()
        }
        for (record in stored) {
            if (record.scope == IdentityScope.ENDPOINT) continue
            if (record.key.isBlank()) continue
            identities.putIfAbsent(record.key, record)
        }
        identityStoreDirty = false
    }

    private fun persistIdentityStore(force: Boolean = false) {
        if (!force && !identityStoreDirty) return
        identityStoreDirty = false
        val records = identities.values
            .filter { it.stable && it.scope != IdentityScope.ENDPOINT }
            .sortedBy { it.key }
            .map { it.copy() }
        try {
            identityPersistence.save(records)
        } catch (e: Exception) {
            identityStoreDirty = true
            log("identity store could not be written: ${e.message}")
        }
    }

    private fun markIdentityRemembered(identityKey: String) {
        val record = identities[identityKey] ?: return
        if (record.scope == IdentityScope.ENDPOINT || !record.stable) return
        if (record.remembered) return
        record.remembered = true
        markIdentityDirty()
        publishIdentity(identityKey)
    }

    /**
     * Endpoints that currently satisfy an identity resolution request.
     *
     * Filters are applied to observed metadata only; nothing here opens a device or claims a port.
     */
    private fun matchingEndpoints(
        identityKey: String,
        format: Format?,
        requireInput: Boolean,
        requireOutput: Boolean,
    ): List<DeviceEntry> = availableEndpoints(identityKey).filter { entry ->
        val endpointFormat = entry.runtime.handle?.format ?: entry.device.format
        if (format != null && endpointFormat != format) return@filter false
        val ports = entry.device.ports ?: return@filter !(requireInput || requireOutput)
        if (requireInput && ports.none { it.direction == PortDirection.INPUT }) return@filter false
        if (requireOutput && ports.none { it.direction == PortDirection.OUTPUT }) return@filter false
        true
    }

    private fun requestedFilters(body: Json.Obj): Triple<Format?, Boolean, Boolean> {
        val format = body.optionalString("format")?.let { wire ->
            Format.fromWire(wire)?.takeIf { it.isPayloadFormat }
                ?: throw WireError(
                    ErrorCode.INVALID_REQUEST,
                    "invalid format '$wire'",
                    mapOf("reason" to Json.str("INVALID_FORMAT")),
                )
        }
        return Triple(
            format,
            body.fields["require_input"]?.asBool("require_input") ?: false,
            body.fields["require_output"]?.asBool("require_output") ?: false,
        )
    }

    private fun markDeviceLost(deviceId: String) {
        val entry = devices[deviceId] ?: return
        if (!entry.available) return
        entry.available = false
        entry.lostAtLeaseNs = clock.leaseNs()
        entry.revision = ++revision
        invalidateDevice(entry, ErrorCode.DEVICE_UNAVAILABLE)
        entry.device = entry.device.copy(
            availability = Availability.UNAVAILABLE,
            nativeConnection = NativeConnection.DISCONNECTED,
        )
        val notified = broadcastDeviceChanged(entry)
        log(
            "endpoint $deviceId unavailable (identity=${entry.identityKey} retained); " +
                "device.changed dispatched to $notified client(s)",
        )
        publishIdentity(entry.identityKey)
        // An endpoint-scoped identity is never remembered: with no endpoint it means nothing.
        if (!entry.device.identity.stable) pruneIdentityIfUnobserved(entry.identityKey)
    }


    private fun invalidateDevice(entry: DeviceEntry, reason: ErrorCode) {
        releaseAllNative(entry)
        for (connection in connections.values.toList()) {
            for (handle in connection.handles.values.toList()) {
                if (handle.deviceId != entry.deviceId) continue
                for (stream in connection.streams.values.filter {
                    it.handleId == handle.handleId && !it.closed
                }.toList()) {
                    terminateStream(connection, stream, reason.wire)
                }
                for (lease in handle.leases.values.toList()) {
                    releaseLease(connection, handle, lease, reason.wire)
                }
            }
        }
    }

    private fun applyPortStatus(deviceId: String, status: BackendPortStatus) {
        val entry = devices[deviceId] ?: return
        entry.externalInputOwner = status.externalInputOwner
        entry.externalOutputReaders = status.externalOutputReaders
        entry.portStatusKnown = entry.portStatusKnown || status.known
        entry.revision = ++revision
        broadcastDeviceChanged(entry)
    }

    private fun completeScan(backendId: String, ok: Boolean, error: WireError?) {
        val scans = pendingScans.values.toList()
        for (scan in scans) {
            scan.remaining--
            if (scan.remaining > 0) continue
            pendingScans.remove(scan.scanId)
            val connection = connections[scan.connectionId] ?: continue
            connection.scans.remove(scan.scanId)
            send(
                connection,
                Wire.event(
                    "scan.finished",
                    Json.obj(
                        "scan_id" to Json.str(scan.scanId),
                        "ok" to Json.bool(ok),
                        "error" to (error?.let { Wire.errorJson(it) } ?: Json.Null),
                    ),
                ),
            )
        }
    }

    private fun broadcastDeviceChanged(entry: DeviceEntry): Int {
        val record = Wire.event(
            "device.changed",
            Json.obj(
                "revision" to Json.str(U64.format(entry.revision)),
                "device" to deviceInfo(entry).toJson(),
            ),
        )
        var notified = 0
        for (connection in connections.values.toList()) {
            if (!connection.negotiated) continue
            if (sendRaw(connection, record) != SendResult.FAILED) notified += 1
        }
        return notified
    }

    /** Announces a registry removal, which is distinct from a device becoming unavailable. */
    private fun broadcastDeviceRemoved(deviceId: String) {
        val record = Wire.event(
            "device.removed",
            Json.obj(
                "revision" to Json.str(U64.format(revision)),
                "device_id" to Json.str(deviceId),
            ),
        )
        for (connection in connections.values.toList()) {
            if (!connection.negotiated) continue
            sendRaw(connection, record)
        }
    }

    private fun broadcastIdentityChanged(info: IdentityInfo) {
        val record = Wire.event(
            "identity.changed",
            Json.obj(
                "revision" to Json.str(U64.format(revision)),
                "identity" to info.toJson(),
            ),
        )
        for (connection in connections.values.toList()) {
            if (!connection.negotiated) continue
            sendRaw(connection, record)
        }
    }

    private fun broadcastIdentityRemoved(identityKey: String) {
        val record = Wire.event(
            "identity.removed",
            Json.obj(
                "revision" to Json.str(U64.format(revision)),
                "identity_key" to Json.str(identityKey),
            ),
        )
        for (connection in connections.values.toList()) {
            if (!connection.negotiated) continue
            sendRaw(connection, record)
        }
    }

    private fun deviceInfo(entry: DeviceEntry): DeviceInfo {
        val runtime = entry.runtime
        val ports = entry.device.ports?.map { port ->
            val leases = countLeasesForPort(entry.deviceId, port.id, port.direction)
            PortInfo(
                id = port.id,
                direction = port.direction,
                number = port.number,
                name = port.name,
                availability = if (entry.available) {
                    entry.device.availability
                } else {
                    Availability.UNAVAILABLE
                },
                occupancy = occupancyFor(entry, port, leases),
                trampLeases = leases,
            )
        }
        return DeviceInfo(
            id = entry.deviceId,
            name = entry.device.name,
            identityStability = entry.device.identityStability,
            availability = if (entry.available) entry.device.availability else Availability.UNAVAILABLE,
            nativeConnection = if (entry.available) {
                entry.device.nativeConnection
            } else {
                NativeConnection.DISCONNECTED
            },
            trampOpen = runtime.handle != null,
            lastSeenNs = entry.lastSeenNs,
            metadataState = entry.device.metadataState,
            revision = entry.revision,
            transport = entry.device.transport,
            format = runtime.handle?.format ?: entry.device.format,
            defaultProtocol = entry.device.defaultProtocol,
            activeProtocol = MidiProtocol.UNKNOWN,
            nativeProtocolCode = entry.device.nativeProtocolCode,
            simulated = entry.device.simulated,
            ports = ports,
            identity = identityOf(entry),
        )
    }

    /** The wire identity object of an endpoint, with current collision state applied. */
    private fun identityOf(entry: DeviceEntry): DeviceIdentity {
        val identity = entry.device.identity
        val collision = identity.scope == IdentityScope.SERIAL &&
            availableEndpoints(identity.key).size > 1
        return DeviceIdentity(
            key = identity.key,
            scope = identity.scope,
            stable = identity.stable,
            vendorId = identity.vendorId,
            productId = identity.productId,
            serialPresent = identity.serialPresent,
            manufacturer = identity.manufacturer,
            model = identity.model,
            collision = collision,
        )
    }

    private fun occupancyFor(entry: DeviceEntry, port: BackendPort, leases: Int): PortOccupancy {
        if (!entry.available) return PortOccupancy.UNKNOWN
        return when (port.direction) {
            PortDirection.INPUT -> when {
                leases > 0 -> PortOccupancy.TRAMP
                entry.externalInputOwner -> PortOccupancy.EXTERNAL
                entry.portStatusKnown -> PortOccupancy.FREE
                else -> PortOccupancy.UNKNOWN
            }
            PortDirection.OUTPUT -> when {
                leases > 0 && entry.externalOutputReaders -> PortOccupancy.SHARED
                leases > 0 -> PortOccupancy.TRAMP
                entry.externalOutputReaders -> PortOccupancy.EXTERNAL
                entry.portStatusKnown -> PortOccupancy.FREE
                else -> PortOccupancy.UNKNOWN
            }
        }
    }

    private fun countLeasesForPort(deviceId: String, portId: String, direction: PortDirection): Int {
        var count = 0
        for (connection in connections.values) {
            for (handle in connection.handles.values) {
                if (handle.deviceId != deviceId) continue
                val lease = handle.leases[portId] ?: continue
                if (lease.active && lease.direction == direction) count++
            }
        }
        return count
    }

    private fun endpointFormat(entry: DeviceEntry): Format {
        val format = entry.runtime.handle?.format ?: entry.device.format
        if (format == Format.UNKNOWN) {
            throw WireError(
                ErrorCode.METADATA_UNKNOWN,
                "endpoint format is not known yet",
                mapOf("device_id" to Json.str(entry.deviceId)),
            )
        }
        return format
    }

    private fun resolvePort(entry: DeviceEntry, portId: String): BackendPort {
        val ports = entry.device.ports
            ?: throw WireError(
                ErrorCode.METADATA_UNKNOWN,
                "ports are not known yet",
                mapOf("device_id" to Json.str(entry.deviceId)),
            )
        return ports.firstOrNull { it.id == portId }
            ?: throw WireError(
                ErrorCode.UNKNOWN_PORT,
                "unknown port '$portId'",
                mapOf("device_id" to Json.str(entry.deviceId), "port_id" to Json.str(portId)),
            )
    }

    private fun requireAvailable(entry: DeviceEntry) {
        if (!entry.available) {
            throw WireError(
                ErrorCode.DEVICE_UNAVAILABLE,
                "device is not currently available",
                mapOf("device_id" to Json.str(entry.deviceId)),
            )
        }
    }

    private fun requireHandle(connection: ConnectionState, body: Json.Obj): HandleState {
        val handleId = body.requiredString("handle_id")
        val handle = connection.handles[handleId]
            ?: throw WireError(
                ErrorCode.STALE_SESSION,
                "unknown handle '$handleId'",
                mapOf("handle_id" to Json.str(handleId)),
            )
        if (handle.closed) {
            throw WireError(ErrorCode.STALE_SESSION, "handle is closed", mapOf("handle_id" to Json.str(handleId)))
        }
        return handle
    }

    // -----------------------------------------------------------------------------------------
    // Output and teardown
    // -----------------------------------------------------------------------------------------

    private fun send(connection: ConnectionState, record: String) {
        sendRaw(connection, record)
    }

    private fun sendChecked(connection: ConnectionState, requestId: String, body: Json.Obj) {
        val record = Wire.okResponse(requestId, body)
        val bytes = record.toByteArray(Charsets.UTF_8)
        if (bytes.size > settings.limits.frameBytes) {
            sendError(
                connection,
                requestId,
                WireError(
                    ErrorCode.RESOURCE_LIMIT,
                    "response exceeds the negotiated frame limit",
                    mapOf("frame_bytes" to Json.num(settings.limits.frameBytes.toLong())),
                ),
            )
            return
        }
        val result = connection.sink.send(bytes)
        if (result == SendResult.FAILED) closeConnectionInternal(connection, "transport failure")
        if (result == SendResult.CONGESTED) closeConnectionInternal(connection, "client cannot consume control messages")
    }

    private fun sendRaw(connection: ConnectionState, record: String): SendResult {
        if (connection.closed) return SendResult.FAILED
        val bytes = record.toByteArray(Charsets.UTF_8)
        if (bytes.size > settings.limits.frameBytes) {
            log("refusing to emit a ${bytes.size}-byte record")
            return SendResult.FAILED
        }
        return connection.sink.send(bytes)
    }

    private fun sendError(connection: ConnectionState, requestId: String, error: WireError) {
        send(connection, Wire.errorResponse(requestId, error))
    }

    /** Sends one event record; a congested or failed sink closes the connection as usual. */
    private fun sendEvent(connection: ConnectionState, name: String, body: Json.Obj) {
        send(connection, Wire.event(name, body))
    }

    private fun errorFor(e: Throwable): WireError = when (e) {
        is WireError -> e
        is JsonError -> WireError(ErrorCode.INVALID_REQUEST, e.message ?: "invalid JSON")
        is BackendException -> WireError(e.code, e.message ?: "native failure")
        else -> WireError(ErrorCode.INTERNAL_ERROR, e.message ?: e.javaClass.simpleName)
    }

    private fun closeConnectionInternal(connection: ConnectionState, reason: String) {
        if (connection.closed) return
        val pending = connection.pendingAuthorization
        if (pending != null) {
            connection.pendingAuthorization = null
            synchronized(pending) { pending.cancelled = true }
            try {
                pending.deferred.cancel()
            } catch (e: Throwable) {
                log("cancelling ${pending.pendingId} on close failed: ${e.message}")
            }
        }
        for (handle in connection.handles.values.toList()) {
            if (!handle.closed) closeHandle(connection, handle, ErrorCode.DISCONNECTED.wire)
        }
        connection.staged.clear()
        connection.streams.clear()
        connection.scans.clear()
        pendingScans.entries.removeIf { it.value.connectionId == connection.connectionId }
        connection.closed = true
        connections.remove(connection.connectionId)
        try {
            connection.sink.close()
        } catch (e: Throwable) {
            log("closing transport for ${connection.connectionId} failed: ${e.message}")
        }
        log("connection ${connection.connectionId} closed: $reason")
    }

    fun status(): CoreStatus = runCore {
        var leases = 0
        var streams = 0
        var pending = 0
        for (connection in connections.values) {
            for (handle in connection.handles.values) {
                leases += handle.leases.values.count { it.active }
            }
            streams += connection.streams.size
        }
        for (entry in devices.values) {
            for (writer in entry.runtime.writers.values) pending += writer.pending.size
        }
        CoreStatus(
            serverId = settings.serverId,
            epoch = settings.epoch,
            running = running,
            connections = connections.size,
            knownDevices = devices.size,
            availableDevices = devices.values.count { it.available },
            openDevices = devices.values.count { it.runtime.handle != null },
            activeLeases = leases,
            activeStreams = streams,
            pendingWrites = pending,
            revision = U64.format(revision),
            backends = backends.map { it.id },
        )
    }
}
