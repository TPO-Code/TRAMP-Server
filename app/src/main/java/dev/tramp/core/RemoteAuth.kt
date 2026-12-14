package dev.tramp.core

import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Json
import dev.tramp.protocol.WireError
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asString
import dev.tramp.protocol.opt
import dev.tramp.protocol.optionalBool
import dev.tramp.protocol.optionalString
import dev.tramp.protocol.requiredString
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * A client installation the server has authorised.
 *
 * [keyHash] is the SHA-256 of the client key; the key itself is never stored. [transports] and
 * [identities] record where the client has connected from, for diagnostics and optional binding.
 */
data class TrustedClient(
    val clientId: String,
    val name: String,
    val keyHash: String,
    val createdNs: Long,
    val lastSeenNs: Long,
    val transports: List<String> = emptyList(),
    val identities: List<String> = emptyList(),
) {
    fun toJson(): Json.Obj = Json.obj(
        "client_id" to Json.str(clientId),
        "name" to Json.str(name),
        "key_hash" to Json.str(keyHash),
        "created_ns" to Json.str(createdNs.toString()),
        "last_seen_ns" to Json.str(lastSeenNs.toString()),
        "transports" to Json.arr(transports.map { Json.str(it) }),
        "identities" to Json.arr(identities.map { Json.str(it) }),
    )

    companion object {
        fun fromJson(value: Json.Obj): TrustedClient = TrustedClient(
            clientId = value.requiredString("client_id"),
            name = value.requiredString("name"),
            keyHash = value.requiredString("key_hash"),
            createdNs = value.requiredString("created_ns").toLong(),
            lastSeenNs = value.requiredString("last_seen_ns").toLong(),
            transports = value.opt("transports")?.asArray("transports")?.map { it.asString("transport") }
                ?: emptyList(),
            identities = value.opt("identities")?.asArray("identities")?.map { it.asString("identity") }
                ?: emptyList(),
        )
    }
}

/**
 * Persistent storage for authorised clients. The server's Android implementation writes a JSON
 * document to the application's private files directory; tests use [InMemoryClientTrustStore].
 */
interface ClientTrustStore {
    fun all(): List<TrustedClient>
    fun find(clientId: String): TrustedClient?

    /** Stores or replaces a client. */
    fun put(client: TrustedClient)

    /** Removes a client, returning true when it existed. */
    fun remove(clientId: String): Boolean
}

class InMemoryClientTrustStore(initial: List<TrustedClient> = emptyList()) : ClientTrustStore {
    private val clients = LinkedHashMap<String, TrustedClient>()

    init {
        initial.forEach { clients[it.clientId] = it }
    }

    @Synchronized
    override fun all(): List<TrustedClient> = clients.values.toList()

    @Synchronized
    override fun find(clientId: String): TrustedClient? = clients[clientId]

    @Synchronized
    override fun put(client: TrustedClient) {
        clients[client.clientId] = client
    }

    @Synchronized
    override fun remove(clientId: String): Boolean = clients.remove(clientId) != null
}

/** The credential handed to a client once, in the welcome. */
data class IssuedCredential(val clientId: String, val clientKey: String) {
    fun toJson(): Json.Obj = Json.obj(
        "client_id" to Json.str(clientId),
        "client_key" to Json.str(clientKey),
    )
}

/**
 * Transport-neutral authentication for remote sessions.
 *
 * Every remote transport (network, Bluetooth, USB) builds one of these per accepted connection
 * and hands it to the core as the `hello` authorizer, so the security model cannot drift between
 * transports: reachability and link pairing never authorise a client by themselves. A client
 * presents a persistent credential issued earlier, asks for interactive authorisation, presents
 * the legacy server access token, or asks only to identify the server.
 *
 * The instance is created and used from one connection's thread; the interactive decision is
 * delivered asynchronously by [AuthorisationGate] and handed back to the core, which owns the
 * connection.
 */
