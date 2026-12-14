package dev.tramp.protocol

import dev.tramp.transport.FrameDecoder
import dev.tramp.transport.FrameError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Runs the canonical conformance fixtures against the server's own protocol layer. The client
 * repositories run the same fixtures against their own implementations.
 */
class ProtocolConformanceTest {

    @Test
    fun encodingFixtures() {
        for (case in Fixtures.cases("encoding")) {
            val name = case.requiredString("name")
            when (case.requiredString("kind")) {
                "base64_decode" -> {
                    val input = case.requiredString("input")
                    if (case.required("valid").asBool("valid")) {
                        assertEquals(name, case.requiredString("bytes_hex"), Fixtures.bytesToHex(Base64Codec.decode(input)))
                    } else {
                        try {
                            Base64Codec.decode(input)
                            fail("$name should be rejected")
                        } catch (expected: JsonError) {
                            assertEquals(name, "INVALID_BASE64", expected.reason)
                        }
                    }
                }
                "base64_encode" -> assertEquals(
                    name,
                    case.requiredString("output"),
                    Base64Codec.encode(Fixtures.hexToBytes(case.requiredString("bytes_hex"))),
                )
                "ump_word" -> {
                    val word = case.requiredString("hex").toLong(16)
                    assertEquals(name, case.required("decimal").asLong("decimal"), word)
                }
                "uint_string" -> {
                    val text = case.requiredString("value")
                    val canonical = U64.parse(text) != null
                    assertEquals(name, case.required("canonical").asBool("canonical"), canonical)
                }
                "utf8" -> assertEquals(
                    name,
                    case.requiredString("utf8_hex"),
                    case.requiredString("text").toByteArray(Charsets.UTF_8).joinToString("") {
                        "%02x".format(it.toInt() and 0xFF)
                    },
                )
                "frame_length" -> assertEquals(
                    name,
                    case.required("length").asLong("length").toInt(),
                    case.requiredString("record").toByteArray(Charsets.UTF_8).size,
                )
                else -> fail("$name: unknown encoding kind")
            }
        }
    }

    @Test
    fun envelopeFixtures() {
        for (case in Fixtures.cases("envelope")) {
            val name = case.requiredString("name")
            val valid = case.required("valid").asBool("valid")
            val error = if (case.has("record_hex")) {
                Wire.validate(Fixtures.hexToBytes(case.requiredString("record_hex")))
            } else {
                Wire.validate(case.requiredString("record"))
            }
            if (valid) {
                assertNull("$name should be accepted: ${error?.message}", error)
            } else {
                assertNotNull("$name should be rejected", error)
                assertEquals(name, case.requiredString("reason"), error!!.reason)
            }
        }
    }

    @Test
    fun negotiationFixtures() {
        for (case in Fixtures.cases("negotiation")) {
            val name = case.requiredString("name")
            val client = case.requiredArray("client_versions").map {
                val pair = it.asArray("version")
                Version(pair[0].asLong("major").toInt(), pair[1].asLong("minor").toInt())
            }
            val server = case.requiredArray("server_versions").map {
                val pair = it.asArray("version")
                Version(pair[0].asLong("major").toInt(), pair[1].asLong("minor").toInt())
            }
            val selected = Protocol.selectVersion(client, server.toSet())
            val expected = case.fields["selected"]
            if (expected == null || expected is Json.Null) {
                assertNull(name, selected)
                assertEquals(name, "VERSION_MISMATCH", case.requiredString("error"))
            } else {
                val pair = expected.asArray("selected")
                assertEquals(
                    name,
                    Version(pair[0].asLong("major").toInt(), pair[1].asLong("minor").toInt()),
                    selected,
                )
            }
        }
    }

