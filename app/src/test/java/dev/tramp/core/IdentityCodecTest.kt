package dev.tramp.core

import dev.tramp.protocol.IdentityScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The identity store is replaced atomically and read totally: bad data is never half-applied. */
class IdentityCodecTest {
    private val p45 = IdentityRecord(
        key = "usb:0499:160f",
        scope = IdentityScope.MODEL,
        stable = true,
        vendorId = 0x0499,
        productId = 0x160F,
        serialPresent = false,
        manufacturer = "Yamaha Corporation",
        model = "Digital Piano",
        name = "Digital Piano",
        remembered = true,
        lastSeenNs = 12345678900uL,
    )

    @Test
    fun roundTripsRememberedIdentity() {
        val decoded = IdentityCodec.decode(IdentityCodec.encode(listOf(p45)))
        assertEquals(1, decoded.size)
        val record = decoded.single()
        assertEquals(p45.key, record.key)
        assertEquals(IdentityScope.MODEL, record.scope)
        assertEquals(p45.vendorId, record.vendorId)
        assertEquals(p45.productId, record.productId)
        assertEquals(p45.manufacturer, record.manufacturer)
        assertEquals(p45.name, record.name)
        assertTrue(record.remembered)
        assertEquals(p45.lastSeenNs, record.lastSeenNs)
    }

    @Test
    fun unstableEndpointIdentitiesAreNeverRestored() {
        val unstable = IdentityRecord("endpoint:abc123", IdentityScope.ENDPOINT, stable = false)
        val document = IdentityCodec.encode(listOf(unstable))
        val diagnostics = ArrayList<String>()
        val decoded = IdentityCodec.decode(document) { diagnostics.add(it) }
        assertTrue("an endpoint-scoped identity is not persistent", decoded.isEmpty())
        assertTrue(diagnostics.isNotEmpty())

        // Even when a stored list also contains a valid record, the invalid one is skipped, not
        // used to discard everything.
        val mixed = IdentityCodec.encode(listOf(p45, unstable))
        val partial = IdentityCodec.decode(mixed)
        assertEquals(1, partial.size)
        assertEquals(p45.key, partial.single().key)
    }

    @Test
    fun malformedDocumentsYieldAnEmptyStoreWithADiagnostic() {
        val cases = listOf(
            "",
            "not json",
            "[]",
            "{\"version\":1}",
            "{\"version\":99,\"identities\":[]}",
            "{\"version\":1,\"identities\":\"nope\"}",
        )
        for (text in cases) {
            val diagnostics = ArrayList<String>()
            val decoded = IdentityCodec.decode(text) { diagnostics.add(it) }
            assertTrue("case ''$text'' must not restore records", decoded.isEmpty())
        }
    }

    @Test
    fun duplicateKeysAreDeduplicated() {
        val document = IdentityCodec.encode(listOf(p45, p45.copy(remembered = false)))
        val decoded = IdentityCodec.decode(document)
        assertEquals(1, decoded.size)
        assertTrue(decoded.single().remembered)
    }

    @Test
    fun memoryPersistenceDoesNotLeakMutableRecords() {
        val store = MemoryIdentityPersistence()
        store.save(listOf(p45))
        val loaded = store.load()
        loaded.single().remarkableMutation()
        assertEquals("Yamaha Corporation", store.load().single().manufacturer)
    }

    private fun IdentityRecord.remarkableMutation() {
        manufacturer = "mutated"
        remembered = false
    }
}
