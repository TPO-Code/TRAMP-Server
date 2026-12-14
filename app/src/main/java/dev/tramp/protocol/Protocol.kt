package dev.tramp.protocol

/**
 * Bluetooth Classic service identity shared by the server and every client.
 *
 * The UUID is the SDP service class clients search for; the platform assigns the RFCOMM channel
 * and publishes it in the same service record, so no client ever needs a channel number.
 */
object BluetoothTransport {
    const val SERVICE_UUID: String = "6b1d2f8a-3c47-4d15-9a7e-2f0c5b8e4d31"
    const val SERVICE_NAME: String = "TRAMP"

    /** Android Open Accessory identification strings used by the USB binding. */
    const val ACCESSORY_MANUFACTURER: String = "TRAMP"
    const val ACCESSORY_MODEL: String = "TRAMP MIDI Proxy"
    const val ACCESSORY_VERSION: String = "1.0"
}

/** A protocol version pair ordered by major, then minor. */
data class Version(val major: Int, val minor: Int) : Comparable<Version> {
    override fun compareTo(other: Version): Int =
        compareValuesBy(this, other, { it.major }, { it.minor })

    override fun toString(): String = "$major.$minor"
}

/** Error codes of protocol specification revision 0.2.0. */
enum class ErrorCode(val wire: String) {
    INVALID_REQUEST("INVALID_REQUEST"),
    VERSION_MISMATCH("VERSION_MISMATCH"),
    UNAUTHORIZED("UNAUTHORIZED"),
    PERMISSION_DENIED("PERMISSION_DENIED"),
    UNKNOWN_DEVICE("UNKNOWN_DEVICE"),
    UNKNOWN_PORT("UNKNOWN_PORT"),
    DEVICE_UNAVAILABLE("DEVICE_UNAVAILABLE"),
    DEVICE_AMBIGUOUS("DEVICE_AMBIGUOUS"),
    DEVICE_BUSY("DEVICE_BUSY"),
    STALE_SESSION("STALE_SESSION"),
    LEASE_EXPIRED("LEASE_EXPIRED"),
    UNSUPPORTED_FORMAT("UNSUPPORTED_FORMAT"),
    UNSUPPORTED_OPERATION("UNSUPPORTED_OPERATION"),
    METADATA_UNKNOWN("METADATA_UNKNOWN"),
    MALFORMED_MIDI("MALFORMED_MIDI"),
    BUFFER_OVERFLOW("BUFFER_OVERFLOW"),
    RESOURCE_LIMIT("RESOURCE_LIMIT"),
    TIME_IN_PAST("TIME_IN_PAST"),
    SCHEDULE_RANGE("SCHEDULE_RANGE"),
    UNKNOWN_WRITE("UNKNOWN_WRITE"),
    TIMEOUT("TIMEOUT"),
    CANCELLED("CANCELLED"),
    NATIVE_FAILURE("NATIVE_FAILURE"),
    WRITE_UNCERTAIN("WRITE_UNCERTAIN"),
    DISCONNECTED("DISCONNECTED"),
    TRANSPORT_FAILURE("TRANSPORT_FAILURE"),
    SERVICE_UNAVAILABLE("SERVICE_UNAVAILABLE"),
    INTERNAL_ERROR("INTERNAL_ERROR");

    companion object {
        private val byWire = entries.associateBy { it.wire }
        fun fromWire(value: String): ErrorCode? = byWire[value]
    }
}

/** A structured protocol error carrying its wire code and diagnostic details. */
class WireError(
    val code: ErrorCode,
    override val message: String,
    val details: Map<String, Json> = emptyMap(),
) : Exception(message)

/**
 * Payload format of an endpoint. `UNKNOWN` is valid metadata but never a payload format: a
 * write or a read stream must resolve the endpoint's real format first.
 */
enum class Format(val wire: String) {
    MIDI1_BYTES("midi1_bytes"),
    UMP("ump"),
    UNKNOWN("unknown");

    val isPayloadFormat: Boolean get() = this != UNKNOWN

    companion object {
        fun fromWire(value: String?): Format? = entries.firstOrNull { it.wire == value }
    }
}

/** MIDI protocol generation as reported by the platform. `UNKNOWN` is a first-class value. */
enum class MidiProtocol(val wire: String) {
    MIDI1("midi1"),
    MIDI2("midi2"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String?): MidiProtocol =
            entries.firstOrNull { it.wire == value } ?: UNKNOWN
    }
}

