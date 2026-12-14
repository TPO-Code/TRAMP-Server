# TRAMP conformance fixtures

These fixtures encode the TRAMP protocol specification revision **0.2.0** (wire protocol
**1.0**) and are the shared contract exercised by all three repositories:

| Repository | How the fixtures are used |
| --- | --- |
| `TRAMP-Server` | Kotlin unit tests for the JSON/envelope codec, framing, negotiation, MIDI 1.0 and UMP validation, leases and scheduling. |
| `TRAMP-android` | Kotlin unit tests for the client-side protocol codec, negotiation, metadata parsing, MIDI/UMP validation and timing rules. |
| `TRAMP-Desktop` | C++ unit tests for the same codec and validators, and Python tests through the pybind11 module. |

The copy in this directory is canonical. Each client repository vendors a byte-identical
copy under `conformance/`, because released libraries must not depend on a sibling source
tree. To change the contract, change it here, update all three copies in the same change set,
and record the change in `docs/protocol.md` §14.

## Common file shape

Every fixture file is a JSON object:

```json
{
  "fixture": "encoding",
  "spec_revision": "0.2.0",
  "cases": [ { "name": "unique-in-file", "...": "case fields" } ]
}
```

Tests must require `spec_revision` to equal the revision they claim to support, so a stale
copy fails loudly rather than silently testing an older contract.

Byte strings are lowercase hex without separators. Payloads that the protocol carries as
Base64 are given as Base64 in the same form the wire uses (RFC 4648, padded, no whitespace).
UMP words are JSON integers. Nanosecond values are decimal strings.

## `encoding.json`

`kind` selects the check:

| `kind` | Fields | Meaning |
| --- | --- | --- |
| `base64_decode` | `input`, `valid`, `bytes_hex` or `reason` | Decode Base64 to bytes; reject non-canonical input. |
| `base64_encode` | `bytes_hex`, `output` | Encode bytes to canonical padded Base64. |
| `ump_word` | `hex`, `decimal` | A UMP word is the same 32-bit value in hex and decimal form. |
| `uint_string` | `value`, `canonical` | Unsigned decimal string form; non-canonical forms are rejected. |
| `utf8` | `text`, `utf8_hex` | UTF-8 encoding is used verbatim, without escaping on the wire. |
| `frame_length` | `record`, `length` | A TCP frame length is the UTF-8 byte count of the record. |

## `framing.json`

`kind` is `stream`:

| Fields | Meaning |
| --- | --- |
| `frames_hex` | Complete length-prefixed frames, in order, as they appear on the TCP stream. |
| `fragments_hex` | Alternative segmentation of the same stream; a reader may observe any segmentation. |
| `records` | The exact record strings a conforming reader must produce, in order. |
| `valid` | `false` marks a stream that must be rejected. |
| `reason` | `ZERO_LENGTH`, `OVERSIZED`, `TRUNCATED` (incomplete: only valid when the stream ends). |

## `negotiation.json`

Cases carry `client_versions`, `server_versions` (arrays of `[major, minor]`), and either
`selected` (`[major, minor]` or `null`) or `error` (`VERSION_MISMATCH`). Every implementation
must select the greatest element of the intersection of the two sets.

## `envelope.json`

`kind` is `record` with `valid` and either `record` (JSON text) or `record_hex` (when the
bytes are not valid UTF-8). Invalid cases carry `reason`: `MALFORMED_JSON`, `DUPLICATE_KEY`,
`INVALID_UTF8`, `NON_INTEGER_NUMBER`, `INVALID_ENVELOPE`, `MISSING_FIELD`, `UNKNOWN_KIND`.

## `metadata.json`

Cases carry a `device` object (a `DeviceInfo` document). `expect` names properties a parser
must reproduce exactly (`availability`, `format`, `default_protocol`, `simulated`, port
count, port directions). `valid` is false for documents that must be rejected.

## `leases.json` and `timing.json`

Declarative timing tables. `now_ns` and event times are server-clock nanoseconds as strings.
`expected` is either `accept` or an error code. Lease cases name the timers under test, so a
test can configure the implementation with those values and then assert the outcome.

## `errors.json`

`codes` lists every error code of the specification with a canonical envelope in which it
appears. Tests require the catalogue to match the implementation's error enum exactly, so an
added or removed code is a deliberate contract change.

## `midi1.json`

`kind` is `transaction`. `hex` is a complete write transaction (one or more messages).
`valid` plus `reason` (`EMPTY`, `DATA_WITHOUT_STATUS`, `INCOMPLETE_MESSAGE`,
`SYSEX_UNTERMINATED`, `UNEXPECTED_EOX`, `UNDEFINED_STATUS`) define the verdict. `notes`
describes the musical or structural intent; it is documentation, not machine-readable.

## `ump.json`

`kind` is `transaction`. `words` is a complete transaction; `message_type` and `size_words`
describe the first packet. `valid` plus `reason` (`EMPTY`, `TRUNCATED_PACKET`,
`RESERVED_MESSAGE_TYPE`, `SYSEX_SEQUENCE`) define the verdict.

## Adding a case

Add the case here, add or update the corresponding test in every repository, and verify all
three test suites pass before recording the change in the specification.
