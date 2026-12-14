package dev.tramp.core

import dev.tramp.protocol.IdentityScope
import dev.tramp.protocol.Json
import dev.tramp.protocol.U64
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
import dev.tramp.protocol.encode
import dev.tramp.protocol.optionalBool
import dev.tramp.protocol.optionalLong
import dev.tramp.protocol.optionalString
import dev.tramp.protocol.requiredString

/**
 * One remembered or observed hardware identity.
 *
 * This is descriptive metadata and an explicit "remembered" flag. It is never availability, a
 * handle, a lease, a stream or native ownership; see protocol revision 0.6.0 §4.1 and §14.3.
 * [lastSeenLeaseNs] is the suspend-aware lease clock used only for retention ordering, and
 * [lastSeenNs] is the MIDI-clock observation time reported to clients.
 */
data class IdentityRecord(
    val key: String,
    val scope: IdentityScope,
    val stable: Boolean,
    val vendorId: Int? = null,
    val productId: Int? = null,
    val serialPresent: Boolean = false,
    var manufacturer: String? = null,
    var model: String? = null,
    var name: String? = null,
    var remembered: Boolean = false,
    var lastSeenLeaseNs: Long = 0L,
    var lastSeenNs: ULong? = null,
) {
    /** Identity records are immutable in their hardware descriptors once created. */
    fun sameHardware(other: IdentityRecord): Boolean =
        scope == other.scope &&
            stable == other.stable &&
            vendorId == other.vendorId &&
            productId == other.productId &&
            serialPresent == other.serialPresent
}

/**
 * Persistence for identity records.
 *
 * A server persists only this list. Availability, handles, streams, leases and pending writes are
 * runtime state and are never written or restored.
 */
interface IdentityPersistence {
    /** Returns the stored records, or an empty list when the store is absent or unusable. */
    fun load(): List<IdentityRecord>

    /** Replaces the stored records atomically. */
    fun save(records: List<IdentityRecord>)
}

/** Non-persistent store used by tests and by a runtime without a writable directory. */
class MemoryIdentityPersistence(initial: List<IdentityRecord> = emptyList()) : IdentityPersistence {
    private var records: List<IdentityRecord> = initial

    @Synchronized
    override fun load(): List<IdentityRecord> = records.map { it.copy() }

    @Synchronized
    override fun save(records: List<IdentityRecord>) {
        this.records = records.map { it.copy() }
    }
}

/**
 * Versioned JSON encoding of the identity store.
 *
 * Decoding is total: a malformed, truncated or future-version document yields an empty list and a
 * diagnostic rather than a partially applied registry. Unknown record fields are ignored so a
 * newer server's file can still be read by an older one at the same major version.
 */
object IdentityCodec {
    const val VERSION: Int = 1

    fun encode(records: List<IdentityRecord>): String {
        val items = records.map { record ->
            val fields = linkedMapOf<String, Json>(
                "key" to Json.str(record.key),
                "scope" to Json.str(record.scope.wire),
                "stable" to Json.bool(record.stable),
            )
            record.vendorId?.let { fields["vendor_id"] = Json.num(it.toLong()) }
            record.productId?.let { fields["product_id"] = Json.num(it.toLong()) }
            if (record.serialPresent) fields["serial_present"] = Json.bool(true)
            record.manufacturer?.let { fields["manufacturer"] = Json.str(it) }
            record.model?.let { fields["model"] = Json.str(it) }
            record.name?.let { fields["name"] = Json.str(it) }
            fields["remembered"] = Json.bool(record.remembered)
            record.lastSeenNs?.let { fields["last_seen_ns"] = Json.str(U64.format(it)) }
            Json.obj(fields)
        }
        return Json.obj(
            "version" to Json.num(VERSION.toLong()),
            "identities" to Json.arr(items),
        ).encode()
    }

    fun decode(text: String, diagnostic: (String) -> Unit = {}): List<IdentityRecord> {
        val document = try {
            Json.parse(text)
        } catch (e: Exception) {
            diagnostic("identity store is not valid JSON: ${e.message}")
            return emptyList()
        }
        if (document !is Json.Obj) {
            diagnostic("identity store is not a JSON object")
            return emptyList()
        }
        val version = document.optionalLong("version")?.toInt() ?: return emptyList()
        if (version != VERSION) {
            diagnostic("identity store version $version is not supported; ignoring it")
            return emptyList()
        }
        val entries = document.fields["identities"]
        if (entries == null || entries is Json.Null) return emptyList()
        val array = try {
            entries.asArray("identities")
        } catch (e: Exception) {
            diagnostic("identity store has no usable identity list")
            return emptyList()
        }
        val records = ArrayList<IdentityRecord>(array.size)
        for (item in array) {
            val record = try {
                decodeRecord(item.asObj("identity"))
            } catch (e: Exception) {
                diagnostic("ignoring an unreadable identity record: ${e.message}")
                continue
            }
            if (record.key.isBlank()) {
                diagnostic("ignoring an identity record without a key")
                continue
            }
            if (records.any { it.key == record.key }) {
                diagnostic("ignoring a duplicate identity record '${record.key}'")
                continue
            }
            records.add(record)
        }
        return records
    }

    private fun decodeRecord(obj: Json.Obj): IdentityRecord {
        val scope = IdentityScope.fromWire(obj.optionalString("scope"))
            ?: throw IllegalArgumentException("invalid identity scope")
        val key = obj.requiredString("key")
        // An endpoint-scoped key is connection-only by contract and must never be restored.
        if (scope == IdentityScope.ENDPOINT) throw IllegalArgumentException("endpoint identity is not persistent")
        return IdentityRecord(
            key = key,
            scope = scope,
            stable = obj.optionalBool("stable") ?: true,
            vendorId = obj.optionalLong("vendor_id")?.toInt(),
            productId = obj.optionalLong("product_id")?.toInt(),
            serialPresent = obj.optionalBool("serial_present") ?: false,
            manufacturer = obj.optionalString("manufacturer"),
            model = obj.optionalString("model"),
            name = obj.optionalString("name"),
            remembered = obj.optionalBool("remembered") ?: false,
            lastSeenLeaseNs = 0L,
            lastSeenNs = obj.optionalString("last_seen_ns")?.let { U64.parse(it) },
        )
    }
}