    @Test
    fun metadataFixtures() {
        for (case in Fixtures.cases("metadata")) {
            val name = case.requiredString("name")
            val device = case.required("device").asObj("device")
            val valid = case.required("valid").asBool("valid")
            if (!valid) {
                try {
                    DeviceInfo.fromJson(device)
                    fail("$name should be rejected")
                } catch (expected: WireError) {
                    // Rejection is the contract; the fixture reason names the envelope-level view.
                }
                continue
            }
            val info = DeviceInfo.fromJson(device)
            val expect = case.required("expect").asObj("expect")
            assertEquals(name, expect.requiredString("availability"), info.availability.wire)
            assertEquals(name, expect.requiredString("identity_stability"), info.identityStability.wire)
            assertEquals(name, expect.requiredString("format"), info.format.wire)
            assertEquals(name, expect.requiredString("default_protocol"), info.defaultProtocol.wire)
            assertEquals(name, expect.required("simulated").asBool("simulated"), info.simulated)
            val expectedPorts = expect.fields["port_count"]
            if (expectedPorts is Json.Null) {
                assertNull(name, info.ports)
            } else {
                assertEquals(name, (expectedPorts as Json).asLong("port_count").toInt(), info.ports?.size)
                val directions = expect.fields["port_directions"]!!
                assertEquals(
                    name,
                    directions.asArray("port_directions").map { it.asString("direction") },
                    info.ports?.map { it.direction.wire },
                )
            }
            // Round-tripping the parsed metadata must produce a record the same parser accepts.
            assertEquals(name, info, DeviceInfo.fromJson(info.toJson()))
        }
    }

    @Test
    fun errorCatalogueMatchesImplementation() {
        val fixture = Fixtures.load("errors")
        val codes = fixture.requiredArray("codes").map { it.asString("code") }
        assertEquals(ErrorCode.entries.map { it.wire }, codes)
        for (case in Fixtures.cases("errors")) {
            val name = case.requiredString("name")
            val record = Wire.decode(case.required("envelope").asObj("envelope").encode())
            val expectedCode = case.requiredString("code")
            when (record) {
                is Record.Response -> assertEquals(name, expectedCode, record.error?.code)
                is Record.Event -> {
                    val error = record.body.opt("error")?.asObj("error")
                    assertEquals(name, expectedCode, error?.requiredString("code"))
                }
                is Record.Request -> fail("$name: fixture envelope must not be a request")
            }
        }
    }

    @Test
    fun midi1Fixtures() {
        for (case in Fixtures.cases("midi1")) {
            val name = case.requiredString("name")
            val result = Midi1Validator.validate(Fixtures.hexToBytes(case.requiredString("hex")))
            val valid = case.required("valid").asBool("valid")
            if (valid) {
                assertEquals(name, MidiValidation.Valid, result)
            } else {
                assertTrue("$name should be rejected", result is MidiValidation.Invalid)
                assertEquals(name, case.requiredString("reason"), (result as MidiValidation.Invalid).reason)
            }
        }
    }

    @Test
    fun umpFixtures() {
        for (case in Fixtures.cases("ump")) {
            val name = case.requiredString("name")
            val result = Ump.validate(Fixtures.intArray(case, "words"))
            val valid = case.required("valid").asBool("valid")
            if (valid) {
                assertEquals(name, MidiValidation.Valid, result)
            } else {
                assertTrue("$name should be rejected", result is MidiValidation.Invalid)
                assertEquals(name, case.requiredString("reason"), (result as MidiValidation.Invalid).reason)
            }
        }
    }

    @Test
    fun framingFixtures() {
        for (case in Fixtures.cases("framing")) {
            val name = case.requiredString("name")
            val decoder = FrameDecoder()
            val records = ArrayList<String>()
            val fragments = if (case.has("fragments_hex")) {
                case.requiredArray("fragments_hex").map { Fixtures.hexToBytes(it.asString("fragment")) }
            } else {
                case.requiredArray("frames_hex").map { Fixtures.hexToBytes(it.asString("frame")) }
            }
            var error: FrameError? = null
            try {
                for (fragment in fragments) {
                    decoder.feed(fragment, 0, fragment.size) { record ->
                        records.add(String(record, Charsets.UTF_8))
                    }
                }
            } catch (e: FrameError) {
                error = e
            }
            val valid = case.required("valid").asBool("valid")
            if (valid) {
                assertNull("$name: ${error?.message}", error)
                assertEquals(
                    name,
                    case.requiredArray("records").map { it.asString("record") },
                    records,
                )
            } else {
                val finalError = error ?: decoder.finish()
                assertNotNull("$name should fail", finalError)
                assertEquals(name, case.requiredString("reason"), finalError!!.reason)
            }
        }
    }

    @Test
    fun goldenValues() {
        assertEquals("0.6.0", Protocol.SPEC_REVISION)
        assertEquals(Version(1, 0), Protocol.WIRE_VERSION)
        assertEquals(43127, Protocol.DEFAULT_TCP_PORT)
        assertEquals("903c64", Fixtures.bytesToHex(Base64Codec.decode("kDxk")))
        assertEquals(546323556L, Ump.wordToLong(0x20903C64))
        assertEquals(1083194368L, Ump.wordToLong(0x40903C00))
    }
}
