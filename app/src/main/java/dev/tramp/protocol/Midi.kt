package dev.tramp.protocol

/** Result of a MIDI transaction validation. */
sealed class MidiValidation {
    object Valid : MidiValidation()
    data class Invalid(val reason: String) : MidiValidation()
}

/**
 * MIDI 1.0 transaction validation.
 *
 * A write transaction must be independently interpretable at its start and end: it may not
 * depend on a previous writer's running status, SysEx must be complete inside the transaction,
 * and no message may be left truncated. Real-time bytes are legal anywhere and never disturb
 * running-status state. The validator checks structure only; it never rejects musical content.
 */
object Midi1Validator {
    private fun dataLength(status: Int): Int = when (status and 0xF0) {
        0xC0, 0xD0 -> 1
        else -> 2
    }

    fun validate(bytes: ByteArray): MidiValidation {
        if (bytes.isEmpty()) return MidiValidation.Invalid("EMPTY")
        var runningStatus = 0
        var pendingData = 0
        var inSysex = false
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            if (b >= 0xF8) continue // system real-time: may appear anywhere, changes nothing
            if (b >= 0x80) {
                if (pendingData > 0) return MidiValidation.Invalid("INCOMPLETE_MESSAGE")
                when (b) {
                    0xF0 -> {
                        inSysex = true
                        runningStatus = 0
                        pendingData = 0
                    }
                    0xF7 -> {
                        if (!inSysex) return MidiValidation.Invalid("UNEXPECTED_EOX")
                        inSysex = false
                        runningStatus = 0
                        pendingData = 0
                    }
                    0xF1, 0xF3 -> {
                        inSysex = false
                        runningStatus = 0
                        pendingData = 1
                    }
                    0xF2 -> {
                        inSysex = false
                        runningStatus = 0
                        pendingData = 2
                    }
                    0xF4, 0xF5 -> return MidiValidation.Invalid("UNDEFINED_STATUS")
                    0xF6 -> {
                        inSysex = false
                        runningStatus = 0
                        pendingData = 0
                    }
                    else -> {
                        // 0x80..0xEF: channel voice status, which also sets running status.
                        inSysex = false
                        runningStatus = b
                        pendingData = dataLength(b)
                    }
                }
                continue
            }
            // Data byte.
            when {
                inSysex -> Unit
                pendingData > 0 -> pendingData--
                runningStatus != 0 -> pendingData = dataLength(runningStatus) - 1
                else -> return MidiValidation.Invalid("DATA_WITHOUT_STATUS")
            }
        }
        if (inSysex) return MidiValidation.Invalid("SYSEX_UNTERMINATED")
        if (pendingData > 0) return MidiValidation.Invalid("INCOMPLETE_MESSAGE")
        return MidiValidation.Valid
    }
}

/**
 * Universal MIDI Packet framing.
 *
 * Only the sizes defined by the UMP specification exist: 32, 64 and 128 bits. Message types
 * 0x6 and 0x7 are reserved without a defined size, so a transaction containing them cannot be
 * framed and is rejected rather than guessed.
 */
object Ump {
    fun packetSizeWords(firstWord: Int): Int? = when ((firstWord ushr 28) and 0xF) {
        0x0, 0x1, 0x2, 0xF -> 1
        0x3, 0x4, 0x8, 0x9, 0xA, 0xB, 0xC -> 2
        0x5, 0xD, 0xE -> 4
        else -> null
    }

    fun validate(words: IntArray): MidiValidation {
        if (words.isEmpty()) return MidiValidation.Invalid("EMPTY")
        var index = 0
        var sysex7Open = false
        var sysex8Open = false
        while (index < words.size) {
            val first = words[index]
            val messageType = (first ushr 28) and 0xF
            val size = packetSizeWords(first) ?: return MidiValidation.Invalid("RESERVED_MESSAGE_TYPE")
            if (index + size > words.size) return MidiValidation.Invalid("TRUNCATED_PACKET")
            if (messageType == 0x3 || messageType == 0x5) {
                val status = (first ushr 20) and 0xF
                val open = if (messageType == 0x3) sysex7Open else sysex8Open
                var nowOpen = open
                when (status) {
                    0x0 -> if (open) return MidiValidation.Invalid("SYSEX_SEQUENCE")
                    0x1 -> {
                        if (open) return MidiValidation.Invalid("SYSEX_SEQUENCE")
                        nowOpen = true
                    }
                    0x2 -> if (!open) return MidiValidation.Invalid("SYSEX_SEQUENCE")
                    0x3 -> {
                        if (!open) return MidiValidation.Invalid("SYSEX_SEQUENCE")
                        nowOpen = false
                    }
                    else -> return MidiValidation.Invalid("SYSEX_SEQUENCE")
                }
                if (messageType == 0x3) sysex7Open = nowOpen else sysex8Open = nowOpen
            }
            index += size
        }
        if (sysex7Open || sysex8Open) return MidiValidation.Invalid("SYSEX_SEQUENCE")
        return MidiValidation.Valid
    }

