package dev.tramp.backend

import dev.tramp.protocol.ErrorCode

/**
 * One Bluetooth peripheral known to advertise the BLE MIDI service.
 *
 * The link address is the persistent identity evidence; the name and bond state only refine
 * descriptive metadata and identity stability.
 */
data class BluetoothMidiPeer(
    val address: String,
    val name: String?,
    val bonded: Boolean,
) {
    val key: String get() = HardwareIdentity.bluetooth(address, bonded, name).key

    companion object {
        private val addressPattern = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        fun from(address: String?, name: String?, bonded: Boolean): BluetoothMidiPeer? {
            val normalized = address?.trim()?.uppercase() ?: return null
            if (!addressPattern.matches(normalized)) return null
            if (normalized == "00:00:00:00:00:00" || normalized == "02:00:00:00:00:00") return null
            return BluetoothMidiPeer(normalized, name, bonded)
        }
    }
}

/** A persisted Bluetooth MIDI identity supplied by the TRAMP identity store. */
data class KnownBluetoothMidiIdentity(
    val key: String,
    val remembered: Boolean,
)

/** How a Bluetooth MIDI registration handle is obtained from Android's MIDI subsystem. */
enum class BluetoothMidiOpenKind(val wire: String) {
    /** MidiManager.openBluetoothDevice(): registers a confirmed BLE MIDI peripheral. */
    BLUETOOTH_DEVICE("open_bluetooth_device"),

    /** MidiManager.openDevice(): keeps an already registered Bluetooth MIDI device alive. */
    REGISTERED_DEVICE("open_registered_device"),
}

sealed class BluetoothMidiOpenOutcome<out R> {
    data class Success<R>(val resource: R) : BluetoothMidiOpenOutcome<R>()
    data class Failure(
        val message: String,
        val permissionDenied: Boolean = false,
    ) : BluetoothMidiOpenOutcome<Nothing>()
}

interface BluetoothMidiRegistrationBridge<R> {
    /** Starts an asynchronous native open. The callback must be invoked at most once per open. */
    fun open(
        peer: BluetoothMidiPeer,
        kind: BluetoothMidiOpenKind,
        callback: (BluetoothMidiOpenOutcome<R>) -> Unit,
    )

    /** Releases a held native registration handle. Called only when TRAMP releases the device. */
    fun close(resource: R, reason: String)
}

interface BluetoothMidiTask {
    fun cancel()
}

fun interface BluetoothMidiScheduler {
    /** Runs [task] after [delayMs] on the owner's thread. */
    fun schedule(delayMs: Long, task: () -> Unit): BluetoothMidiTask
}

data class BluetoothMidiRetryPolicy(
    /** Total attempts in one failure cycle, including the first attempt. */
    val maxAttempts: Int = 3,
    val initialDelayMs: Long = 2_000,
    val maxDelayMs: Long = 30_000,
    /** An open callback that never arrives is abandoned and retried after this bound. */
    val openTimeoutMs: Long = 15_000,
    /** After exhausting retries, a fresh external event is honoured again after this pause. */
    val exhaustedCooldownMs: Long = 60_000,
    /** A registration shorter than this counts as unstable and must not loop rapidly. */
    val stableRegistrationMs: Long = 30_000,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        require(initialDelayMs > 0) { "initialDelayMs must be positive" }
        require(maxDelayMs >= initialDelayMs) { "maxDelayMs must not be below initialDelayMs" }
        require(openTimeoutMs > 0) { "openTimeoutMs must be positive" }
        require(exhaustedCooldownMs >= 0) { "exhaustedCooldownMs must not be negative" }
        require(stableRegistrationMs >= 0) { "stableRegistrationMs must not be negative" }
    }

    /** Attempt is the number of attempts already made in this cycle (1 for the first retry). */
    fun retryDelayMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 20)
        val scaled = if (initialDelayMs > (Long.MAX_VALUE shr shift)) Long.MAX_VALUE else initialDelayMs shl shift
        return scaled.coerceAtMost(maxDelayMs)
    }
}

