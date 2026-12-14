package dev.tramp.protocol

/**
 * What a persistent identity key is derived from (specification revision 0.6.0, §4.1).
 *
 * The scope says how much the key proves. [MODEL] is stable across reconnections but does not
 * identify one physical unit; [SERIAL] does. [ENDPOINT] means no reliable hardware identity was
 * available and the key must never be persisted.
 */
enum class IdentityScope(val wire: String) {
    SERIAL("serial"),
    MODEL("model"),
    BLUETOOTH("bluetooth"),
    VIRTUAL("virtual"),
    ENDPOINT("endpoint");

    companion object {
        fun fromWire(value: String?): IdentityScope? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * The persistent hardware identity of one endpoint.
 *
 * [key] is opaque: applications save it, never parse it. It contains no Android MIDI id, USB bus
 * address or raw hardware serial. See §4.1 for the canonical key forms.
 */
data class DeviceIdentity(
    val key: String,
    val scope: IdentityScope,
    val stable: Boolean,
    val vendorId: Int? = null,
    val productId: Int? = null,
    val serialPresent: Boolean = false,
    val manufacturer: String? = null,
    val model: String? = null,
    val collision: Boolean = false,
) {
    fun toJson(): Json.Obj {
        val fields = linkedMapOf<String, Json>(
            "key" to Json.str(key),
            "scope" to Json.str(scope.wire),
            "stable" to Json.bool(stable),
        )
        vendorId?.let { fields["vendor_id"] = Json.num(it.toLong()) }
        productId?.let { fields["product_id"] = Json.num(it.toLong()) }
        if (serialPresent) fields["serial_present"] = Json.bool(true)
        manufacturer?.let { fields["manufacturer"] = Json.str(it) }
        model?.let { fields["model"] = Json.str(it) }
        if (collision) fields["collision"] = Json.bool(true)
        return Json.obj(fields)
    }

    companion object {
        fun fromJson(obj: Json.Obj): DeviceIdentity {
            val scope = IdentityScope.fromWire(obj.optionalString("scope"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid identity scope")
            return DeviceIdentity(
                key = obj.requiredString("key"),
                scope = scope,
                stable = obj.optionalBool("stable") ?: (scope != IdentityScope.ENDPOINT),
                vendorId = obj.optionalLong("vendor_id")?.toInt(),
                productId = obj.optionalLong("product_id")?.toInt(),
                serialPresent = obj.optionalBool("serial_present") ?: false,
                manufacturer = obj.optionalString("manufacturer"),
                model = obj.optionalString("model"),
                collision = obj.optionalBool("collision") ?: false,
            )
        }
    }
}

/** The result state of an identity-scoped resolution. */
enum class ResolutionState(val wire: String) {
    RESOLVED("resolved"),
    AMBIGUOUS("ambiguous"),
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWire(value: String?): ResolutionState? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * A remembered or observed hardware identity, independent of any current endpoint.
 *
 * [endpointIds] lists only currently available endpoints, so [availableEndpoints] is zero for a
 * remembered device that is not connected. A record never implies a handle, lease or stream.
 */
data class IdentityInfo(
    val key: String,
    val scope: IdentityScope,
    val stable: Boolean,
    val remembered: Boolean,
    val name: String?,
    val manufacturer: String?,
    val model: String?,
    val vendorId: Int?,
    val productId: Int?,
    val serialPresent: Boolean,
    val collision: Boolean,
    val lastSeenNs: ULong?,
    val endpointIds: List<String>,
) {
    val availableEndpoints: Int get() = endpointIds.size

    fun toJson(): Json.Obj {
        val fields = linkedMapOf<String, Json>(
            "key" to Json.str(key),
            "scope" to Json.str(scope.wire),
            "stable" to Json.bool(stable),
            "remembered" to Json.bool(remembered),
            "name" to (name?.let { Json.str(it) } ?: Json.Null),
        )
        manufacturer?.let { fields["manufacturer"] = Json.str(it) }
        model?.let { fields["model"] = Json.str(it) }
        vendorId?.let { fields["vendor_id"] = Json.num(it.toLong()) }
        productId?.let { fields["product_id"] = Json.num(it.toLong()) }
        if (serialPresent) fields["serial_present"] = Json.bool(true)
        if (collision) fields["collision"] = Json.bool(true)
        fields["last_seen_ns"] = lastSeenNs?.let { Json.str(U64.format(it)) } ?: Json.Null
        fields["endpoint_ids"] = Json.arr(endpointIds.map { Json.str(it) })
        fields["available_endpoints"] = Json.num(availableEndpoints.toLong())
        return Json.obj(fields)
    }

    companion object {
        fun fromJson(obj: Json.Obj): IdentityInfo {
            val scope = IdentityScope.fromWire(obj.optionalString("scope"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid identity scope")
            val endpoints = obj.fields["endpoint_ids"]
            val endpointIds = when (endpoints) {
                null, is Json.Null -> emptyList()
                else -> endpoints.asArray("endpoint_ids").map { it.asString("endpoint_id") }
            }
            return IdentityInfo(
                key = obj.requiredString("key"),
                scope = scope,
                stable = obj.optionalBool("stable") ?: (scope != IdentityScope.ENDPOINT),
                remembered = obj.optionalBool("remembered") ?: false,
                name = obj.optionalString("name"),
                manufacturer = obj.optionalString("manufacturer"),
                model = obj.optionalString("model"),
                vendorId = obj.optionalLong("vendor_id")?.toInt(),
                productId = obj.optionalLong("product_id")?.toInt(),
                serialPresent = obj.optionalBool("serial_present") ?: false,
                collision = obj.optionalBool("collision") ?: false,
                lastSeenNs = obj.optionalString("last_seen_ns")?.let { U64.parse(it) },
                endpointIds = endpointIds,
            )
        }
    }
}

/** One native port of an endpoint, with device-relative direction. */
data class PortInfo(
    val id: String,
    val direction: PortDirection,
    val number: Int?,
    val name: String?,
    val availability: Availability,
    val occupancy: PortOccupancy,
    val trampLeases: Int,
) {
    fun toJson(): Json.Obj = Json.obj(
        "id" to Json.str(id),
        "direction" to Json.str(direction.wire),
        "number" to (number?.let { Json.num(it.toLong()) } ?: Json.Null),
        "name" to (name?.let { Json.str(it) } ?: Json.Null),
        "availability" to Json.str(availability.wire),
        "occupancy" to Json.str(occupancy.wire),
        "tramp_leases" to Json.num(trampLeases.toLong()),
    )

    companion object {
        fun fromJson(obj: Json.Obj): PortInfo {
            val direction = PortDirection.fromWire(obj.requiredString("direction"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid port direction")
            val availability = Availability.fromWire(obj.requiredString("availability"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid port availability")
            val occupancy = PortOccupancy.fromWire(obj.requiredString("occupancy"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid port occupancy")
            return PortInfo(
                id = obj.requiredString("id"),
                direction = direction,
                number = obj.optionalLong("number")?.toInt(),
                name = obj.optionalString("name"),
                availability = availability,
                occupancy = occupancy,
                trampLeases = (obj.optionalLong("tramp_leases") ?: 0L).toInt(),
            )
        }
    }
}

/** Public endpoint description. Membership of the registry means "known". */
data class DeviceInfo(
    val id: String,
    val name: String?,
    val identityStability: IdentityStability,
    val availability: Availability,
    val nativeConnection: NativeConnection,
    val trampOpen: Boolean,
    val lastSeenNs: ULong?,
    val metadataState: MetadataState,
    val revision: ULong,
    val transport: String?,
    val format: Format,
    val defaultProtocol: MidiProtocol,
    val activeProtocol: MidiProtocol,
    val nativeProtocolCode: Int?,
    val simulated: Boolean,
    val ports: List<PortInfo>?,
    /** Persistent hardware identity; absent from a pre-0.6.0 server. */
    val identity: DeviceIdentity? = null,
) {
    fun toJson(): Json.Obj {
        val fields = linkedMapOf<String, Json>(
            "id" to Json.str(id),
            "name" to (name?.let { Json.str(it) } ?: Json.Null),
            "identity_stability" to Json.str(identityStability.wire),
            "availability" to Json.str(availability.wire),
            "native_connection" to Json.str(nativeConnection.wire),
            "tramp_open" to Json.bool(trampOpen),
            "last_seen_ns" to (lastSeenNs?.let { Json.str(U64.format(it)) } ?: Json.Null),
            "metadata_state" to Json.str(metadataState.wire),
            "revision" to Json.str(U64.format(revision)),
        )
        if (transport != null) fields["transport"] = Json.str(transport)
        fields["format"] = Json.str(format.wire)
        fields["default_protocol"] = Json.str(defaultProtocol.wire)
        fields["active_protocol"] = Json.str(activeProtocol.wire)
        fields["native_protocol_code"] = nativeProtocolCode?.let { Json.num(it.toLong()) } ?: Json.Null
        if (simulated) fields["simulated"] = Json.bool(true)
        fields["ports"] = ports?.let { list -> Json.arr(list.map { it.toJson() }) } ?: Json.Null
        identity?.let { fields["identity"] = it.toJson() }
        return Json.obj(fields)
    }

    fun port(portId: String): PortInfo? = ports?.firstOrNull { it.id == portId }

    companion object {
        fun fromJson(obj: Json.Obj): DeviceInfo {
            val identity = IdentityStability.fromWire(obj.requiredString("identity_stability"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid identity_stability")
            val availability = Availability.fromWire(obj.requiredString("availability"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid availability")
            val nativeConnection = NativeConnection.fromWire(obj.requiredString("native_connection"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid native_connection")
            val metadataState = MetadataState.fromWire(obj.requiredString("metadata_state"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid metadata_state")
            val format = Format.fromWire(obj.requiredString("format"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid format")
            val defaultProtocol = MidiProtocol.fromWire(obj.requiredString("default_protocol"))
            val activeProtocol = MidiProtocol.fromWire(obj.requiredString("active_protocol"))
            val revisionText = obj.requiredString("revision")
            val revision = U64.parse(revisionText)
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "revision is not a canonical uint64 string")
            val lastSeenJson = obj.fields["last_seen_ns"]
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "missing field 'last_seen_ns'")
            val lastSeen = when (lastSeenJson) {
                is Json.Null -> null
                else -> {
                    val text = lastSeenJson.asString("last_seen_ns")
                    U64.parse(text)
                        ?: throw WireError(
                            ErrorCode.INVALID_REQUEST,
                            "last_seen_ns is not a canonical uint64 string",
                        )
                }
            }
            val portsJson = obj.fields["ports"]
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "missing field 'ports'")
            val ports = when (portsJson) {
                is Json.Null -> null
                else -> portsJson.asArray("ports").map { PortInfo.fromJson(it.asObj("port")) }
            }
            // The name field is required but may be null; an absent field is a malformed record.
            if (!obj.has("name")) throw WireError(ErrorCode.INVALID_REQUEST, "missing field 'name'")
            return DeviceInfo(
                id = obj.requiredString("id"),
                name = obj.optionalString("name"),
                identityStability = identity,
                availability = availability,
                nativeConnection = nativeConnection,
                trampOpen = obj.required("tramp_open").asBool("tramp_open"),
                lastSeenNs = lastSeen,
                metadataState = metadataState,
                revision = revision,
                transport = obj.optionalString("transport"),
                format = format,
                defaultProtocol = defaultProtocol,
                activeProtocol = activeProtocol,
                nativeProtocolCode = obj.optionalLong("native_protocol_code")?.toInt(),
                simulated = obj.optionalBool("simulated") ?: false,
                ports = ports,
                identity = obj.fields["identity"]?.asObj("identity")?.let { DeviceIdentity.fromJson(it) },
            )
        }
    }
}

/** A server-side access lease on one port of one logical handle. */
data class LeaseInfo(
    val leaseId: String,
    val handleId: String,
    val portId: String,
    val direction: PortDirection,
    val state: LeaseState,
    val remainingMs: Long,
) {
    fun toJson(): Json.Obj = Json.obj(
        "lease_id" to Json.str(leaseId),
        "handle_id" to Json.str(handleId),
        "port_id" to Json.str(portId),
        "direction" to Json.str(direction.wire),
        "state" to Json.str(state.wire),
        "remaining_ms" to Json.num(maxOf(0L, remainingMs)),
    )

    companion object {
        fun fromJson(obj: Json.Obj): LeaseInfo {
            val direction = PortDirection.fromWire(obj.requiredString("direction"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid lease direction")
            val state = LeaseState.fromWire(obj.requiredString("state"))
                ?: throw WireError(ErrorCode.INVALID_REQUEST, "invalid lease state")
            return LeaseInfo(
                leaseId = obj.requiredString("lease_id"),
                handleId = obj.requiredString("handle_id"),
                portId = obj.requiredString("port_id"),
                direction = direction,
                state = state,
                remainingMs = obj.optionalLong("remaining_ms") ?: 0L,
            )
        }
    }
}
