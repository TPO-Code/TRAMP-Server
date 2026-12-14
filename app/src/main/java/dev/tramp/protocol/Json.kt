package dev.tramp.protocol

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Minimal, strict JSON implementation for the TRAMP wire protocol.
 *
 * The protocol requires exact control that general-purpose JSON libraries do not give by
 * default: duplicate keys are an error, numbers are integers only (no exponent or fraction
 * notation), non-canonical numeric forms are rejected, and object field order is preserved so
 * golden records round-trip predictably. Keeping the codec here also keeps the wire format
 * independent of any Android or third-party library version.
 */
sealed class Json {
    object Null : Json()
    data class Bool(val value: Boolean) : Json()
    data class Num(val value: Long) : Json()
    data class Str(val value: String) : Json()
    data class Arr(val items: List<Json>) : Json()
    data class Obj(val fields: LinkedHashMap<String, Json>) : Json() {
        operator fun get(name: String): Json? = fields[name]
        fun has(name: String): Boolean = fields.containsKey(name)
    }

    companion object {
        fun obj(vararg pairs: Pair<String, Json>): Obj = Obj(linkedMapOf(*pairs))
        fun obj(fields: Map<String, Json>): Obj = Obj(LinkedHashMap(fields))
        fun arr(items: List<Json>): Arr = Arr(items)
        fun str(value: String): Str = Str(value)
        fun num(value: Long): Num = Num(value)
        fun bool(value: Boolean): Bool = Bool(value)

        /** Parses UTF-8 bytes, rejecting invalid UTF-8 before any JSON interpretation. */
        fun parse(utf8: ByteArray): Json {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val text = try {
                decoder.decode(ByteBuffer.wrap(utf8)).toString()
            } catch (e: CharacterCodingException) {
                throw JsonError("INVALID_UTF8", "record is not valid UTF-8")
            }
            return parse(text)
        }

        fun parse(text: String): Json {
            val parser = Parser(text)
            val value = parser.parseValue()
            parser.skipWhitespace()
            if (!parser.atEnd()) throw JsonError("MALFORMED_JSON", "trailing content after value")
            return value
        }
    }
}

/** A structural JSON error. [reason] is a stable protocol-level diagnostic. */
class JsonError(val reason: String, message: String) : Exception(message)

private class Parser(private val text: String) {
    private var pos = 0

    fun atEnd(): Boolean = pos >= text.length

    fun skipWhitespace() {
        while (pos < text.length) {
            when (text[pos]) {
                ' ', '\t', '\n', '\r' -> pos++
                else -> return
            }
        }
    }

    fun parseValue(): Json {
        skipWhitespace()
        if (atEnd()) throw JsonError("MALFORMED_JSON", "unexpected end of input")
        return when (val c = text[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> Json.Str(parseString())
            't' -> literal("true", Json.Bool(true))
            'f' -> literal("false", Json.Bool(false))
            'n' -> literal("null", Json.Null)
            else -> if (c == '-' || c in '0'..'9') parseNumber() else
                throw JsonError("MALFORMED_JSON", "unexpected character '$c'")
        }
    }

    private fun literal(word: String, value: Json): Json {
        if (!text.startsWith(word, pos)) throw JsonError("MALFORMED_JSON", "expected $word")
        pos += word.length
        return value
    }

    private fun parseObject(): Json.Obj {
        pos++ // '{'
        val fields = LinkedHashMap<String, Json>()
        skipWhitespace()
        if (!atEnd() && text[pos] == '}') {
            pos++
            return Json.Obj(fields)
        }
        while (true) {
            skipWhitespace()
            if (atEnd() || text[pos] != '"') throw JsonError("MALFORMED_JSON", "expected field name")
            val name = parseString()
            if (fields.containsKey(name)) throw JsonError("DUPLICATE_KEY", "duplicate key '$name'")
            skipWhitespace()
            if (atEnd() || text[pos] != ':') throw JsonError("MALFORMED_JSON", "expected ':'")
            pos++
            fields[name] = parseValue()
            skipWhitespace()
            if (atEnd()) throw JsonError("MALFORMED_JSON", "unterminated object")
            when (text[pos]) {
                ',' -> pos++
                '}' -> { pos++; return Json.Obj(fields) }
                else -> throw JsonError("MALFORMED_JSON", "expected ',' or '}'")
            }
        }
    }

    private fun parseArray(): Json.Arr {
        pos++ // '['
        val items = ArrayList<Json>()
        skipWhitespace()
        if (!atEnd() && text[pos] == ']') {
            pos++
            return Json.Arr(items)
        }
        while (true) {
            items.add(parseValue())
            skipWhitespace()
            if (atEnd()) throw JsonError("MALFORMED_JSON", "unterminated array")
            when (text[pos]) {
                ',' -> pos++
                ']' -> { pos++; return Json.Arr(items) }
                else -> throw JsonError("MALFORMED_JSON", "expected ',' or ']'")
            }
        }
    }

    private fun parseString(): String {
        pos++ // opening quote
        val sb = StringBuilder()
        while (true) {
            if (atEnd()) throw JsonError("MALFORMED_JSON", "unterminated string")
            val c = text[pos++]
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> {
                    if (atEnd()) throw JsonError("MALFORMED_JSON", "unterminated escape")
                    when (val esc = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) throw JsonError("MALFORMED_JSON", "short \\u escape")
                            val hex = text.substring(pos, pos + 4)
                            pos += 4
                            val code = hex.toIntOrNull(16)
                                ?: throw JsonError("MALFORMED_JSON", "bad \\u escape")
                            if (code in 0xD800..0xDBFF) {
                                // A high surrogate must be followed by an escaped low surrogate.
                                if (pos + 6 > text.length || text[pos] != '\\' || text[pos + 1] != 'u') {
                                    throw JsonError("MALFORMED_JSON", "unpaired surrogate")
                                }
                                val lowHex = text.substring(pos + 2, pos + 6)
                                val low = lowHex.toIntOrNull(16)
                                    ?: throw JsonError("MALFORMED_JSON", "bad \\u escape")
                                if (low !in 0xDC00..0xDFFF) {
                                    throw JsonError("MALFORMED_JSON", "unpaired surrogate")
                                }
                                pos += 6
                                sb.append(code.toChar()).append(low.toChar())
                            } else if (code in 0xDC00..0xDFFF) {
                                throw JsonError("MALFORMED_JSON", "unpaired surrogate")
                            } else {
                                sb.append(code.toChar())
                            }
                        }
                        else -> throw JsonError("MALFORMED_JSON", "invalid escape '\\$esc'")
                    }
                }
                c < ' ' -> throw JsonError("MALFORMED_JSON", "unescaped control character")
                else -> sb.append(c)
            }
        }
    }

    private fun parseNumber(): Json.Num {
        val start = pos
        if (!atEnd() && text[pos] == '-') pos++
        if (atEnd()) throw JsonError("MALFORMED_JSON", "truncated number")
        if (text[pos] == '0') {
            pos++
            if (!atEnd() && text[pos] in '0'..'9') {
                throw JsonError("MALFORMED_JSON", "leading zero in number")
            }
        } else {
            if (!(text[pos] in '1'..'9')) throw JsonError("MALFORMED_JSON", "invalid number")
            while (!atEnd() && text[pos] in '0'..'9') pos++
        }
        if (!atEnd() && (text[pos] == '.' || text[pos] == 'e' || text[pos] == 'E')) {
            throw JsonError("NON_INTEGER_NUMBER", "protocol numbers are integers")
        }
        val literalText = text.substring(start, pos)
        val value = literalText.toLongOrNull()
            ?: throw JsonError("NON_INTEGER_NUMBER", "integer out of 64-bit range")
        return Json.Num(value)
    }
}

