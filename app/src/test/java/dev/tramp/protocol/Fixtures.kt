package dev.tramp.protocol

import java.io.File

/** Loads the canonical conformance fixtures shared by all TRAMP repositories. */
object Fixtures {
    fun load(name: String): Json.Obj {
        val stream = Fixtures::class.java.classLoader?.getResourceAsStream("fixtures/$name.json")
        val text = if (stream != null) {
            stream.bufferedReader().use { it.readText() }
        } else {
            val dir = System.getProperty("tramp.conformanceDir") ?: "conformance"
            File(dir, "fixtures/$name.json").readText()
        }
        val root = Json.parse(text) as Json.Obj
        val revision = root.requiredString("spec_revision")
        check(revision == Protocol.SPEC_REVISION) {
            "fixture $name targets revision $revision, implementation supports ${Protocol.SPEC_REVISION}"
        }
        return root
    }

    fun cases(name: String): List<Json.Obj> =
        load(name).requiredArray("cases").map { it.asObj("case") }

    fun hexToBytes(hex: String): ByteArray {
        if (hex.isEmpty()) return ByteArray(0)
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    fun intArray(case: Json.Obj, name: String): IntArray =
        case.requiredArray(name).map { it.asLong(name).toInt() }.toIntArray()
}
