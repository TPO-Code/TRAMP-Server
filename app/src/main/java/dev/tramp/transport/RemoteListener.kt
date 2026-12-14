package dev.tramp.transport

import dev.tramp.core.TransportKind

/** Status of one remote listener, for the configuration interface and diagnostics. */
data class ListenerStatus(
    val kind: TransportKind,
    val enabled: Boolean,
    val running: Boolean,
    val detail: String,
    val clients: Int,
    val lastError: String? = null,
)

/**
 * A remote transport listener.
 *
 * A listener owns platform sockets, streams and framing and hands every accepted connection to
 * the shared server core. It makes no protocol decisions: authorization, negotiation, registry,
 * leases and routing are identical for every transport because they live in the core.
 *
 * Implementations must be safe to start and stop repeatedly: the service restarts them when
 * Bluetooth or USB availability changes.
 */
interface RemoteListener {
    val kind: TransportKind

    /** Starts listening. Failures are recorded in [lastError] and reported by [status]. */
    fun start()

    /** Stops listening and closes every session this listener owns. Idempotent. */
    fun stop()

    fun isRunning(): Boolean

    fun clientCount(): Int

    fun lastError(): String?

    /** A status record for the UI; [detail] is the listener's own address description. */
    fun status(enabled: Boolean, detail: String): ListenerStatus = ListenerStatus(
        kind = kind,
        enabled = enabled,
        running = isRunning(),
        detail = detail,
        clients = clientCount(),
        lastError = lastError(),
    )
}
