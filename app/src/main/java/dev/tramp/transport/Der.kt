package dev.tramp.transport

import java.io.ByteArrayOutputStream

/**
 * Minimal DER encoder used to build the server's self-signed TLS certificate.
 *
 * Android exposes no public API for creating an X.509 certificate, and shipping a shared private
 * key in the APK would be worse than generating a per-installation identity. Only the constructs
 * a self-signed certificate needs are implemented here, and the result is verified by parsing it
 * with `CertificateFactory` and by checking its signature.
 */
object Der {
    fun sequence(vararg parts: ByteArray): ByteArray = tagged(0x30, parts.concat())

    fun set(vararg parts: ByteArray): ByteArray = tagged(0x31, parts.concat())

    fun explicit(tag: Int, content: ByteArray): ByteArray = tagged(0xA0 or tag, content)

    fun octetString(content: ByteArray): ByteArray = tagged(0x04, content)

    fun boolean(value: Boolean): ByteArray = tagged(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    fun nullValue(): ByteArray = byteArrayOf(0x05, 0x00)

    fun integer(value: Long): ByteArray {
        require(value >= 0) { "only non-negative integers are used" }
        var bytes = ArrayList<Byte>()
        var remaining = value
        do {
            bytes.add((remaining and 0xFF).toByte())
            remaining = remaining ushr 8
        } while (remaining != 0L)
        bytes.reverse()
        if ((bytes[0].toInt() and 0x80) != 0) bytes.add(0, 0)
        return tagged(0x02, bytes.toByteArray())
    }

    fun utf8String(text: String): ByteArray = tagged(0x0C, text.toByteArray(Charsets.UTF_8))

    fun ia5String(text: String): ByteArray = tagged(0x16, text.toByteArray(Charsets.US_ASCII))

    /** UTCTime, valid for the years this certificate is generated in. */
    fun utcTime(text: String): ByteArray = tagged(0x17, text.toByteArray(Charsets.US_ASCII))

    /** BIT STRING with the given number of unused bits in the final octet. */
    fun bitString(content: ByteArray, unusedBits: Int = 0): ByteArray {
        val body = ByteArray(content.size + 1)
        body[0] = unusedBits.toByte()
        System.arraycopy(content, 0, body, 1, content.size)
        return tagged(0x03, body)
    }

    fun contextPrimitive(tag: Int, content: ByteArray): ByteArray = tagged(0x80 or tag, content)

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        require(parts.size >= 2) { "an OID needs at least two components" }
        val body = ByteArrayOutputStream()
        body.write((parts[0] * 40 + parts[1]).toInt())
        for (index in 2 until parts.size) {
            var value = parts[index]
            val stack = ArrayList<Int>()
            stack.add((value and 0x7F).toInt())
            value = value ushr 7
            while (value > 0) {
                stack.add(((value and 0x7F) or 0x80).toInt())
                value = value ushr 7
            }
            for (i in stack.indices.reversed()) body.write(stack[i])
        }
        return tagged(0x06, body.toByteArray())
    }

    fun tagged(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 0x80) {
            out.write(length)
            return
        }
        var remaining = length
        val bytes = ArrayList<Int>()
        while (remaining > 0) {
            bytes.add(remaining and 0xFF)
            remaining = remaining ushr 8
        }
        out.write(0x80 or bytes.size)
        for (i in bytes.indices.reversed()) out.write(bytes[i])
    }

    private fun ByteArray.concat(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(this)
        return out.toByteArray()
    }

    private fun Array<out ByteArray>.concat(): ByteArray {
        val out = ByteArrayOutputStream()
        for (part in this) out.write(part)
        return out.toByteArray()
    }
}
