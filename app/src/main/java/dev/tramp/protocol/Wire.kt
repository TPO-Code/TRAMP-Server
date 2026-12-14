package dev.tramp.protocol

/** A decoded protocol record. */
sealed class Record {
    data class Request(val id: String, val op: String, val body: Json.Obj) : Record()

    data class Response(
        val id: String,
        val ok: Boolean,
        val body: Json.Obj?,
        val error: ProtocolError?,
    ) : Record()

    data class Event(val event: String, val body: Json.Obj) : Record()
}

data class ProtocolError(
    val code: String,
    val message: String?,
    val details: Json.Obj?,
) {
    fun knownCode(): ErrorCode? = ErrorCode.fromWire(code)
}

/** A record that breaks the envelope contract. */
class RecordError(val reason: String, message: String) : Exception(message)

/** Envelope encoding and strict decoding shared by every binding of the protocol. */
object Wire {
    fun request(id: String, op: String, body: Json.Obj = Json.obj()): String =
        Json.obj(
            "kind" to Json.str("request"),
            "id" to Json.str(id),
            "op" to Json.str(op),
            "body" to body,
        ).encode()

    fun okResponse(id: String, body: Json.Obj = Json.obj()): String =
        Json.obj(
            "kind" to Json.str("response"),
            "id" to Json.str(id),
            "ok" to Json.bool(true),
            "body" to body,
        ).encode()

    fun errorResponse(id: String, error: WireError): String =
        Json.obj(
            "kind" to Json.str("response"),
            "id" to Json.str(id),
            "ok" to Json.bool(false),
            "error" to errorJson(error),
        ).encode()

    fun errorResponse(id: String, code: ErrorCode, message: String, details: Map<String, Json> = emptyMap()): String =
        errorResponse(id, WireError(code, message, details))

    fun errorJson(error: WireError): Json.Obj = Json.obj(
        "code" to Json.str(error.code.wire),
        "message" to Json.str(error.message),
        "details" to Json.obj(error.details),
    )

    fun event(name: String, body: Json.Obj): String =
        Json.obj(
            "kind" to Json.str("event"),
            "event" to Json.str(name),
            "body" to body,
        ).encode()

    fun decode(text: String): Record {
        val value = try {
            Json.parse(text)
        } catch (e: JsonError) {
            throw RecordError(e.reason, e.message ?: "malformed JSON")
        }
        val obj = value as? Json.Obj ?: throw RecordError("INVALID_ENVELOPE", "record must be an object")
        val kind = (obj.fields["kind"] as? Json.Str)?.value
            ?: throw RecordError("MISSING_FIELD", "record has no kind")
        return when (kind) {
            "request" -> decodeRequest(obj)
            "response" -> decodeResponse(obj)
            "event" -> decodeEvent(obj)
            else -> throw RecordError("UNKNOWN_KIND", "unknown record kind '$kind'")
        }
    }

    private fun decodeRequest(obj: Json.Obj): Record.Request {
        val id = requireId(obj)
        val op = (obj.fields["op"] as? Json.Str)?.value
            ?: throw RecordError("MISSING_FIELD", "request has no op")
        if (op.isEmpty()) throw RecordError("INVALID_ENVELOPE", "request op is empty")
        val body = obj.fields["body"] as? Json.Obj
            ?: throw RecordError("MISSING_FIELD", "request has no body")
        return Record.Request(id, op, body)
    }

    private fun decodeResponse(obj: Json.Obj): Record.Response {
        val id = requireId(obj)
        val ok = (obj.fields["ok"] as? Json.Bool)?.value
            ?: throw RecordError("MISSING_FIELD", "response has no ok flag")
        if (ok) {
            val body = obj.fields["body"] as? Json.Obj
                ?: throw RecordError("MISSING_FIELD", "successful response has no body")
            return Record.Response(id, true, body, null)
        }
        val errorObj = obj.fields["error"] as? Json.Obj
            ?: throw RecordError("MISSING_FIELD", "failed response has no error")
        val code = (errorObj.fields["code"] as? Json.Str)?.value
            ?: throw RecordError("MISSING_FIELD", "error has no code")
        val message = (errorObj.fields["message"] as? Json.Str)?.value
        val details = errorObj.fields["details"] as? Json.Obj
        return Record.Response(id, false, null, ProtocolError(code, message, details))
    }

    private fun decodeEvent(obj: Json.Obj): Record.Event {
        val name = (obj.fields["event"] as? Json.Str)?.value
            ?: throw RecordError("MISSING_FIELD", "event has no name")
        if (name.isEmpty()) throw RecordError("INVALID_ENVELOPE", "event name is empty")
        val body = obj.fields["body"] as? Json.Obj
            ?: throw RecordError("MISSING_FIELD", "event has no body")
        return Record.Event(name, body)
    }

    private fun requireId(obj: Json.Obj): String {
        val id = (obj.fields["id"] as? Json.Str)?.value
            ?: throw RecordError("MISSING_FIELD", "record has no id")
        if (id.isEmpty()) throw RecordError("INVALID_ENVELOPE", "record id is empty")
        return id
    }

    /** True when [text] is a strict, readable envelope; used by conformance tests. */
    fun validate(text: String): RecordError? = try {
        decode(text)
        null
    } catch (e: RecordError) {
        e
    }

    fun validate(utf8: ByteArray): RecordError? = try {
        val value = Json.parse(utf8)
        decode(value.encode())
        null
    } catch (e: JsonError) {
        RecordError(e.reason, e.message ?: "malformed JSON")
    } catch (e: RecordError) {
        e
    }

    /** Encodes a request body built from a map. */
    fun body(fields: Map<String, Json>): Json.Obj = Json.obj(fields)
}
