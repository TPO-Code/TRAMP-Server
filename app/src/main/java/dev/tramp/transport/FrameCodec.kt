package dev.tramp.transport

/** A fatal framing error. The connection must be closed; the stream cannot be resynchronised. */
class FrameError(val reason: String, message: String) : Exception(message)

/**
 * Four-byte big-endian length framing used by the TLS/TCP binding.
 *
 * A reader may observe any segmentation of the stream: partial headers, partial payloads and
 * several coalesced records are all normal. Zero-length and oversized frames are fatal.
 */
class FrameDecoder(private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES) {
    private val header = ByteArray(4)
    private var headerFill = 0
    private var expected = -1
    private var payload = ByteArray(0)
    private var payloadFill = 0

    /** Feeds received bytes, invoking [onRecord] for each complete record. */
    fun feed(bytes: ByteArray, offset: Int, length: Int, onRecord: (ByteArray) -> Unit) {
        var at = offset
        val end = offset + length
        while (at < end) {
            if (expected < 0) {
                val need = 4 - headerFill
                val take = minOf(need, end - at)
                System.arraycopy(bytes, at, header, headerFill, take)
                headerFill += take
                at += take
                if (headerFill < 4) return
                expected = ((header[0].toInt() and 0xFF) shl 24) or
                    ((header[1].toInt() and 0xFF) shl 16) or
                    ((header[2].toInt() and 0xFF) shl 8) or
                    (header[3].toInt() and 0xFF)
                headerFill = 0
                if (expected == 0) {
                    expected = -1
                    throw FrameError("ZERO_LENGTH", "zero-length frame")
                }
                if (expected > maxFrameBytes) {
                    expected = -1
                    throw FrameError("OVERSIZED", "frame of $expected bytes exceeds $maxFrameBytes")
                }
                payload = ByteArray(expected)
                payloadFill = 0
            }
            val need = expected - payloadFill
            val take = minOf(need, end - at)
            System.arraycopy(bytes, at, payload, payloadFill, take)
            payloadFill += take
            at += take
            if (payloadFill == expected) {
                val record = payload
                expected = -1
                payload = ByteArray(0)
                payloadFill = 0
                onRecord(record)
            }
        }
    }

    /** Number of buffered bytes of an incomplete frame. */
    fun bufferedBytes(): Int = headerFill + payloadFill

    /** Reports an incomplete trailing frame when the peer closed the stream. */
    fun finish(): FrameError? =
        if (headerFill > 0 || payloadFill > 0) FrameError("TRUNCATED", "stream ended inside a frame") else null

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES: Int = 262144

        fun frame(record: ByteArray, maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES): ByteArray {
            require(record.isNotEmpty()) { "a record cannot be empty" }
            require(record.size <= maxFrameBytes) { "record exceeds the frame limit" }
            val out = ByteArray(record.size + 4)
            val length = record.size
            out[0] = (length ushr 24).toByte()
            out[1] = (length ushr 16).toByte()
            out[2] = (length ushr 8).toByte()
            out[3] = length.toByte()
            System.arraycopy(record, 0, out, 4, length)
            return out
        }
    }
}