interface BluetoothMidiRegistrationListener<R> {
    /** A live registration handle now exists; client device handles may borrow [resource]. */
    fun onRegistrationAvailable(peer: BluetoothMidiPeer, resource: R, adopted: Boolean)

    /** The registration handle is being released; all client borrows are invalid already. */
    fun onRegistrationReleased(peer: BluetoothMidiPeer, resource: R, reason: String)
}

data class BluetoothMidiOpenError(
    val code: ErrorCode,
    val message: String,
    val retryScheduled: Boolean = false,
)

/**
 * A client-owned handle onto a retained Bluetooth MIDI registration.
 *
 * Closing it releases only the client's logical handle. It never closes the native `MidiDevice`
 * and never releases the registration: that lifetime belongs exclusively to the coordinator.
 */
class BluetoothMidiBorrow<R> internal constructor(
    val peer: BluetoothMidiPeer,
    val resource: R,
    private val stillRegistered: () -> Boolean,
) : AutoCloseable {
    @Volatile
    private var clientClosed = false

    val isAvailable: Boolean get() = !clientClosed && stillRegistered()

    override fun close() {
        clientClosed = true
    }
}

/**
 * Owns Android Bluetooth MIDI registration handles independently of client port leases.
 *
 * It turns event-driven triggers (filtered BLE advertisements, ACL connect/disconnect, adapter
 * state, MIDI device lifecycle and startup reconciliation) into at most one in-flight
 * openBluetoothDevice()/openDevice() call per peripheral, keeps the returned handle alive while
 * TRAMP runs, bounds retries and closes stale asynchronous callbacks.
 *
 * This class contains no Android API calls and runs deterministically under unit tests.
 */