/** Device identity stability: never inferred, always reported as observed. */
enum class IdentityStability(val wire: String) {
    PERSISTENT("persistent"),
    EPHEMERAL("ephemeral"),
    UNCERTAIN("uncertain");

    companion object {
        fun fromWire(value: String?): IdentityStability? =
            entries.firstOrNull { it.wire == value }
    }
}

enum class Availability(val wire: String) {
    AVAILABLE("available"),
    UNAVAILABLE("unavailable"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String?): Availability? = entries.firstOrNull { it.wire == value }
    }
}

enum class NativeConnection(val wire: String) {
    CONNECTED("connected"),
    DISCONNECTED("disconnected"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String?): NativeConnection? = entries.firstOrNull { it.wire == value }
    }
}

enum class MetadataState(val wire: String) {
    COMPLETE("complete"),
    PARTIAL("partial"),
    STALE("stale");

    companion object {
        fun fromWire(value: String?): MetadataState? = entries.firstOrNull { it.wire == value }
    }
}

enum class PortDirection(val wire: String) {
    /** The application writes to the instrument. */
    INPUT("input"),

    /** The application reads from the instrument. */
    OUTPUT("output");

    companion object {
        fun fromWire(value: String?): PortDirection? = entries.firstOrNull { it.wire == value }
    }
}

enum class PortOccupancy(val wire: String) {
    FREE("free"),
    TRAMP("tramp"),
    EXTERNAL("external"),
    SHARED("shared"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String?): PortOccupancy? = entries.firstOrNull { it.wire == value }
    }
}

enum class LeaseState(val wire: String) {
    ACTIVE("active"),
    EXPIRED("expired"),
    LOST("lost"),
    RELEASED("released");

    companion object {
        fun fromWire(value: String?): LeaseState? = entries.firstOrNull { it.wire == value }
    }
}

/** Resource limits advertised by a server. Defaults are normative for revision 0.2.0. */
data class Limits(
    val frameBytes: Int = 262144,
    val chunkBytes: Int = 65536,
    val writeBytes: Int = 4194304,
    val readQueueBytes: Int = 1048576,
    val readQueueRecords: Int = 4096,
    val maxHandles: Int = 128,
    val maxPendingRequests: Int = 64,
    val maxWritesPerConnection: Int = 16,
    val maxStagingBytes: Int = 8388608,
    val maxScheduleAheadMs: Long = 30000,
    val maxPendingAuthorisations: Int = 3,
    val maxKnownIdentities: Int = 128,
) {
    fun toJson(): Json.Obj = Json.obj(
        "frame_bytes" to Json.num(frameBytes.toLong()),
        "chunk_bytes" to Json.num(chunkBytes.toLong()),
        "write_bytes" to Json.num(writeBytes.toLong()),
        "read_queue_bytes" to Json.num(readQueueBytes.toLong()),
        "read_queue_records" to Json.num(readQueueRecords.toLong()),
        "max_handles" to Json.num(maxHandles.toLong()),
        "max_pending_requests" to Json.num(maxPendingRequests.toLong()),
        "max_writes_per_connection" to Json.num(maxWritesPerConnection.toLong()),
        "max_staging_bytes" to Json.num(maxStagingBytes.toLong()),
        "max_schedule_ahead_ms" to Json.num(maxScheduleAheadMs),
        "max_pending_authorisations" to Json.num(maxPendingAuthorisations.toLong()),
        "max_known_identities" to Json.num(maxKnownIdentities.toLong()),
    )
}

/** Timing policy advertised by a server. Defaults are normative for revision 0.2.0. */
data class Timers(
    val heartbeatMs: Long = 2000,
    val connectionIdleMs: Long = 10000,
    val readLeaseMs: Long = 10000,
    val writeIdleMs: Long = 3000,
    val acquireTimeoutMs: Long = 5000,
    val stagingIdleMs: Long = 5000,
    val stagingMaxMs: Long = 30000,
    val authorisationMs: Long = 120000,
    val authorisationReaskMs: Long = 5000,
    val authorisationCooldownMs: Long = 30000,
) {
    fun toJson(): Json.Obj = Json.obj(
        "heartbeat_ms" to Json.num(heartbeatMs),
        "connection_idle_ms" to Json.num(connectionIdleMs),
        "read_lease_ms" to Json.num(readLeaseMs),
        "write_idle_ms" to Json.num(writeIdleMs),
        "acquire_timeout_ms" to Json.num(acquireTimeoutMs),
        "staging_idle_ms" to Json.num(stagingIdleMs),
        "staging_max_ms" to Json.num(stagingMaxMs),
        "authorisation_ms" to Json.num(authorisationMs),
        "authorisation_reask_ms" to Json.num(authorisationReaskMs),
        "authorisation_cooldown_ms" to Json.num(authorisationCooldownMs),
    )
}

