package dev.tramp.protocol

/**
 * MIDI payload as it exists on the wire and at the native boundary.
 *
 * Bytes and words are never converted into one another implicitly: a byte stream stays a byte
 * stream and UMP stays UMP. Conversions exist only where a native API requires a byte
 * representation of the same UMP words.
 */
sealed class Payload {
    class Bytes(val bytes: ByteArray) : Payload() {
        override fun equals(other: Any?): Boolean =
            other is Bytes && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Payload.Bytes(${bytes.size} bytes)"
    }

    class Words(val words: IntArray) : Payload() {
        override fun equals(other: Any?): Boolean =
            other is Words && words.contentEquals(other.words)

        override fun hashCode(): Int = words.contentHashCode()

        override fun toString(): String = "Payload.Words(${words.size} words)"
    }

    val sizeBytes: Int
        get() = when (this) {
            is Bytes -> bytes.size
            is Words -> words.size * 4
        }

    val format: Format
        get() = when (this) {
            is Bytes -> Format.MIDI1_BYTES
            is Words -> Format.UMP
        }

    fun copyRange(offset: Int, length: Int): Payload = when (this) {
        is Bytes -> Bytes(bytes.copyOfRange(offset, offset + length))
        is Words -> {
            require(offset % 4 == 0 && length % 4 == 0) { "UMP ranges are measured in whole words" }
            Words(words.copyOfRange(offset / 4, (offset + length) / 4))
        }
    }

    /** Adds the format-specific payload field to a `midi.data` or `write.*` body. */
    fun writeJsonBody(fields: MutableMap<String, Json>) {
        when (this) {
            is Bytes -> fields["bytes"] = Json.str(Base64Codec.encode(bytes))
            is Words -> fields["words"] = Json.arr(words.map { Json.num(Ump.wordToLong(it)) })
        }
    }

    companion object {
        fun decode(format: Format, obj: Json.Obj): Payload {
            val bytesField = obj.fields["bytes"]
            val wordsField = obj.fields["words"]
            if ((bytesField == null) == (wordsField == null)) {
                throw WireError(ErrorCode.INVALID_REQUEST, "exactly one of 'bytes' and 'words' is required")
            }
            val payload = when {
                bytesField != null -> {
                    val text = bytesField.asString("bytes")
                    Bytes(
                        try {
                            Base64Codec.decode(text)
                        } catch (e: JsonError) {
                            throw WireError(
                                ErrorCode.INVALID_REQUEST,
                                "'bytes' is not canonical Base64",
                                mapOf("reason" to Json.str(e.reason)),
                            )
                        },
                    )
                }
                else -> {
                    val items = wordsField!!.asArray("words")
                    Words(
                        IntArray(items.size) { index ->
                            val value = items[index].asLong("words[$index]")
                            if (value < 0 || value > 0xFFFFFFFFL) {
                                throw WireError(ErrorCode.INVALID_REQUEST, "UMP word out of range")
                            }
                            value.toInt()
                        },
                    )
                }
            }
            if (payload.format != format) {
                throw WireError(
                    ErrorCode.UNSUPPORTED_FORMAT,
                    "payload does not match format ${format.wire}",
                    mapOf("reason" to Json.str("PAYLOAD_FORMAT_MISMATCH")),
                )
            }
            return payload
        }
    }
}
