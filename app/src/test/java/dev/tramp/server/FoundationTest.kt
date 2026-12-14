package dev.tramp.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Proves the unit-test pipeline is wired to the canonical conformance fixtures before the
 * protocol implementation depends on them.
 */
class FoundationTest {
    @Test
    fun fixturesAreReachable() {
        val dir = File(System.getProperty("tramp.conformanceDir") ?: "conformance")
        assertTrue("missing $dir", dir.isDirectory)
        val fixtures = File(dir, "fixtures")
        assertTrue("missing $fixtures", fixtures.isDirectory)
        assertEquals(12, fixtures.listFiles { file -> file.name.endsWith(".json") }!!.size)
    }
}