data class Capabilities(
    val scheduledWrite: Boolean = true,
    val snapshot: Boolean = false,
    val deviceWatch: Boolean = true,
    val simulatedBackend: Boolean = false,
    /** Remote transports that are listening now; advisory (see specification revision 0.5.0). */
    val transports: List<String> = listOf("network"),
) {
    fun toJson(): Json.Obj = Json.obj(
        "scheduled_write" to Json.bool(scheduledWrite),
        "snapshot" to Json.bool(snapshot),
        "device_watch" to Json.bool(deviceWatch),
        "simulated_backend" to Json.bool(simulatedBackend),
        "transports" to Json.arr(transports.map { Json.str(it) }),
    )
}

object Protocol {
    const val SPEC_REVISION: String = "0.6.0"
    val WIRE_VERSION: Version = Version(1, 0)
    val SUPPORTED_VERSIONS: Set<Version> = setOf(WIRE_VERSION)

    /** Default TCP port for the Wi-Fi/LAN binding. */
    const val DEFAULT_TCP_PORT: Int = 43127

    /** AIDL interface name of the local Android binding. */
    const val IPC_INTERFACE: String = "dev.tramp.server.ITrampService"

    /**
     * Selects the greatest server version the client can speak.
     *
     * Minor versions are additive, so a client offering `(major, minor)` can speak every
     * `(major, m)` with `m <= minor`. Consequently a server version is selectable when the
     * client offers the same major with an equal or greater minor. The greatest selectable
     * server version wins, ordered by major then minor.
     */
    fun selectVersion(client: Collection<Version>, server: Collection<Version> = SUPPORTED_VERSIONS): Version? {
        val clientMaxMinor = client.groupBy { it.major }.mapValues { entry -> entry.value.maxOf { it.minor } }
        var best: Version? = null
        for (version in server) {
            val minor = clientMaxMinor[version.major] ?: continue
            if (minor < version.minor) continue
            if (best == null || version > best!!) best = version
        }
        return best
    }

    fun versionJson(version: Version): Json.Obj =
        Json.obj("major" to Json.num(version.major.toLong()), "minor" to Json.num(version.minor.toLong()))
}

/** Unsigned decimal string handling (nanoseconds, revisions, sequence numbers). */
object U64 {
    /** Parses a canonical unsigned 64-bit decimal string, or returns null. */
    fun parse(text: String): ULong? {
        if (text.isEmpty() || text.length > 20) return null
        if (text.any { it !in '0'..'9' }) return null
        if (text.length > 1 && text[0] == '0') return null
        var value = 0uL
        for (c in text) {
            val digit = (c - '0').toULong()
            if (value > (ULong.MAX_VALUE - digit) / 10uL) return null
            value = value * 10uL + digit
        }
        return value
    }

    fun format(value: ULong): String = value.toString()

    /** Parses a canonical string that must also fit the server's signed 64-bit clock. */
    fun parseSigned(text: String): Long? = parse(text)?.toLong()
}

/** Canonical padded Base64 with strict validation. */
object Base64Codec {
    fun decode(text: String): ByteArray {
        if (text.length % 4 != 0) throw invalid()
        for (c in text) {
            val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '+' || c == '/' || c == '='
            if (!ok) throw invalid()
        }
        val decoded = try {
            java.util.Base64.getDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            throw invalid()
        }
        // Reject non-canonical trailing bits, which the JDK decoder tolerates.
        if (java.util.Base64.getEncoder().encodeToString(decoded) != text) throw invalid()
        return decoded
    }

    fun encode(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

    private fun invalid() = JsonError("INVALID_BASE64", "invalid Base64 payload")
}
