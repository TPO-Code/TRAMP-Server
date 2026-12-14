package dev.tramp.backend

import dev.tramp.protocol.DeviceIdentity
import dev.tramp.protocol.IdentityScope
import dev.tramp.protocol.Json
import dev.tramp.protocol.asBool
import dev.tramp.protocol.asLong
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Deterministic tests for persistent USB/Bluetooth identity derivation.
 *
 * The Yamaha P-45 values are the physically confirmed descriptors from the milestone brief: USB
 * vendor `0x0499`, product `0x160F`, no serial number.
 */
class HardwareIdentityTest {
    private val p45Vendor = 0x0499
    private val p45Product = 0x160F

    @Test
    fun p45WithoutSerialHasModelIdentity() {
        val identity = HardwareIdentity.usb(p45Vendor, p45Product, null, "Yamaha Corporation", "Digital Piano")
        assertEquals("usb:0499:160f", identity.key)
        assertEquals(IdentityScope.MODEL, identity.scope)
        assertTrue(identity.stable)
        assertEquals(p45Vendor, identity.vendorId)
        assertEquals(p45Product, identity.productId)
        assertFalse(identity.serialPresent)
    }

    @Test
    fun serialIdentityIsDeterministicAndOpaque() {
        val first = HardwareIdentity.usb(p45Vendor, p45Product, "P45-0001", "Yamaha Corporation", "Digital Piano")
        val second = HardwareIdentity.usb(p45Vendor, p45Product, "P45-0001", "Yamaha Corporation", "Digital Piano")
        assertEquals(first.key, second.key)
        assertEquals(IdentityScope.SERIAL, first.scope)
        assertTrue(first.serialPresent)
        assertTrue(first.key.startsWith("usb:0499:160f:"))
        assertFalse("the raw serial must not be exposed", first.key.contains("P45-0001"))
        assertEquals(HardwareIdentity.serialToken("P45-0001"), first.key.substringAfterLast(':'))
    }

    @Test
    fun placeholderSerialsAreTreatedAsAbsent() {
        for (placeholder in listOf("", "   ", "0000000000", "unknown", "NULL", "none")) {
            val identity = HardwareIdentity.usb(p45Vendor, p45Product, placeholder, "Yamaha", "Digital Piano")
            assertEquals("placeholder '$placeholder' must not be identity", "usb:0499:160f", identity.key)
            assertEquals(IdentityScope.MODEL, identity.scope)
            assertFalse(identity.serialPresent)
        }
    }

    @Test
    fun twoSeriallessUnitsShareTheModelIdentity() {
        val first = HardwareIdentity.usb(p45Vendor, p45Product, null, "Yamaha Corporation", "Digital Piano")
        val second = HardwareIdentity.usb(p45Vendor, p45Product, null, "Yamaha Corporation", "Digital Piano")
        assertEquals(
            "replacing one identical instrument must not change the identity",
            first.key,
            second.key,
        )
        assertNotEquals(
            "different models stay distinct",
            HardwareIdentity.usb(p45Vendor, 0x160E, null, "Yamaha", "Other").key,
            first.key,
        )
    }

    @Test
    fun missingVendorProductFallsBackToModelDescriptor() {
        val identity = HardwareIdentity.usb(null, null, null, "Yamaha Corporation", "Digital Piano")
        assertTrue(identity.key.startsWith("usb:m:"))
        assertEquals(IdentityScope.MODEL, identity.scope)
        assertTrue(identity.stable)

        val unknown = HardwareIdentity.usb(null, null, null, null, null)
        assertEquals(IdentityScope.ENDPOINT, unknown.scope)
        assertFalse(unknown.stable)
    }

    @Test
    fun bluetoothIdentityUsesTheLinkAddressNotATransientMidiId() {
        val bonded = HardwareIdentity.bluetooth("AA:BB:CC:DD:EE:FF", bonded = true, name = "WIDI Uhost")
        assertEquals("bt:aa:bb:cc:dd:ee:ff", bonded.key)
        assertEquals(IdentityScope.BLUETOOTH, bonded.scope)
        assertTrue(bonded.stable)
        assertFalse(bonded.key.contains("#"))

        val unbonded = HardwareIdentity.bluetooth("AA:BB:CC:DD:EE:FF", bonded = false, name = "WIDI")
        assertEquals(bonded.key, unbonded.key)
        assertFalse("a non-bonded address may rotate", unbonded.stable)

        val unknown = HardwareIdentity.bluetooth(null, bonded = false, name = "WIDI")
        assertEquals(IdentityScope.ENDPOINT, unknown.scope)
        assertFalse(unknown.stable)
    }

    @Test
    fun endpointIdentityIsNeverPersistent() {
        val identity = HardwareIdentity.endpoint("android-midi-17")
        assertEquals(IdentityScope.ENDPOINT, identity.scope)
        assertFalse(identity.stable)
    }

    @Test
    fun identityFixtureParsesAndRoundTrips() {
        val root = Json.parse(File(fixtureDir(), "identity.json").readText()) as Json.Obj
        assertEquals("0.6.0", root.requiredString("spec_revision"))
        for (case in root.requiredArray("identities").map { it.asObj("case") }) {
            val name = case.requiredString("name")
            val identity = DeviceIdentity.fromJson(case.required("identity").asObj("identity"))
            val expect = case.required("expect").asObj("expect")
            assertEquals(name, expect.requiredString("key"), identity.key)
            assertEquals(name, expect.requiredString("scope"), identity.scope.wire)
            assertEquals(name, expect.required("stable").asBool("stable"), identity.stable)
            assertEquals(
                name,
                expect.required("serial_present").asBool("serial_present"),
                identity.serialPresent,
            )
            assertEquals(name, expect.required("collision").asBool("collision"), identity.collision)
            expect.fields["vendor_id"]?.let {
                assertEquals(name, it.asLong("vendor_id").toInt(), identity.vendorId)
            }
            expect.fields["product_id"]?.let {
                assertEquals(name, it.asLong("product_id").toInt(), identity.productId)
            }
            // A client must be able to re-encode what it parsed without losing identity evidence.
            assertEquals(name, identity, DeviceIdentity.fromJson(identity.toJson()))
            // No persistent key may contain a transient native MIDI id.
            if (identity.scope != IdentityScope.ENDPOINT) {
                assertNull(name, Regex("#\\d+").find(identity.key))
            }
        }
    }

    private fun fixtureDir(): File {
        val configured = System.getProperty("tramp.conformanceDir")
        val root = if (configured != null) File(configured) else File("conformance")
        assertNotNull(root)
        assertTrue("conformance fixtures are missing at $root", File(root, "fixtures").isDirectory)
        return File(root, "fixtures")
    }
}
