package dev.tramp.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The client library's protocol layer against the same canonical fixtures the server uses, so
 * the two implementations cannot drift.
 */
class ConformanceTest {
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
                "ump_word" -> assertEquals(
                    name,
                    case.required("decimal").asLong("decimal"),
                    case.requiredString("hex").toLong(16),
                )
                "uint_string" -> assertEquals(
                    name,
                    case.required("canonical").asBool("canonical"),
                    U64.parse(case.requiredString("value")) != null,
                )
                "utf8" -> assertEquals(
                    name,
                    case.requiredString("utf8_hex"),
                    Fixtures.bytesToHex(case.requiredString("text").toByteArray(Charsets.UTF_8)),
                )
                "frame_length" -> assertEquals(
                    name,
                    case.required("length").asLong("length").toInt(),
                    case.requiredString("record").toByteArray(Charsets.UTF_8).size,
                )
                else -> fail("$name: unknown kind")
            }
        }
    }

    @Test
    fun envelopeFixtures() {
        for (case in Fixtures.cases("envelope")) {
            val name = case.requiredString("name")
            val error = if (case.has("record_hex")) {
                Wire.validate(Fixtures.hexToBytes(case.requiredString("record_hex")))
            } else {
                Wire.validate(case.requiredString("record"))
            }
            if (case.required("valid").asBool("valid")) {
                assertNull("$name: ${error?.message}", error)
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
            if (!case.required("valid").asBool("valid")) {
                try {
                    DeviceInfo.fromJson(device)
                    fail("$name should be rejected")
                } catch (expected: WireError) {
                    // Rejection is the contract.
                }
                continue
            }
            val info = DeviceInfo.fromJson(device)
            val expect = case.required("expect").asObj("expect")
            assertEquals(name, expect.requiredString("availability"), info.availability.wire)
            assertEquals(name, expect.requiredString("format"), info.format.wire)
            assertEquals(name, expect.requiredString("default_protocol"), info.defaultProtocol.wire)
            assertEquals(name, expect.required("simulated").asBool("simulated"), info.simulated)
            assertEquals(name, info, DeviceInfo.fromJson(info.toJson()))
        }
    }

    @Test
    fun errorCatalogueMatches() {
        val fixture = Fixtures.load("errors")
        assertEquals(ErrorCode.entries.map { it.wire }, fixture.requiredArray("codes").map { it.asString("code") })
        for (case in Fixtures.cases("errors")) {
            val record = Wire.decode(case.required("envelope").asObj("envelope").encode())
            val expected = case.requiredString("code")
            when (record) {
                is Record.Response -> assertEquals(case.requiredString("name"), expected, record.error?.code)
                is Record.Event -> {
                    val error = record.body.fields["error"]?.asObj("error")
                    assertEquals(case.requiredString("name"), expected, error?.requiredString("code"))
                }
                is Record.Request -> fail("fixture must not be a request")
            }
        }
    }

    @Test
    fun midi1Fixtures() {
        for (case in Fixtures.cases("midi1")) {
            val name = case.requiredString("name")
            val result = Midi1Validator.validate(Fixtures.hexToBytes(case.requiredString("hex")))
            if (case.required("valid").asBool("valid")) {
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
            if (case.required("valid").asBool("valid")) {
                assertEquals(name, MidiValidation.Valid, result)
            } else {
                assertTrue("$name should be rejected", result is MidiValidation.Invalid)
                assertEquals(name, case.requiredString("reason"), (result as MidiValidation.Invalid).reason)
            }
        }
    }
}