class RemoteAuthenticator(
    private val trust: ClientTrustStore,
    private val accessToken: String,
    private val transport: TransportKind,
    private val transportIdentity: String?,
    private val clockNs: () -> Long,
    private val random: SecureRandom = SecureRandom(),
    private val log: (String) -> Unit = {},
    /** The server's own stable identity, reported in the pending event and used for binding. */
    private val serverId: String = "",
    private val serverName: String = "",
    /** The interactive approval service; null disables interactive authorisation. */
    private val gate: AuthorisationGate? = null,
    /** Privacy record of pending requests; optional. */
    private val ledger: AuthorisationLedger? = null,
    /**
     * SHA-256 (lowercase hex) of the certificate the client reached on the network transport, or
     * `tramp-server:<server_id>` on transports whose link already authenticates the peer.
     */
    private val channelBinding: String = if (serverId.isBlank()) "" else "tramp-server:$serverId",
    private val authorisationMs: Long = 120_000,
) {
    private var client: TrustedClient? = null
    private var issued: IssuedCredential? = null
    private var identificationOnly = false

    /** The client this session authenticated as, or null before a successful `hello`. */
    fun grantedClientId(): String? = client?.clientId

    /** The credential to report in the welcome, once, when this session enrolled a client. */
    fun issuedCredentialJson(): Json.Obj? = issued?.toJson()

    /** True when this session asked only to identify the server; the core closes it afterwards. */
    fun identifiesOnly(): Boolean = identificationOnly

    /**
     * The immediate denial for a `hello`, or null when it was allowed or deferred to the
     * operator. Transport adapters always use [authorize]; this helper keeps the synchronous
     * outcome available to tests and diagnostics without hiding the deferred case.
     */
    fun authorizeOrError(body: Json.Obj): WireError? = when (val result = authorize(body)) {
        is HelloAuthorization.Allowed -> null
        is HelloAuthorization.Deferred -> null
        is HelloAuthorization.Denied -> result.error
    }

    /** Validates the `hello` request's credentials, or defers to the operator. */
    fun authorize(body: Json.Obj): HelloAuthorization {
        val authValue = body.opt("auth")
        val legacy = body.opt("token")
        if (authValue != null && legacy != null) {
            return deny("MISSING_CREDENTIALS", "auth and token must not both be present")
        }
        if (authValue == null) {
            if (legacy == null) return deny("MISSING_CREDENTIALS", "hello must carry credentials")
            if (!matchesToken(legacy.asString("token"))) {
                log("rejected a client: bad access token")
                return deny("BAD_TOKEN", "the access token is not valid")
            }
            return grantTokenClient(
                body.optionalString("client_name") ?: "TRAMP client",
                enrol = false,
            ).let { error -> if (error == null) HelloAuthorization.Allowed else HelloAuthorization.Denied(error) }
        }
        val auth = authValue as? Json.Obj
            ?: return deny("MISSING_CREDENTIALS", "auth must be an object")
        val method = auth.requiredString("method")
        return when (method) {
            "token" -> {
                if (!matchesToken(auth.requiredString("token"))) {
                    log("rejected a client: bad access token")
                    return deny("BAD_TOKEN", "the access token is not valid")
                }
                val name = auth.optionalString("client_name")
                    ?: body.optionalString("client_name")
                    ?: "TRAMP client"
                val enrol = auth.optionalBool("enrol") ?: false
                val error = grantTokenClient(name, enrol)
                if (error == null) HelloAuthorization.Allowed else HelloAuthorization.Denied(error)
            }
            "client_key" -> {
                val error = authorizeCredential(
                    auth.requiredString("client_id"),
                    auth.requiredString("client_key"),
                )
                if (error == null) HelloAuthorization.Allowed else HelloAuthorization.Denied(error)
            }
            "identify" -> {
                identificationOnly = true
                HelloAuthorization.Allowed
            }
            "authorize" -> authorizeInteractively(body, auth)
            else -> deny("MISSING_CREDENTIALS", "unknown authentication method '$method'")
        }
    }

    /**
     * Starts an interactive approval. The client's challenge and the transport's channel binding
     * determine the verification code, so the same code can only be produced by the genuine
     * server certificate the client actually reached.
     */
    private fun authorizeInteractively(body: Json.Obj, auth: Json.Obj): HelloAuthorization {
        val service = gate
            ?: return deny(
                "INTERACTIVE_UNAVAILABLE",
                "this transport cannot request interactive authorisation",
            )
        val challenge = auth.optionalString("challenge")
            ?: return deny("MISSING_CREDENTIALS", "interactive authorisation requires a challenge")
        val challengeBytes = try {
            Base64.getDecoder().decode(challenge)
        } catch (e: IllegalArgumentException) {
            return deny("BAD_CHALLENGE", "the challenge is not valid base64")
        }
        if (challengeBytes.size != 32) {
            return deny("BAD_CHALLENGE", "the challenge must be 32 bytes")
        }
        val pendingId = "pending-" + randomHex(9)
        val clientName = (auth.optionalString("client_name")
            ?: body.optionalString("client_name")
            ?: "TRAMP client").take(96)
        val clientHost = auth.optionalString("client_host") ?: body.optionalString("client_host")
        val clientVersion = auth.optionalString("client_version")
            ?: body.optionalString("client_version")
        val binding = channelBinding
        val code = verificationCode(binding, challengeBytes, pendingId)
        val spec = AuthorisationRequestSpec(
            pendingId = pendingId,
            clientName = clientName,
            clientHost = clientHost,
            clientVersion = clientVersion,
            transport = transport,
            transportIdentity = transportIdentity,
            verificationCode = code,
            channelBinding = binding,
            serverId = serverId,
            serverName = serverName,
            expiresInMs = authorisationMs,
        )
        val transportFields = linkedMapOf<String, Json>(
            "kind" to Json.str(transport.wire),
            "secure" to Json.bool(true),
        )
        transportIdentity?.let { transportFields["identity"] = Json.str(it) }
        val event = Json.obj(
            "pending_id" to Json.str(pendingId),
            "expires_ns" to Json.str((authorisationMs * 1_000_000L).toString()),
            "server_id" to Json.str(serverId),
            "server_name" to Json.str(serverName),
            "verification_code" to Json.str(code),
            "channel_binding" to Json.str(binding),
            "transport" to Json.obj(transportFields),
        )
        val handle = java.util.concurrent.atomic.AtomicReference<AuthorisationHandle?>()
        val deferred = DeferredHelloAuthorization(
            pendingEvent = event,
            begin = { complete ->
                val created = service.request(spec) { decision ->
                    when (decision) {
                        AuthorisationDecision.Approved -> {
                            ledger?.record(spec, AuthorisationState.APPROVED, clockNs())
                            val error = enrol(clientName)
                            if (error == null) {
                                log("interactive authorisation approved for $clientName over ${transport.wire}")
                                complete(null)
                            } else {
                                complete(error)
                            }
                        }
                        AuthorisationDecision.Denied -> {
                            ledger?.record(spec, AuthorisationState.DENIED, clockNs())
                            log("interactive authorisation denied for $clientName")
                            complete(unauthorized("DENIED", "the operator denied this request"))
                        }
                        AuthorisationDecision.Expired -> {
                            ledger?.record(spec, AuthorisationState.EXPIRED, clockNs())
                            complete(
                                unauthorized(
                                    "APPROVAL_EXPIRED",
                                    "the authorisation request expired before it was answered",
                                ),
                            )
                        }
                        AuthorisationDecision.Cancelled -> {
                            ledger?.record(spec, AuthorisationState.CANCELLED, clockNs())
                            complete(
                                unauthorized(
                                    "APPROVAL_CANCELLED",
                                    "the authorisation request was cancelled",
                                ),
                            )
                        }
                    }
                }
                handle.set(created)
            },
            cancel = {
                ledger?.record(spec, AuthorisationState.CANCELLED, clockNs())
                handle.get()?.cancel()
            },
            expire = {
                ledger?.record(spec, AuthorisationState.EXPIRED, clockNs())
                handle.get()?.cancel()
            },
        )
        ledger?.record(spec, AuthorisationState.PENDING, clockNs())
        return HelloAuthorization.Deferred(deferred)
    }

    private fun authorizeCredential(clientId: String, presented: String): WireError? {
        val stored = trust.find(clientId)
        if (stored == null) {
            log("rejected a client: unknown client id")
            return unauthorized("UNKNOWN_CLIENT", "the client credential is not recognised")
        }
        if (!constantTimeEquals(stored.keyHash, sha256Base64(presented))) {
            log("rejected a client: bad client key")
            return unauthorized("BAD_CLIENT_KEY", "the client credential is not valid")
        }
        val updated = stored.copy(
            lastSeenNs = clockNs(),
            transports = (stored.transports + transport.wire).distinct(),
            identities = (stored.identities + listOfNotNull(transportIdentity)).distinct(),
        )
        trust.put(updated)
        client = updated
        return null
    }

    /**
     * Mints and stores a persistent credential for an authorised client. Used both by the legacy
     * token path and by an approved interactive request; the key is returned to the client once
     * and never stored in clear text.
     */
    private fun enrol(nameValue: String): WireError? {
        val now = clockNs()
        val authorizedName = if (nameValue.isBlank()) "TRAMP client" else nameValue
        val clientId = "client-" + randomHex(8)
        val key = randomBase64(32)
        val created = TrustedClient(
            clientId = clientId,
            name = authorizedName,
            keyHash = sha256Base64(key),
            createdNs = now,
            lastSeenNs = now,
            transports = listOf(transport.wire),
            identities = listOfNotNull(transportIdentity),
        )
        trust.put(created)
        client = created
        issued = IssuedCredential(clientId, key)
        log("enrolled client $clientId over ${transport.wire}")
        return null
    }

    private fun grantTokenClient(nameValue: String, enrol: Boolean): WireError? {
        val now = clockNs()
        val authorizedName = if (nameValue.isEmpty()) "TRAMP client" else nameValue
        val existing = client
        if (enrol) {
            return enrol(authorizedName)
        }
        // A token session that does not enrol is still a distinct, named client for diagnostics,
        // but holds no persistent credential.
        val ephemeral = TrustedClient(
            clientId = existing?.clientId ?: "token-" + randomHex(6),
            name = authorizedName,
            keyHash = "",
            createdNs = now,
            lastSeenNs = now,
            transports = listOf(transport.wire),
            identities = listOfNotNull(transportIdentity),
        )
        client = ephemeral
        return null
    }

    private fun matchesToken(presented: String): Boolean =
        constantTimeEquals(accessToken, presented)

    private fun unauthorized(reason: String, message: String): WireError =
        WireError(ErrorCode.UNAUTHORIZED, message, mapOf("reason" to Json.str(reason)))

    private fun deny(reason: String, message: String): HelloAuthorization =
        HelloAuthorization.Denied(unauthorized(reason, message))

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return data.joinToString("") { "%02x".format(it) }
    }

    private fun randomBase64(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return Base64.getEncoder().encodeToString(data)
    }

    companion object {
        fun sha256Base64(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return Base64.getEncoder().encodeToString(digest)
        }

        fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        /**
         * The six-digit code shown on both ends. It is a cryptographic commitment to the channel
         * binding (the certificate the client reached), the client's fresh challenge and the
         * pending id, so an interposed certificate produces a different code on the phone.
         */
        fun verificationCode(binding: String, challenge: ByteArray, pendingId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(binding.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(challenge)
            digest.update(0.toByte())
            digest.update(pendingId.toByteArray(Charsets.UTF_8))
            val bytes = digest.digest()
            val value = ((bytes[0].toInt() and 0xFF).toLong() shl 24) or
                ((bytes[1].toInt() and 0xFF).toLong() shl 16) or
                ((bytes[2].toInt() and 0xFF).toLong() shl 8) or
                (bytes[3].toInt() and 0xFF).toLong()
            return (value % 1_000_000L).toString().padStart(6, '0')
        }
    }
}
