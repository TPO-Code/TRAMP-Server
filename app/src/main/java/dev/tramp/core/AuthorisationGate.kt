package dev.tramp.core

/**
 * The user-facing side of interactive authorisation.
 *
 * The server's Android implementation presents the request as a notification with Allow/Deny
 * actions (and an activity fallback); tests supply a deterministic gate. Transport adapters never
 * decide authorisation themselves: they hand the request to this gate and report the operator's
 * decision back to the authenticator, which is where credentials are minted.
 */
interface AuthorisationGate {
    /**
     * Registers [spec] for operator attention. [decided] must be invoked exactly once, from any
     * thread, when the request reaches a terminal state. The returned handle withdraws the
     * request; it is idempotent.
     */
    fun request(spec: AuthorisationRequestSpec, decided: (AuthorisationDecision) -> Unit): AuthorisationHandle
}

/** A pending interactive request, described entirely by verified facts and client claims. */
data class AuthorisationRequestSpec(
    val pendingId: String,
    /** Client-supplied application label. A claim, never identity. */
    val clientName: String,
    /** Client-supplied host label. A claim, never identity. */
    val clientHost: String?,
    val clientVersion: String?,
    val transport: TransportKind,
    /** Platform link identity the server itself observed (address, accessory serial). */
    val transportIdentity: String?,
    val verificationCode: String,
    val channelBinding: String,
    val serverId: String,
    val serverName: String,
    val expiresInMs: Long,
)

/** The terminal state of one operator decision. */
sealed class AuthorisationDecision {
    object Approved : AuthorisationDecision()
    object Denied : AuthorisationDecision()
    object Expired : AuthorisationDecision()
    object Cancelled : AuthorisationDecision()
}

/** Withdraws a pending request. Idempotent; safe to call after the decision was delivered. */
interface AuthorisationHandle {
    fun cancel()

    /** The state the request currently has, for diagnostics and the server UI. */
    fun state(): AuthorisationState
}

/**
 * Records the lifecycle of pending requests for the server's status screen and for tests.
 *
 * It is deliberately a value-type log rather than UI: the gate owns presentation, this owns the
 * protocol states the specification requires (pending, approved, denied, expired, cancelled).
 */
class AuthorisationLedger {
    data class Entry(
        val pendingId: String,
        val clientName: String,
        val clientHost: String?,
        val transport: String,
        val identity: String?,
        val state: AuthorisationState,
        val updatedLeaseNs: Long,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun record(spec: AuthorisationRequestSpec, state: AuthorisationState, leaseNs: Long) {
        entries[spec.pendingId] = Entry(
            pendingId = spec.pendingId,
            clientName = spec.clientName,
            clientHost = spec.clientHost,
            transport = spec.transport.wire,
            identity = spec.transportIdentity,
            state = state,
            updatedLeaseNs = leaseNs,
        )
        // Keep the log bounded: the most recent 32 requests are enough for diagnostics.
        while (entries.size > 32) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    @Synchronized
    fun all(): List<Entry> = entries.values.toList()

    @Synchronized
    fun pending(): List<Entry> = entries.values.filter { it.state == AuthorisationState.PENDING }
}