class BluetoothMidiRegistrationCoordinator<R>(
    private val bridge: BluetoothMidiRegistrationBridge<R>,
    private val scheduler: BluetoothMidiScheduler,
    private val nowMs: () -> Long,
    private val listener: BluetoothMidiRegistrationListener<R>,
    private val policy: BluetoothMidiRetryPolicy = BluetoothMidiRetryPolicy(),
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private val peers = LinkedHashMap<String, PeerState>()
    private val registered = LinkedHashMap<String, ActiveRegistration<R>>()
    private val pending = LinkedHashMap<String, PendingOpen<R>>()
    private val waiters = HashMap<String, MutableList<(BluetoothMidiBorrow<R>?, BluetoothMidiOpenError?) -> Unit>>()
    private var enabled = false
    private var tokenCounter = 0L
    private var seenCounter = 0L

    private class PeerState(var peer: BluetoothMidiPeer) {
        var confirmed = false
        var attempts = 0
        var blockedUntilMs = 0L
        var permissionBlocked = false
        var removalStrikes = 0
        var registeredAtMs = 0L
        var retryTask: BluetoothMidiTask? = null
        var lastKind = BluetoothMidiOpenKind.BLUETOOTH_DEVICE
        var lastSeenSeq = 0L
    }

    private class ActiveRegistration<R>(val peer: BluetoothMidiPeer, val resource: R) {
        @Volatile
        var released = false
    }

    private class PendingOpen<R>(
        val peer: BluetoothMidiPeer,
        val kind: BluetoothMidiOpenKind,
        val token: Long,
        val attempt: Int,
        var timeoutTask: BluetoothMidiTask? = null,
    )

    // -----------------------------------------------------------------------------------------
    // Discovery and lifecycle events
    // -----------------------------------------------------------------------------------------

    /** Adapter on/off transitions reconcile registrations and reconnect confirmed peers. */
    fun onAdapterState(enabled: Boolean) {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            if (this.enabled == enabled) return
            this.enabled = enabled
            if (enabled) {
                log("Bluetooth adapter available: reconciling ${peers.size} confirmed Bluetooth MIDI peer(s)")
                for ((key, state) in peers) {
                    state.attempts = 0
                    state.blockedUntilMs = 0
                    state.permissionBlocked = false
                    state.removalStrikes = 0
                    state.retryTask?.cancel()
                    state.retryTask = null
                    if (state.confirmed && !registered.containsKey(key) && !pending.containsKey(key)) {
                        requestOpenLocked(key, state.lastKind, fresh = true, actions = actions)
                    }
                }
            } else {
                log("Bluetooth adapter unavailable: releasing Bluetooth MIDI registrations")
                for (key in pending.keys.toList()) {
                    cancelPendingLocked(key, "Bluetooth adapter unavailable", ErrorCode.DEVICE_UNAVAILABLE, actions)
                }
                for ((key, state) in peers) {
                    state.retryTask?.cancel()
                    state.retryTask = null
                    state.attempts = 0
                    state.blockedUntilMs = 0
                    state.permissionBlocked = false
                    state.removalStrikes = 0
                    failWaitersLocked(
                        key,
                        ErrorCode.DEVICE_UNAVAILABLE,
                        "Bluetooth adapter unavailable",
                        actions,
                    )
                }
                for (key in registered.keys.toList()) {
                    releaseRegistrationLocked(key, "Bluetooth adapter turned off", resetAttempts = true, actions)
                }
            }
        }
        runActions(actions)
    }

    /**
     * Removes all registrations, pending opens, retries and known peers. Used when the TRAMP
     * backend stops; every retained MidiDevice is closed with an explicit reason.
     */
    fun stop() {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            enabled = false
            for (key in pending.keys.toList()) {
                cancelPendingLocked(key, "backend stopped", ErrorCode.SERVICE_UNAVAILABLE, actions)
            }
            for ((key, state) in peers) {
                state.retryTask?.cancel()
                state.retryTask = null
                failWaitersLocked(key, ErrorCode.SERVICE_UNAVAILABLE, "backend stopped", actions)
            }
            for (key in registered.keys.toList()) {
                releaseRegistrationLocked(key, "backend stopped", resetAttempts = true, actions)
            }
            waiters.clear()
            peers.clear()
        }
        runActions(actions)
    }

    /**
     * Releases every native registration and pending attempt while keeping the coordinator
     * ready to reconcile again when the blocking condition (for example a revoked permission)
     * is cleared. Used by permission revocation and adapter loss.
     */
    fun releaseAll(reason: String) {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            for (key in pending.keys.toList()) {
                cancelPendingLocked(key, reason, ErrorCode.PERMISSION_DENIED, actions)
            }
            for ((key, state) in peers) {
                state.retryTask?.cancel()
                state.retryTask = null
                state.attempts = 0
                state.blockedUntilMs = 0
                state.permissionBlocked = false
                state.removalStrikes = 0
                failWaitersLocked(key, ErrorCode.PERMISSION_DENIED, reason, actions)
            }
            for (key in registered.keys.toList()) {
                releaseRegistrationLocked(key, reason, resetAttempts = true, actions)
            }
        }
        runActions(actions)
    }

    /**
     * A BLE scanner delivered a peripheral matching the MIDI service UUID filter. This is the
     * primary event that registers a newly available BLE MIDI device before any Android ACL
     * connection exists.
     */
    fun onBleAdvertised(peer: BluetoothMidiPeer) {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            val existing = peers[peer.key]
            val firstConfirmation = existing == null || !existing.confirmed
            if (existing == null && peers.size >= MAX_KNOWN_PEERS) evictOldestLocked()
            val state = existing ?: PeerState(peer).also { peers[peer.key] = it }
            state.peer = peer
            state.confirmed = true
            state.lastSeenSeq = ++seenCounter
            if (!enabled) return
            if (registered.containsKey(peer.key) || pending.containsKey(peer.key)) return
            val now = nowMs()
            val cooldownElapsed = (state.attempts >= policy.maxAttempts ||
                state.removalStrikes >= policy.maxAttempts) && now >= state.blockedUntilMs
            requestOpenLocked(
                key = peer.key,
                kind = BluetoothMidiOpenKind.BLUETOOTH_DEVICE,
                fresh = firstConfirmation || cooldownElapsed,
                actions = actions,
            )
        }
        runActions(actions)
    }

    /**
     * An Android ACL connection event arrived. A peripheral is only opened when [confirmed]
     * proves BLE MIDI support (cached scan result or known MIDI identity); an arbitrary bonded
     * Bluetooth device is never opened as a MIDI device.
     */
    fun onAclConnected(peer: BluetoothMidiPeer, confirmed: Boolean): Boolean {
        val actions = ArrayList<() -> Unit>()
        var accepted = false
        synchronized(lock) {
            val existing = peers[peer.key]
            if (!confirmed && existing?.confirmed != true) return false
            val state = existing ?: PeerState(peer).also { peers[peer.key] = it }
            state.peer = peer
            state.confirmed = true
            if (confirmed) state.permissionBlocked = false
            state.lastSeenSeq = ++seenCounter
            accepted = true
            if (enabled && !registered.containsKey(peer.key) && !pending.containsKey(peer.key)) {
                requestOpenLocked(
                    key = peer.key,
                    kind = BluetoothMidiOpenKind.BLUETOOTH_DEVICE,
                    fresh = true,
                    actions = actions,
                )
            }
        }
        runActions(actions)
        return accepted
    }

    /** A Bluetooth disconnection invalidates pending opens and the live registration handle. */
    fun onAclDisconnected(key: String, reason: String = "Bluetooth disconnected") {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            cancelPendingLocked(key, reason, ErrorCode.DEVICE_UNAVAILABLE, actions)
            cancelRetryLocked(key)
            failWaitersLocked(key, ErrorCode.DEVICE_UNAVAILABLE, reason, actions)
            releaseRegistrationLocked(key, reason, resetAttempts = true, actions)
            peers[key]?.let {
                it.attempts = 0
                it.blockedUntilMs = 0
                it.removalStrikes = 0
            }
        }
        runActions(actions)
    }

    /** Android enumerated an already registered Bluetooth MIDI device; adopt its handle. */
    fun onAndroidDeviceAdded(peer: BluetoothMidiPeer) {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            val state = peers[peer.key] ?: PeerState(peer).also { peers[peer.key] = it }
            state.peer = peer
            state.confirmed = true
            state.permissionBlocked = false
            state.lastSeenSeq = ++seenCounter
            if (!enabled) return
            if (registered.containsKey(peer.key) || pending.containsKey(peer.key)) return
            requestOpenLocked(
                key = peer.key,
                kind = BluetoothMidiOpenKind.REGISTERED_DEVICE,
                fresh = true,
                actions = actions,
            )
        }
        runActions(actions)
    }

    /** Android removed a MIDI device (disconnect, adapter off or another owner closing it). */
    fun onAndroidDeviceRemoved(key: String, reason: String = "Android removed the MIDI device") {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            cancelPendingLocked(key, reason, ErrorCode.DEVICE_UNAVAILABLE, actions)
            cancelRetryLocked(key)
            failWaitersLocked(key, ErrorCode.DEVICE_UNAVAILABLE, reason, actions)
            val state = peers[key]
            val active = registered[key]
            if (state != null && active != null) {
                val age = nowMs() - state.registeredAtMs
                state.removalStrikes = if (age >= policy.stableRegistrationMs) {
                    0
                } else {
                    state.removalStrikes + 1
                }
            }
            releaseRegistrationLocked(key, reason, resetAttempts = false, actions)
            if (state != null && active != null && enabled && state.confirmed) {
                if (state.removalStrikes >= policy.maxAttempts) {
                    state.blockedUntilMs = nowMs() + policy.exhaustedCooldownMs
                    log(
                        "Bluetooth MIDI reconnect paused for ${state.peer.address} after " +
                            "${state.removalStrikes} unstable registration(s); next external trigger " +
                            "accepted in ${policy.exhaustedCooldownMs} ms",
                    )
                } else {
                    val delay = policy.retryDelayMs(state.removalStrikes.coerceAtLeast(1))
                    state.retryTask = scheduler.schedule(delay) { onRetryDue(key) }
                    log(
                        "Bluetooth MIDI reconnect scheduled for ${state.peer.address} in $delay ms " +
                            "after the registration was removed",
                    )
                }
            }
        }
        runActions(actions)
    }

    /**
     * Startup/adapter-on reconciliation for previously known eligible Bluetooth MIDI peers.
     * They are opened even when they are not advertising (Android's BLE MIDI implementation
     * connects to the known peripheral).
     */
    fun reconnectKnown(peers: List<BluetoothMidiPeer>) {
        if (peers.isEmpty()) return
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            for (peer in peers) {
                val state = this.peers[peer.key] ?: PeerState(peer).also { this.peers[peer.key] = it }
                state.peer = peer
                state.confirmed = true
                state.lastSeenSeq = ++seenCounter
                state.attempts = 0
                state.blockedUntilMs = 0
                state.permissionBlocked = false
                state.removalStrikes = 0
                state.retryTask?.cancel()
                state.retryTask = null
                if (enabled && !registered.containsKey(peer.key) && !pending.containsKey(peer.key)) {
                    requestOpenLocked(
                        key = peer.key,
                        kind = BluetoothMidiOpenKind.BLUETOOTH_DEVICE,
                        fresh = true,
                        actions = actions,
                    )
                }
            }
        }
        runActions(actions)
    }

    /** Permission grant, explicit client scan or adapter recovery re-arms confirmed peers. */
    fun rearmConfirmedPeers() {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            for ((key, state) in peers) {
                if (!state.confirmed) continue
                state.attempts = 0
                state.blockedUntilMs = 0
                state.permissionBlocked = false
                state.removalStrikes = 0
                state.retryTask?.cancel()
                state.retryTask = null
                if (enabled && !registered.containsKey(key) && !pending.containsKey(key)) {
                    requestOpenLocked(key, state.lastKind, fresh = true, actions = actions)
                }
            }
        }
        runActions(actions)
    }

    // -----------------------------------------------------------------------------------------
    // Client access and state queries
    // -----------------------------------------------------------------------------------------

    /** Borrows the retained registration handle. Closing the borrow never closes the device. */
    fun borrow(key: String): BluetoothMidiBorrow<R>? = synchronized(lock) {
        val active = registered[key] ?: return@synchronized null
        BluetoothMidiBorrow(active.peer, active.resource) { !active.released }
    }

    /**
     * Client-facing acquisition: returns the retained registration when present, otherwise
     * shares the single in-flight open or starts one bounded attempt. Concurrent callers never
     * create duplicate native opens.
     */
    fun acquire(
        key: String,
        kind: BluetoothMidiOpenKind,
        callback: (BluetoothMidiBorrow<R>?, BluetoothMidiOpenError?) -> Unit,
    ) {
        val actions = ArrayList<() -> Unit>()
        var immediateBorrow: BluetoothMidiBorrow<R>? = null
        var immediateError: BluetoothMidiOpenError? = null
        synchronized(lock) {
            val active = registered[key]
            if (active != null) {
                immediateBorrow = BluetoothMidiBorrow(active.peer, active.resource) { !active.released }
            } else {
                val state = peers[key]
                when {
                    state == null || !state.confirmed -> immediateError = BluetoothMidiOpenError(
                        ErrorCode.UNKNOWN_DEVICE,
                        "not a confirmed Bluetooth MIDI device",
                    )
                    !enabled -> immediateError = BluetoothMidiOpenError(
                        ErrorCode.DEVICE_UNAVAILABLE,
                        "Bluetooth is not currently available",
                    )
                    state.permissionBlocked -> immediateError = BluetoothMidiOpenError(
                        ErrorCode.PERMISSION_DENIED,
                        "Bluetooth permission is required before opening Bluetooth MIDI devices",
                    )
                    pending.containsKey(key) -> addWaiterLocked(key, callback)
                    state.retryTask != null -> addWaiterLocked(key, callback)
                    nowMs() < state.blockedUntilMs -> immediateError = BluetoothMidiOpenError(
                        ErrorCode.DEVICE_UNAVAILABLE,
                        "Bluetooth MIDI reconnect is in cooldown after repeated failures",
                    )
                    else -> {
                        addWaiterLocked(key, callback)
                        val fresh = state.attempts >= policy.maxAttempts ||
                            state.removalStrikes >= policy.maxAttempts
                        requestOpenLocked(key, kind, fresh = fresh, actions = actions)
                    }
                }
            }
        }
        val borrow = immediateBorrow
        val error = immediateError
        if (borrow != null) {
            callback(borrow, null)
        } else if (error != null) {
            callback(null, error)
        } else {
            runActions(actions)
        }
    }

    fun isRegistered(key: String): Boolean = synchronized(lock) { registered.containsKey(key) }

    fun isPending(key: String): Boolean = synchronized(lock) { pending.containsKey(key) }

    fun isConfirmed(key: String): Boolean = synchronized(lock) { peers[key]?.confirmed == true }

    // -----------------------------------------------------------------------------------------
    // Internal state transitions
    // -----------------------------------------------------------------------------------------

    private fun requestOpenLocked(
        key: String,
        kind: BluetoothMidiOpenKind,
        fresh: Boolean,
        actions: MutableList<() -> Unit>,
    ) {
        if (!enabled) return
        val state = peers[key] ?: return
        if (!state.confirmed) return
        if (state.permissionBlocked && !fresh) return
        if (registered.containsKey(key) || pending.containsKey(key)) return
        if (fresh) {
            state.attempts = 0
            state.blockedUntilMs = 0
            state.permissionBlocked = false
            state.removalStrikes = 0
            state.retryTask?.cancel()
            state.retryTask = null
        } else {
            if (state.retryTask != null) return
            if (nowMs() < state.blockedUntilMs) return
        }
        if (state.attempts >= policy.maxAttempts) return
        state.attempts += 1
        state.lastKind = kind
        val attempt = state.attempts
        val token = ++tokenCounter
        val peer = state.peer
        val pendingEntry = PendingOpen<R>(peer, kind, token, attempt)
        pending[key] = pendingEntry
        pendingEntry.timeoutTask = scheduler.schedule(policy.openTimeoutMs) { onOpenTimeout(key, token) }
        log("Bluetooth MIDI open requested: ${peer.address} kind=${kind.wire} attempt=$attempt/${policy.maxAttempts}")
        actions += {
            try {
                bridge.open(peer, kind) { outcome -> completeOpen(key, token, outcome) }
            } catch (e: Throwable) {
                completeOpen(key, token, BluetoothMidiOpenOutcome.Failure(e.message ?: "open request failed"))
            }
        }
    }

    private fun completeOpen(key: String, token: Long, outcome: BluetoothMidiOpenOutcome<R>) {
        val actions = ArrayList<() -> Unit>()
        var staleSuccess: R? = null
        var logMessage: String? = null
        synchronized(lock) {
            val pendingEntry = pending[key]
            if (pendingEntry == null || pendingEntry.token != token) {
                if (outcome is BluetoothMidiOpenOutcome.Success) {
                    staleSuccess = outcome.resource
                    logMessage = "Bluetooth MIDI open callback was stale; closing late handle for $key"
                } else {
                    logMessage = "ignoring stale Bluetooth MIDI open failure for $key"
                }
            } else {
                pending.remove(key)
                pendingEntry.timeoutTask?.cancel()
                pendingEntry.timeoutTask = null
                val state = peers[key]
                val waiting = waiters.remove(key) ?: emptyList()
                when (outcome) {
                    is BluetoothMidiOpenOutcome.Success -> {
                        val peer = state?.peer ?: pendingEntry.peer
                        val active = ActiveRegistration(peer, outcome.resource)
                        registered[key] = active
                        state?.let {
                            it.attempts = 0
                            it.blockedUntilMs = 0
                            it.registeredAtMs = nowMs()
                            it.retryTask?.cancel()
                            it.retryTask = null
                        }
                        log(
                            "Bluetooth MIDI open succeeded: ${peer.address} kind=${pendingEntry.kind.wire}; " +
                                "registration handle retained",
                        )
                        actions += {
                            listener.onRegistrationAvailable(
                                peer,
                                outcome.resource,
                                pendingEntry.kind == BluetoothMidiOpenKind.REGISTERED_DEVICE,
                            )
                        }
                        for (waiter in waiting) {
                            val borrow = BluetoothMidiBorrow(peer, outcome.resource) { !active.released }
                            actions += { waiter(borrow, null) }
                        }
                    }
                    is BluetoothMidiOpenOutcome.Failure -> {
                        val peer = state?.peer ?: pendingEntry.peer
                        log(
                            "Bluetooth MIDI open failed: ${peer.address} kind=${pendingEntry.kind.wire} " +
                                "attempt=${pendingEntry.attempt}/${policy.maxAttempts}: ${outcome.message}" +
                                if (outcome.permissionDenied) " (permission denied)" else "",
                        )
                        if (outcome.permissionDenied) state?.permissionBlocked = true
                        val retryDelay = if (outcome.permissionDenied || state == null) {
                            null
                        } else {
                            scheduleRetryLocked(key, state)
                        }
                        val error = BluetoothMidiOpenError(
                            code = if (outcome.permissionDenied) {
                                ErrorCode.PERMISSION_DENIED
                            } else {
                                ErrorCode.DEVICE_UNAVAILABLE
                            },
                            message = outcome.message,
                            retryScheduled = retryDelay != null,
                        )
                        for (waiter in waiting) {
                            actions += { waiter(null, error) }
                        }
                    }
                }
            }
        }
        val late = staleSuccess
        val message = logMessage
        if (late != null) {
            if (message != null) log(message)
            closeStaleResource(late, "stale open callback")
        } else if (message != null) {
            log(message)
        }
        runActions(actions)
    }

    private fun onOpenTimeout(key: String, token: Long) {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            val pendingEntry = pending[key] ?: return
            if (pendingEntry.token != token) return
            pending.remove(key)
            pendingEntry.timeoutTask = null
            val state = peers[key]
            val waiting = waiters.remove(key) ?: emptyList()
            log(
                "Bluetooth MIDI open failed: ${pendingEntry.peer.address} kind=${pendingEntry.kind.wire} " +
                    "attempt=${pendingEntry.attempt}/${policy.maxAttempts}: " +
                    "no callback within ${policy.openTimeoutMs} ms",
            )
            val retryDelay = if (state == null) null else scheduleRetryLocked(key, state)
            val error = BluetoothMidiOpenError(
                code = ErrorCode.TIMEOUT,
                message = "Bluetooth MIDI open did not complete in time",
                retryScheduled = retryDelay != null,
            )
            for (waiter in waiting) {
                actions += { waiter(null, error) }
            }
        }
        runActions(actions)
    }

    private fun onRetryDue(key: String) {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            val state = peers[key] ?: return
            state.retryTask = null
            if (!enabled || !state.confirmed) return
            if (registered.containsKey(key) || pending.containsKey(key)) return
            if (nowMs() < state.blockedUntilMs) return
            requestOpenLocked(key, state.lastKind, fresh = false, actions = actions)
        }
        runActions(actions)
    }

    private fun scheduleRetryLocked(key: String, state: PeerState): Long? {
        if (state.attempts >= policy.maxAttempts) {
            state.blockedUntilMs = nowMs() + policy.exhaustedCooldownMs
            log(
                "Bluetooth MIDI open retries exhausted for ${state.peer.address} after " +
                    "${state.attempts} attempt(s); next external trigger accepted in " +
                    "${policy.exhaustedCooldownMs} ms",
            )
            return null
        }
        val delay = policy.retryDelayMs(state.attempts)
        state.retryTask?.cancel()
        state.retryTask = scheduler.schedule(delay) { onRetryDue(key) }
        log("Bluetooth MIDI open retry scheduled for ${state.peer.address} in $delay ms")
        return delay
    }

    private fun cancelRetryLocked(key: String) {
        val state = peers[key] ?: return
        state.retryTask?.cancel()
        state.retryTask = null
    }

    private fun failWaitersLocked(
        key: String,
        code: ErrorCode,
        message: String,
        actions: MutableList<() -> Unit>,
    ) {
        val waiting = waiters.remove(key) ?: return
        if (waiting.isEmpty()) return
        val error = BluetoothMidiOpenError(code, message)
        for (waiter in waiting) {
            actions += { waiter(null, error) }
        }
    }

    private fun cancelPendingLocked(
        key: String,
        reason: String,
        code: ErrorCode,
        actions: MutableList<() -> Unit>,
    ) {
        val pendingEntry = pending.remove(key) ?: return
        pendingEntry.timeoutTask?.cancel()
        pendingEntry.timeoutTask = null
        log("Bluetooth MIDI open attempt cancelled: ${pendingEntry.peer.address} kind=${pendingEntry.kind.wire}: $reason")
        val error = BluetoothMidiOpenError(code, reason)
        val waiting = waiters.remove(key) ?: emptyList()
        for (waiter in waiting) {
            actions += { waiter(null, error) }
        }
    }

    private fun releaseRegistrationLocked(
        key: String,
        reason: String,
        resetAttempts: Boolean,
        actions: MutableList<() -> Unit>,
    ) {
        val active = registered.remove(key) ?: return
        active.released = true
        val state = peers[key]
        if (state != null && resetAttempts) {
            state.attempts = 0
            state.blockedUntilMs = 0
            state.retryTask?.cancel()
            state.retryTask = null
        }
        val peer = active.peer
        val resource = active.resource
        actions += { log("Bluetooth MIDI registration handle released: ${peer.address} reason=$reason") }
        actions += { listener.onRegistrationReleased(peer, resource, reason) }
        actions += {
            try {
                bridge.close(resource, reason)
            } catch (e: Throwable) {
                log("closing Bluetooth MIDI registration handle failed for ${peer.address}: ${e.message}")
            }
        }
    }

    private fun closeStaleResource(resource: R, reason: String) {
        try {
            bridge.close(resource, reason)
        } catch (e: Throwable) {
            log("closing stale Bluetooth MIDI handle failed: ${e.message}")
        }
    }

    private fun addWaiterLocked(
        key: String,
        callback: (BluetoothMidiBorrow<R>?, BluetoothMidiOpenError?) -> Unit,
    ) {
        waiters.getOrPut(key) { ArrayList() } += callback
    }

    private fun evictOldestLocked() {
        val victim = peers.values
            .filter { candidate ->
                peers.entries.none { (key, state) ->
                    state === candidate && (registered.containsKey(key) || pending.containsKey(key))
                }
            }
            .minByOrNull { it.lastSeenSeq }
            ?: return
        val key = peers.entries.firstOrNull { it.value === victim }?.key ?: return
        victim.retryTask?.cancel()
        peers.remove(key)
    }

    private fun runActions(actions: List<() -> Unit>) {
        for (action in actions) {
            try {
                action()
            } catch (e: Throwable) {
                log("Bluetooth MIDI registration callback failed: ${e.message}")
            }
        }
    }

    private companion object {
        const val MAX_KNOWN_PEERS = 64
    }
}