    /** Reads big-endian UMP words from a native byte array. */
    fun wordsFromBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): IntArray {
        require(length % 4 == 0) { "UMP byte length must be a multiple of four" }
        val count = length / 4
        val words = IntArray(count)
        var at = offset
        for (i in 0 until count) {
            words[i] = ((bytes[at].toInt() and 0xFF) shl 24) or
                ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                ((bytes[at + 2].toInt() and 0xFF) shl 8) or
                (bytes[at + 3].toInt() and 0xFF)
            at += 4
        }
        return words
    }

    /** Writes UMP words in network (big-endian) order, as Android's MIDI UMP paths require. */
    fun wordsToBytes(words: IntArray): ByteArray {
        val bytes = ByteArray(words.size * 4)
        var at = 0
        for (word in words) {
            bytes[at] = (word ushr 24).toByte()
            bytes[at + 1] = (word ushr 16).toByte()
            bytes[at + 2] = (word ushr 8).toByte()
            bytes[at + 3] = word.toByte()
            at += 4
        }
        return bytes
    }

    fun wordToLong(word: Int): Long = word.toLong() and 0xFFFFFFFFL
}

/**
 * Reassembles UMP packets from native callback boundaries.
 *
 * Native callbacks are not packet boundaries. Bytes that do not yet form a complete packet are
 * retained, bounded by [maxBufferedBytes]. A reserved message type has no defined size, so the
 * remaining complete words are emitted unchanged and framing resynchronises on the next
 * callback; that preserves data instead of guessing a packet size.
 */
class UmpReassembler(private val maxBufferedBytes: Int = 65536) {
    private var pending = ByteArray(0)

    fun bufferedBytes(): Int = pending.size

    fun feed(bytes: ByteArray, offset: Int, length: Int): List<IntArray> {
        if (length <= 0) return emptyList()
        val combined = ByteArray(pending.size + length)
        System.arraycopy(pending, 0, combined, 0, pending.size)
        System.arraycopy(bytes, offset, combined, pending.size, length)
        val output = ArrayList<IntArray>()
        var at = 0
        while (at < combined.size) {
            val remaining = combined.size - at
            if (remaining < 4) break
            val first = ((combined[at].toInt() and 0xFF) shl 24) or
                ((combined[at + 1].toInt() and 0xFF) shl 16) or
                ((combined[at + 2].toInt() and 0xFF) shl 8) or
                (combined[at + 3].toInt() and 0xFF)
            val size = Ump.packetSizeWords(first)
            if (size == null) {
                // Reserved message type: emit every complete word that remains and resynchronise.
                val words = Ump.wordsFromBytes(combined, at, remaining - (remaining % 4))
                output.add(words)
                at += remaining - (remaining % 4)
                continue
            }
            val packetBytes = size * 4
            if (remaining < packetBytes) break
            output.add(Ump.wordsFromBytes(combined, at, packetBytes))
            at += packetBytes
        }
        pending = if (at >= combined.size) ByteArray(0) else combined.copyOfRange(at, combined.size)
        if (pending.size > maxBufferedBytes) {
            pending = ByteArray(0)
            throw WireError(
                ErrorCode.MALFORMED_MIDI,
                "native UMP data does not form complete packets",
                mapOf("reason" to Json.str("UMP_INCOMPLETE_PACKET")),
            )
        }
        return output
    }
}

/** Splits a payload into records of at most [maxBytes], never inside a UMP packet. */
fun splitPayload(format: Format, payload: Payload, maxBytes: Int): List<Payload> {
    return when (payload) {
        is Payload.Bytes -> {
            if (payload.bytes.size <= maxBytes) {
                listOf(payload)
            } else {
                payload.bytes.asList().chunked(maxBytes).map { Payload.Bytes(it.toByteArray()) }
            }
        }
        is Payload.Words -> {
            val maxWords = maxOf(1, maxBytes / 4)
            if (payload.words.size <= maxWords) {
                listOf(payload)
            } else {
                val chunks = ArrayList<Payload>()
                var index = 0
                while (index < payload.words.size) {
                    var take = minOf(maxWords, payload.words.size - index)
                    // Never split a packet: shrink to the last packet boundary that fits.
                    while (take > 0) {
                        var walk = 0
                        var valid = true
                        while (walk < take) {
                            val size = Ump.packetSizeWords(payload.words[index + walk]) ?: break
                            if (walk + size > take) {
                                valid = false
                                break
                            }
                            walk += size
                        }
                        if (valid && walk == take) break
                        take--
                    }
                    if (take == 0) break // a single packet exceeds the record limit
                    chunks.add(Payload.Words(payload.words.copyOfRange(index, index + take)))
                    index += take
                }
                chunks
            }
        }
    }
}
