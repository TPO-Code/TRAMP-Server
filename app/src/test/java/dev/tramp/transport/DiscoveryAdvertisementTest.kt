package dev.tramp.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The DNS-SD record is part of the public contract; these checks need no Android runtime. */
class DiscoveryAdvertisementTest {
    private val fingerprint = "a".repeat(64)

    @Test
    fun recordCarriesIdentityNameVersionsAndFingerprint() {
        val record = TrampDiscovery.build(
            serverId = "server-abc123",
            serverName = "Studio phone",
            port = 43127,
            wireVersions = listOf(1 to 0),
            fingerprintSha256 = fingerprint.uppercase(),
        )
        assertEquals("_tramp._tcp.", TrampDiscovery.SERVICE_TYPE)
        assertEquals(43127, record.port)
        assertEquals("Studio phone", record.serviceName)
        assertEquals("server-abc123", record.attributes["sid"])
        assertEquals("Studio phone", record.attributes["name"])
        assertEquals("1.0", record.attributes["ver"])
        assertEquals("tramp", record.attributes["proto"])
        assertEquals(fingerprint, record.attributes["fp"])
    }

    @Test
    fun recordCannotContainCredentialsOrArbitraryFields() {
        val record = TrampDiscovery.build(
            serverId = "server-abc123",
            serverName = "Phone",
            port = 1,
            wireVersions = listOf(1 to 0),
            fingerprintSha256 = null,
        )
        assertEquals(setOf("sid", "name", "ver", "proto"), record.attributes.keys)
        for (value in record.attributes.values) {
            assertFalse(value.contains("token", ignoreCase = true))
            assertFalse(value.contains("client_key", ignoreCase = true))
        }
    }

    @Test
    fun invalidFingerprintIsOmittedRatherThanAdvertised() {
        val record = TrampDiscovery.build(
            serverId = "server-abc123",
            serverName = "Phone",
            port = 43127,
            wireVersions = listOf(1 to 0),
            fingerprintSha256 = "not-a-fingerprint",
        )
        assertFalse(record.attributes.containsKey("fp"))
    }

    @Test
    fun versionsAreOrderedHighestFirstAndDeduplicated() {
        val record = TrampDiscovery.build(
            serverId = "server-abc123",
            serverName = "Phone",
            port = 43127,
            wireVersions = listOf(1 to 0, 1 to 1, 1 to 0),
            fingerprintSha256 = null,
        )
        assertEquals("1.1,1.0", record.attributes["ver"])
    }

    @Test
    fun instanceNameAvoidsDotsAndIsByteLimited() {
        val dotted = TrampDiscovery.instanceName("Phone. Living room")
        assertFalse(dotted.contains('.'))
        val long = TrampDiscovery.instanceName("A".repeat(200))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= 63)
        val unicode = TrampDiscovery.instanceName("📱".repeat(40))
        assertTrue(unicode.toByteArray(Charsets.UTF_8).size <= 63)
        assertTrue(unicode.isNotEmpty())
    }

    @Test
    fun blankNameFallsBackToAStableLabel() {
        val record = TrampDiscovery.build(
            serverId = "server-abc123",
            serverName = "   ",
            port = 43127,
            wireVersions = emptyList(),
            fingerprintSha256 = null,
        )
        assertEquals("TRAMP server", record.attributes["name"])
        assertEquals("TRAMP server", record.serviceName)
        assertEquals("1.0", record.attributes["ver"])
    }
}