/**
 * Serialises a [Json] value compactly. Non-ASCII characters travel as UTF-8 bytes, so the
 * record length equals the UTF-8 byte count.
 */
fun Json.encode(): String {
    val sb = StringBuilder()
    encodeTo(sb)
    return sb.toString()
}

private fun Json.encodeTo(sb: StringBuilder) {
    when (this) {
        is Json.Null -> sb.append("null")
        is Json.Bool -> sb.append(if (value) "true" else "false")
        is Json.Num -> sb.append(value.toString())
        is Json.Str -> appendJsonString(sb, value)
        is Json.Arr -> {
            sb.append('[')
            items.forEachIndexed { index, item ->
                if (index > 0) sb.append(',')
                item.encodeTo(sb)
            }
            sb.append(']')
        }
        is Json.Obj -> {
            sb.append('{')
            var first = true
            for ((name, value) in fields) {
                if (!first) sb.append(',')
                first = false
                appendJsonString(sb, name)
                sb.append(':')
                value.encodeTo(sb)
            }
            sb.append('}')
        }
    }
}

private fun appendJsonString(sb: StringBuilder, value: String) {
    sb.append('"')
    for (c in value) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> if (c < ' ') {
                sb.append("\\u")
                sb.append(String.format("%04x", c.code))
            } else {
                sb.append(c)
            }
        }
    }
    sb.append('"')
}

/** Typed accessors used by the protocol layer; every failure carries a protocol error code. */
fun Json.asObj(what: String): Json.Obj = this as? Json.Obj
    ?: throw WireError(ErrorCode.INVALID_REQUEST, "$what must be an object")

fun Json.asString(what: String): String = (this as? Json.Str)?.value
    ?: throw WireError(ErrorCode.INVALID_REQUEST, "$what must be a string")

fun Json.asBool(what: String): Boolean = (this as? Json.Bool)?.value
    ?: throw WireError(ErrorCode.INVALID_REQUEST, "$what must be a boolean")

fun Json.asLong(what: String): Long = (this as? Json.Num)?.value
    ?: throw WireError(ErrorCode.INVALID_REQUEST, "$what must be an integer")

fun Json.asArray(what: String): List<Json> = (this as? Json.Arr)?.items
    ?: throw WireError(ErrorCode.INVALID_REQUEST, "$what must be an array")

/** Reads an optional field, returning null when it is absent or JSON null. */
fun Json.Obj.opt(name: String): Json? {
    val value = fields[name] ?: return null
    return if (value is Json.Null) null else value
}

fun Json.Obj.required(name: String, what: String = name): Json =
    fields[name] ?: throw WireError(ErrorCode.INVALID_REQUEST, "missing field '$what'")

fun Json.Obj.requiredString(name: String): String = required(name).asString(name)

fun Json.Obj.optionalString(name: String): String? = opt(name)?.asString(name)

fun Json.Obj.optionalBool(name: String): Boolean? = opt(name)?.asBool(name)

fun Json.Obj.optionalLong(name: String): Long? = opt(name)?.asLong(name)

fun Json.Obj.requiredArray(name: String): List<Json> = required(name).asArray(name)

