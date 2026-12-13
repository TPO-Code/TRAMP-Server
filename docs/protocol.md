# TRAMP protocol specification

**Specification revision:** 0.1.0 (proposed initial contract)  
**Wire protocol:** 1.0 (proposed)  
**Canonical location:** `TRAMP-Server/docs/protocol.md`  
**Consumers:** TRAMP-Server, TRAMP-android, TRAMP-Desktop (C++ and Python)

TRAMP — Transport-independent Remote Android MIDI Proxy — provides shared, demand-driven access to native Android MIDI endpoints. It transports MIDI 1.0 byte streams and Universal MIDI Packets (UMP), including MIDI 1.0 and MIDI 2.0 messages. It does not interpret musical intent or model instruments.

This document is the normative proposed contract for the first implementation. MUST, MUST NOT, SHOULD and MAY express requirements, recommendations and options. No implementation or physical hardware support is claimed by this draft. Changes must be coordinated across the three repositories; client releases pin a revision of this specification. The two consumer applications are out of scope.

## 1. Architecture and invariants

```text
 Android application             Desktop application (C++ / Python)
        |                                      |
 TRAMP-android AAR                   TRAMP-Desktop library
        |                                      |
    Binder/AIDL                    TLS/TCP over Wi-Fi/LAN
        +-------------------+------------------+
                            |
                      TRAMP-Server
         discovery | identity | sessions | leases | routing
                            |
                  Android native MIDI APIs
                            |
                 USB / BLE MIDI / native endpoints
```

Physical MIDI transport and client-to-server transport are independent. Future desktop Bluetooth and USB adapters implement the same logical protocol; neither is implemented merely by defining it here. The initial desktop transport is Wi-Fi. The Android library uses local Binder IPC. Both enter the same server core. The Python API wraps the C++ implementation.

- A device object is a logical reference, not physical ownership. Listing devices, reading metadata and creating objects MUST NOT open hardware.
- Only an explicit access request, a read/subscription request or a write may acquire hardware. There is no auto-connect, preferred device, background hardware reconnect or instrument-specific routing.
- Multiple devices and multiple clients are supported. The server shares native ports, not client-owned device configurations.
- The application selects a device, port and appropriate MIDI format/protocol, then supplies MIDI data. The server preserves the format; it MUST NOT silently translate versions, alter channels or insert musical messages.
- Server availability, device availability, native port occupancy and client access are independent states.

## 2. Wire representation and transport bindings

### 2.1 Common envelope

Use UTF-8 JSON objects for the initial protocol, with binary MIDI bytes encoded as standard padded Base64 (RFC 4648, no whitespace) and UMP represented as arrays of unsigned 32-bit integer words. This is deliberately simple and language-neutral. A future binary encoding requires explicit negotiation and conformance tests, not an independent client dialect.

Each record is exactly one of:

```json
{"kind":"request","id":"17","op":"devices.list","body":{}}
{"kind":"response","id":"17","ok":true,"body":{"devices":[]}}
{"kind":"response","id":"17","ok":false,"error":{"code":"DEVICE_BUSY","message":"Input port occupied","details":{}}}
{"kind":"event","event":"device.changed","body":{}}
```

The empty event above illustrates the envelope only; actual events MUST contain the fields in section 8. Requests have unique nonempty string IDs within a connection (never reuse during that connection). Responses carry the corresponding ID and may arrive out of order. Events never carry request IDs and may arrive between responses. Every valid request receives exactly one terminal response while the connection survives. Error messages are diagnostic only; clients branch on codes.

All property names and enum values are case-sensitive. Unlisted required fields are not implied. Each operation defines its body; no body fields are required when the body is specified as `{}`. Additional optional fields may be ignored by older peers; unknown required capabilities/operations fail explicitly. Reject duplicate JSON keys, invalid UTF-8, invalid numeric ranges, invalid Base64 and non-object envelopes. Unknown event types may be ignored within a compatible minor version. Missing required fields yield `INVALID_REQUEST` if a response can be correlated, otherwise close the connection. All IDs are opaque strings, not native pointers. Nanosecond timestamps, revision numbers and sequence numbers are unsigned decimal strings (canonical: no leading zeros except `0`); avoid JSON floating-point precision loss. UMP words are JSON integers in [0, 4294967295]. Millisecond durations, counts and sizes are nonnegative JSON integers within advertised limits.

### 2.2 Network binding

Wi-Fi/LAN uses a reliable ordered TCP connection with TLS 1.3. Each record is framed as a four-byte unsigned big-endian byte length followed by that many UTF-8 bytes, excluding the header. No newline, compression or trailing delimiter. Default maximum frame size: 262144 bytes; zero or excessive lengths are fatal framing errors. Buffer partial reads and handle coalesced frames. Use TCP_NODELAY for interactive traffic. Serialize writes to the socket so records cannot interleave. Initial endpoint is an explicitly configured host and port (default TCP 43127, configurable); service discovery is optional and not part of v1.0. Network access is disabled until explicitly enabled. Use an explicitly selected LAN interface, not an unrestricted public listener by default.

### 2.3 Android binding

Expose a versioned AIDL service (interface name `ITrampService`; use the server project's agreed package namespace). The binding must provide `open(callback) -> connectionId`, `send(connectionId, byte[] utf8Record)` and `close(connectionId)`; callback `onRecord(byte[] utf8Record)` delivers responses/events asynchronously. Each byte array is a single JSON record without a length prefix. The callback is a Binder interface with one-way delivery; server dispatch and potentially blocking operations happen on workers. Calls are bound to the authorized caller UID and callback Binder identity. Register death recipients and release that connection on death. The connection ID is private to IPC, not a hardware identifier. AIDL definitions must be versioned and packaged with the Android library without depending on the server source tree. Both bindings enforce the same record size and semantics. Binder limits are shared across transactions: bound in-flight bytes, handle transaction failures as transport failures, and never send unbounded batches.

### 2.4 Authorization

Network clients authenticate using a high-entropy, revocable server-generated access token presented in `hello` inside TLS. Configure the phone's certificate SHA-256 fingerprint (or a normally trusted certificate with hostname verification) out of band; never accept an unverified TLS peer silently. Initial pairing may use the minimal service activity to display/copy connection details, fingerprint and token; no account service is needed. Tokens are stored securely, not logged, and not passed in URLs. Revocation closes affected live connections. A separate token per authorized client installation is recommended. Local IPC must verify the caller's UID and signing identity against explicit user authorization (or an equivalent Android-enforced authorization mechanism); same-signature callers may be preauthorized. Do not trust a client-supplied application name as identity. An exported Binder service must enforce authorization on every entry point. OS hardware permissions remain the server's responsibility. Reject unauthorized clients before discovery or MIDI access. No auth bypass in production; simulations remain isolated and explicitly enabled.

## 3. Negotiation, server identity and connection lifecycle

`hello` MUST be the first request on each authenticated/establishing connection. No other request may be processed until successful negotiation. The network token is mandatory on the network binding and absent on local IPC.

Request body:

```json
{"versions":[{"major":1,"minor":0}],"client_name":"Example client","formats":["midi1_bytes","ump"],"token":"<network token only>"}
```

Response body:

```json
{
  "version":{"major":1,"minor":0},
  "server_id":"server-example",
  "epoch":"boot-example",
  "connection_id":"connection-example",
  "formats":["midi1_bytes","ump"],
  "capabilities":{"scheduled_write":true,"snapshot":false,"device_watch":true,"simulated_backend":false},
  "limits":{"frame_bytes":262144,"chunk_bytes":65536,"write_bytes":4194304,"read_queue_bytes":1048576,"read_queue_records":4096,"max_handles":128,"max_pending_requests":64,"max_writes_per_connection":16,"max_staging_bytes":8388608,"max_schedule_ahead_ms":30000},
  "timers":{"heartbeat_ms":2000,"connection_idle_ms":10000,"read_lease_ms":10000,"write_idle_ms":3000,"acquire_timeout_ms":5000,"staging_idle_ms":5000,"staging_max_ms":30000}
}
```

The example is normative for default limits/timers, but IDs and runtime capabilities are illustrative. The server MAY configure lower/higher resource limits within supported transport bounds; advertise effective values. Both client libraries MUST support both formats. The server advertises formats actually exposed by the platform/backend; lack of UMP on a particular Android version is not a protocol failure. A client cannot write a format the target endpoint does not support. `server_id` persists across ordinary service restarts; `epoch` changes whenever server session state is lost. Reset/reinstallation may produce a new server ID. Saved device references are `(server_id, device_id)`, not connection IDs. Select the highest mutually supported version; unsupported major/minor combinations fail `VERSION_MISMATCH`. Major versions may break compatibility; minor versions are additive and negotiated. Client library and application release versions are separate from wire versions.

A successful connection is a distinct session. Handles, leases, streams and write IDs belong exclusively to it and are invalid after closure or epoch change. Multiple application processes or connections are independent. Closing the client connection cancels its resources, never those of other clients. The server enforces resource bounds per connection and a documented global budget (including connection count); exhaustion returns `RESOURCE_LIMIT`. Heartbeats do not grant access. No automatic replay or session resurrection. A later explicit/demand operation may establish a new authorized server connection and recreate logical handles, after verifying the saved server identity; it MUST NOT reopen unrelated hardware or replay old MIDI writes.

## 4. Discovery and metadata

`devices.list` body `{}` returns `{"revision":"42","devices":[DeviceInfo,...]}`. It returns the current discovery cache, including previously known entries and current native endpoints. The registry must be bounded so that a full list fits the negotiated frame limit; if a full result cannot fit, return `RESOURCE_LIMIT` rather than silently truncating it. A future negotiated pagination capability may relax this bound. It MUST NOT open devices. `devices.scan` body `{"duration_ms":3000}` requests a bounded native discovery pass (maximum 10000 ms); response `{"scan_id":"..."}` means accepted. `scan.finished` reports completion/status. The cache can be populated by native callbacks and bounded BLE scans even without client requests, subject to OS permissions; no connecting during discovery. `device.get` body `{"device_id":"..."}` returns `{"device":DeviceInfo}`; unknown ID returns `UNKNOWN_DEVICE`. The service must not fabricate a hardware identity on the basis of a name. BLE scan absence is not proof of physical absence; mark uncertainty and freshness. Unavailable known devices remain selectable in application configuration.

Example `DeviceInfo` (illustrative, not measured hardware):

```json
{
  "id":"device-example",
  "name":"MIDI endpoint",
  "identity_stability":"persistent",
  "availability":"available",
  "native_connection":"unknown",
  "tramp_open":false,
  "last_seen_ns":"12345678900",
  "metadata_state":"complete",
  "revision":"42",
  "transport":"bluetooth_le",
  "format":"midi1_bytes",
  "default_protocol":"midi1",
  "active_protocol":"unknown",
  "native_protocol_code":null,
  "ports":[
    {"id":"in0","direction":"input","number":0,"name":null,"availability":"available","occupancy":"unknown","tramp_leases":0},
    {"id":"out0","direction":"output","number":0,"name":null,"availability":"available","occupancy":"unknown","tramp_leases":0}
  ]
}
```

Fields shown are required except `transport`, which is optional informational metadata. `name`, `last_seen_ns`, `native_protocol_code`, and `ports` may be null if unknown (empty ports means known to have none). `identity_stability`: `persistent`, `ephemeral`, `uncertain`; `availability`: `available`, `unavailable`, `unknown`; `native_connection`: `connected`, `disconnected`, `unknown`; `metadata_state`: `complete`, `partial`, `stale`; `format`: `midi1_bytes`, `ump`, `unknown`; protocol values: `midi1`, `midi2`, `unknown`. Preserve native protocol details through `native_protocol_code` and optional descriptive fields; a default protocol is not proof of active negotiated protocol. Byte-stream format implies MIDI 1.0 encoding; UMP alone does not imply MIDI 2.0. Unknown BLE port/format metadata can be refreshed only after an explicit access request. A client can request a metadata probe via `handle.probe` (section 5), not as an implicit discovery action.

Port direction is DEVICE-relative: `input` means the application writes to the instrument; `output` means the application reads from it. Port identifiers are opaque and unique within an endpoint, stable where the platform permits. Never renumber or silently retarget a saved port if its identity becomes ambiguous. `occupancy`: `free`, `tramp`, `external`, `shared`, `unknown`; `shared` applies to simultaneous native output readers. Do not claim to know an external app's identity. Status is advisory; native open is authoritative. `tramp_leases` counts server claims for that port, not all Android readers. `native_connection` is populated only where meaningful platform evidence exists. `tramp_open` reflects an actual server-held native device handle. `revision` is monotonically increasing within an epoch; `last_seen_ns` is server MIDI-clock observation time (section 9). No separate `known` boolean: membership of the registry means known.

Native USB identity uses reliable device identifiers (e.g. vendor/product and serial where available), Bluetooth uses stable address/bond identity where available. Transient Android MIDI IDs and USB enumeration paths are not durable identity. If reliable identity is unavailable, expose ephemeral or uncertain identities and require application/user selection again as appropriate. Never merge separate byte-stream/UMP endpoints merely because they share a name or physical housing. A WIDI adapter is one exposed native endpoint, not a set of inferred downstream instruments.

Android discovery uses `MidiManager` and device/status callbacks; transport-aware enumeration and default protocol metadata are available on supported Android versions. Unconnected BLE MIDI peripherals may require BLE scanning; open with `openBluetoothDevice` only on demand. Keep native API specifics inside the server. Real metadata may be incomplete before connection and hardware/OS capabilities must be reported honestly.

## 5. Logical handles and port leases

### 5.1 Operations

The client library's `device(id)` creates a local object without hardware access; it may defer server registration until first use. Server registration is also hardware-free. Bodies below list mandatory fields unless marked optional; all handle-scoped operations require a live handle in the current connection.

| Operation | Request body | Successful response body |
|---|---|---|
| `handle.open` | `device_id` | `handle_id`, `device` |
| `handle.status` | `handle_id` | `device`, `leases` (array of LeaseInfo) |
| `handle.probe` | `handle_id` | `device` |
| `lease.acquire` | `handle_id`, `port_ids` (nonempty array) | `leases` |
| `lease.release` | `handle_id`, optional `port_ids` (omitted = all) | `{}` |
| `handle.close` | `handle_id` | `{}` |
| `heartbeat` | `read_lease_ids` (array, may be empty) | `leases` (renewed), `expired_lease_ids` (array) |
| `connection.close` | `{}` | `{}` followed by transport close |

`handle.probe` explicitly authorizes a bounded native open to refresh unknown metadata without claiming ports. Release the native device immediately afterwards unless other accesses need it. It is not called by `handle.open`, `handle.status` or `devices.list`. `lease.acquire` obtains the specified ports atomically for that handle: if any acquisition fails, release only resources newly acquired by this operation, leave previous leases intact, and report the failing port. Repeated acquisition of an already-held port returns the existing lease and renews it. The caller uses discovered port IDs; the server does not guess a default. A successful acquisition can return refreshed metadata via subsequent status or events. `lease.release` terminates selected streams, discards their queued receive data and cancels pending writes for those ports. `handle.close` releases everything for that handle; duplicate release/close is harmless while the connection survives (bounded tombstones or equivalent nonreused handle IDs). A closed local object is terminal; a disconnected open object is reusable. `connection.close` is best effort when the peer fails; death detection and deadlines bound server cleanup.

LeaseInfo:

```json
{"lease_id":"lease-example","handle_id":"handle-example","port_id":"in0","direction":"input","state":"active","remaining_ms":3000}
```

`state` is `active`, `expired`, `lost`, or `released`; status may omit terminal leases once events have been emitted. `remaining_ms` is a snapshot relative to server lease time, not a client-side deadline. Each handle has at most one active lease per port. Multiple handles, including within one connection, may hold distinct leases on the same port. Each lease has an independent lifetime.

### 5.2 Native ownership

Open the native device when the first required operation runs. For each input port, the server acquires a single native writer and shares it across authorized TRAMP writers. For each output port, a single native receiver fans out to all TRAMP readers. Read-only access MUST NOT acquire input ports. A failed native input open due to external occupation returns `DEVICE_BUSY`; read access may remain possible. Never steal native ports. Serialize native open/close, writes and ownership transitions per endpoint/port. Release the native port as soon as its last lease and legitimate in-flight operation end; release the device after all ports and probes finish. An idle writer must relinquish the native input even if listeners remain active.

### 5.3 Expiry and recovery

Default idle write lease: 3 seconds after explicit acquisition or successful accepted write, measured with a server monotonic lease clock that accounts for suspend (Android elapsed realtime). General heartbeats, discovery, status, staging data and incoming events do not renew write leases. A bounded accepted pending write retains the required port until it completes, is cancelled, or reaches its deadline; then release if the idle deadline has passed. Default read lease: 10 seconds; explicit read/acquisition or heartbeats listing that live read lease renew it. A library sends heartbeats every 2 seconds for active readers, including while waiting silently for input. A listening stream remains active only while the application has explicitly started it and not stopped/closed it. No keepalive for unused device objects is needed. A connection heartbeat (empty read list permitted) or valid request refreshes the 10-second connection idle timeout; outgoing events do not. A library may maintain a live server connection with empty heartbeats while the application retains it; this never acquires or renews idle hardware leases. On process death or transport loss release immediately where possible; otherwise expire. Expiry processing runs independently of client calls, with cleanup promptly on wake if suspended.

When access has expired, a subsequent explicit `lease.acquire`, `read.start`, `write.send` or `write.commit` attempts reacquisition for only the relevant port. If busy or unavailable, return that error. Do not automatically reopen a native device in response to its reappearance, or silently restore a lost read stream. A new read request may start a new stream with a fresh sequence. On native removal, error or protocol/port identity change, invalidate affected leases, streams and pending writes, emit changes, and release resources. Logical handles survive unless explicitly closed; server restart invalidates server handle IDs, not the application's saved device reference. An operation on a stale server ID is rejected, not retargeted.

## 6. Reading MIDI

`read.start` body `{ "handle_id":"...", "port_id":"..." }` acquires/renews the required output lease and creates a stream; response `{"stream_id":"...","lease":LeaseInfo,"format":"midi1_bytes"}`. One stream per handle/port; repeated start returns existing live stream. Response MUST precede events for the newly created stream. `read.stop` body `{"stream_id":"..."}` ends the stream and releases its read lease (idempotent for already stopped IDs in this session); response `{}`. `lease.release` and handle/connection close also stop affected streams. Explicit `lease.acquire` on an output may reserve it but does not start receiving until `read.start`.

Native receive callbacks enqueue data without blocking on clients. Each stream has independent delivery, ordered by sequence beginning at `1`. `midi.data` body:

```json
{"stream_id":"stream-example","sequence":"1","timestamp_ns":"12345678900","format":"midi1_bytes","bytes":"kDxk"}
```

UMP data uses `words` in place of `bytes`, e.g. `[546323556]` represents word `0x20903C64` (MIDI 1.0 channel voice carried in UMP). A MIDI 2.0 two-word note-on example is `[1083194368,4294901760]` (`0x40903C00`, `0xFFFF0000`). No translation between byte-stream MIDI and UMP by the protocol. Preserve received byte-stream bytes, including running status, interleaved real-time bytes and SysEx fragments. A data record is a chunk, not necessarily a whole MIDI 1.0 message. Preserve callback timestamps; if split due to size, retain timestamp on all pieces and preserve order. UMP data records contain complete packets (multiple packets permitted), preserving word order; reassemble split native callbacks as needed. Use the normative UMP message-type size table, not assumptions that all packets are one or two words. Unknown/reserved packet content is not rewritten. Native byte order conversion to numeric words belongs to the Android backend and MUST be verified against the platform contract. `timestamp_ns` may be null if native timing is unspecified (never invent an actual event time).

A stream starts at the current live data position, not at the start of the instrument's history. A byte-stream reader may initially receive a continuation of running status or SysEx. Do not invent missing bytes; a decoding client must resynchronise when possible. The library exposes raw chunks regardless of parser state. Per-client queue default is 1 MiB or 4096 records, whichever comes first; cap each data chunk to the negotiated chunk size. On overflow, terminate the affected stream, emit `stream.ended` with `BUFFER_OVERFLOW` and last sequence, and release its read lease. Never silently drop bytes or pretend a stream is continuous. Prior delivered data remains valid; undelivered data may be lost. The client library also enforces its own bounded queues and reports overflow to the application, stopping the affected server stream. If control events cannot be delivered in bounded time, close the connection. Other streams/clients are unaffected where possible.

Public `read(port, timeout, max_items)` consumes the handle's local receive queue, implicitly starting the stream if necessary. A timeout with no events is an empty result, not a device failure; distinguish from terminal stream error. `subscribe(port, callback)` uses the same underlying stream and exposes ordered events asynchronously. Each subscription has its own bounded local delivery queue; callbacks never execute under internal locks or on the network receive thread. A polling reader and callbacks must not consume one another's data; local fan-out is independent. Stop the server stream when the last active read consumer is explicitly stopped, disconnected or closed; a library may keep a polling reader active between polls until the application calls stop/disconnect. Document these lifetimes. A channel filter, if offered, is a client-side interpretation convenience, not a server transport constraint.

## 7. Writing MIDI

Writes are transactions on exactly one input port. Each transaction contains an ordered native-format byte sequence or UMP word sequence. Support complete MIDI messages, variable-length SysEx, real-time data, system messages, and multi-packet UMP. No channel/value-only API. `write(messages)` in a client library is a convenience that stages and commits these transactions. Small writes can use `write.send` directly to avoid extra round trips.

### 7.1 Operations and payload

| Operation | Request body | Success body |
|---|---|---|
| `write.send` | `handle_id`, `port_id`, `format`, `bytes` or `words`, `at_ns` (nullable) | `write_id`, `state` (`accepted`) |
| `write.begin` | `handle_id`, `port_id`, `format`, `total_bytes`, `at_ns` (nullable) | `write_id` |
| `write.chunk` | `write_id`, `offset_bytes`, `bytes` or `words` | `received_bytes` |
| `write.commit` | `write_id` | `write_id`, `state` (`accepted`) |
| `write.cancel` | `write_id` | `state` |
| `write.status` | `write_id` | `write_id`, `state`, `error` (nullable) |

`write.send` is logically begin+chunk+commit, limited to the negotiated chunk size. `bytes` and `words` are mutually exclusive. `at_ns:null` means immediate; non-null uses the server MIDI clock. Example immediate note-on:

```json
{"kind":"request","id":"21","op":"write.send","body":{"handle_id":"handle-example","port_id":"in0","format":"midi1_bytes","bytes":"kDxk","at_ns":null}}
```

`total_bytes` counts decoded MIDI bytes or 4 times UMP word count, not JSON size; positive, maximum advertised `write_bytes`. Chunk offsets are contiguous from zero, and UMP offsets/sizes are multiples of four. Chunks are nonempty, bounded, and may divide logical MIDI messages or multiword packets during staging; validate only the complete transaction at commit. A chunk offset mismatch or format mismatch invalidates the staged transaction. Staging is memory-bounded (or bounded temporary storage), expires after 5 seconds without progress or 30 seconds total, and MUST NOT open or retain hardware. `write.commit` requires the complete declared size, validates framing, acquires/reacquires the required input port, and queues atomically or returns a definite error before accepting. Duplicate commit for an already accepted ID returns existing acceptance/state without retransmission. IDs are never reused within the connection. Do not retry `write.send` after an uncertain response; request IDs are correlation identifiers, not cross-connection idempotency tokens.

### 7.2 Integrity, sharing and limits

For byte streams, every transaction MUST be independently interpretable at its start and end: channel running status can be used within the transaction after an explicit status byte; no dependency on prior writers or previous transactions; SysEx must be complete (`F0` to `F7`) within a transaction; real-time bytes may occur at their legal positions. Validate framing and lengths before acceptance, not musical meaning or manufacturer payload. A real-time-only transaction is valid. Do not silently expand running status or modify bytes. Libraries can explicitly assemble complete messages/transactions for callers that need streaming convenience. For UMP, each transaction must contain complete packets according to the UMP size table. Preserve every word. For multi-packet transfers with shared addressing/continuation state (e.g. SysEx7/SysEx8), require complete sequences within a single transaction, or a series reserved as one bounded exclusive transaction; v1.0 requires the former. Validate transfer boundaries using the relevant MIDI/UMP definitions; do not interpret proprietary payloads. Applications must coordinate higher-level multi-transaction conversations such as MIDI-CI exchanges if they could interfere. TRAMP does not implement MIDI-CI on their behalf.

Serialize native writes by transaction per input port; no interleaving between transactions, including during fragmented native API calls. Preserve per-handle/per-port acceptance order (reject a scheduled write that would require overtaking an earlier accepted transaction from the same handle). Competing eligible writes use due time then server acceptance order; a currently submitting transaction cannot be preempted. Native write fragmentation MUST preserve MIDI stream and UMP packet framing. Native failures after partial submission invalidate the affected writing resource and report uncertainty; do not inject an unsolicited reset. Different applications can still interfere semantically through notes, channels, controller values, SysEx or protocol negotiations. Do not arbitrate musical intent. Large transactions can delay real-time data; this is a shared software proxy, not a hard-real-time guarantee. Advertised finite limits bound memory and contention. Transfers above the maximum receive `RESOURCE_LIMIT`, not truncation; raising limits or adding a negotiated streaming transfer extension requires coordinated testing.

### 7.3 Acceptance, cancellation and delivery

States: `staging`, `accepted`, `submitting`, `submitted`, `cancelled`, `failed`, `uncertain`. `accepted` means validated, resource acquired and queued; it is NOT physical delivery. Emit `write.completed` exactly once for each accepted write that reaches a terminal state while the connection survives; response to acceptance precedes its completion event. `submitted` means the full transaction was successfully handed to native MIDI, not that the instrument acted on it. `failed` means definitely no native submission. `uncertain` means partial or possibly complete submission with no definitive outcome. An error before acceptance must not submit data. `write.cancel` returns `cancelled` when cancellation precedes submission, or the existing state when already terminal; if `submitting`, return `submitting` with optional `cancellation_uncertain:true` and do not promise physical cancellation (final completion may subsequently report `submitted` or `uncertain`). Release/expiry/disconnect cancels queued work where possible, not already handed-off data. In-flight calls have bounded deadlines; if native API hangs, isolate and retire the affected resource without allowing overlapping native writers. Report limitations if the OS cannot close it promptly. Never flush a shared port indiscriminately or send automatic all-notes-off on behalf of a lost client.

Retain terminal write status for 60 seconds or until a documented per-connection history limit (default 4096) requires eviction, whichever comes first; after eviction return `UNKNOWN_WRITE`, which is not proof that nothing was sent. A lost response, connection loss after transmission, or server restart may make delivery unknowable; libraries MUST surface `WRITE_UNCERTAIN` and MUST NOT automatically retry. Distinguish definite local rejection before transmission. Applications that need acknowledgements from the instrument implement their own MIDI exchanges.

## 8. Events, ordering and consistency

Event bodies:

| Event | Required body fields |
|---|---|
| `device.changed` | `revision`, `device` (full DeviceInfo) |
| `device.removed` | `revision`, `device_id` (registry removal, not simple unavailability) |
| `scan.finished` | `scan_id`, `ok`, `error` (nullable) |
| `lease.ended` | `lease_id`, `handle_id`, `port_id`, `reason` (error code or `RELEASED`) |
| `midi.data` | fields in section 6 |
| `stream.ended` | `stream_id`, `last_sequence` (`0` if no data), `reason` (error code or `RELEASED`) |
| `write.completed` | `write_id`, `state`, `error` (nullable) |
| `server.stopping` | `reason` (diagnostic string) |

Device notifications are enabled for every negotiated connection. Device revisions are global to a server epoch; take a list snapshot at a specific revision, buffer events during enumeration, apply changes newer than that snapshot, and ignore obsolete revisions. Device events must be emitted in increasing revision order per connection; gaps caused by explicitly coalesced full-state updates require a fresh `devices.list` (simplest v1.0 implementation sends each revision without coalescing). A device becoming unavailable remains in the known list, with changed status. Stream sequences are independent and contiguous until stream termination; no ordering guarantee between different devices/ports or independent streams. A terminal stream event means no further data for that stream. Lease termination and stream termination may appear in either order; clients handle both idempotently. Control responses/events must not be starved by bulk data. Bound outbound queues and disconnect peers that cannot consume control messages. Do not report dropped MIDI as success. A disconnect is an implicit terminal failure for all remaining streams and pending requests; the libraries must notify consumers even without a final event.

## 9. Clocks and scheduling

MIDI timestamps are server-local monotonic nanoseconds using Android's `System.nanoTime()` timebase as used by native MIDI. They are valid only within the current server epoch. Never interpret them as Unix time, UTC or the desktop's monotonic time. Lease/connection expiry uses the separate suspend-aware monotonic lease clock; timestamps from the two clocks MUST NOT be subtracted or compared.

`clock.sync` request `{"client_send_ns":"..."}`; response `{"client_send_ns":"...","server_receive_ns":"...","server_send_ns":"..."}`. The client records its own monotonic receive time. Estimate server-minus-client offset as `((server_receive - client_send) + (server_send - client_receive))/2`, round-trip network/IPC delay as `(client_receive - client_send) - (server_send - server_receive)`. Repeat and prefer low-delay samples; report estimated uncertainty (at least half observed delay, with drift allowance), not guaranteed accuracy. Re-sync after transport changes, server epoch changes, suspend/resume or stale samples. A library offering local-clock scheduling MUST convert explicitly and reject unsynchronised requests. Raw server timestamps remain accessible. Direct server-clock scheduling is allowed if the application already has a valid epoch/timebase. `at_ns:null` is always valid for immediate writes. Past timestamps are rejected with `TIME_IN_PAST` at acceptance; maximum future horizon defaults to 30 seconds. If scheduled operation capability is false or a specific native endpoint cannot support the required timing, return `UNSUPPORTED_OPERATION`. No silent conversion of scheduled requests to immediate writes.

For v1.0, schedule transactions on the server with a bounded per-port queue; submit when due, using native timestamp support where appropriate and without submitting so far in advance that cancellation/lease semantics become misleading. All bytes/packets in one transaction share one scheduling target; a sequence with distinct times is separate transactions. Queuing, OS scheduling, transport latency, long transactions and hardware can introduce jitter; execution is best effort, not sample accurate. A transaction accepted for a future time that becomes late is submitted as soon as possible while still within its bounded execution deadline; otherwise fail before submission. Default execution deadline: due time (or acceptance for immediate writes) + 5 seconds. Report observed submission time/lateness as optional completion metadata. Pending operations retain their native writer until completion/deadline. On server shutdown or epoch change all pending work is cancelled where possible, with uncertainty preserved.

## 10. Error model

Errors are `{ "code":"...", "message":"...", "details":{} }`. Details may include device/port/handle IDs, failing field and diagnostic context; never credentials or raw sensitive MIDI data. Optional retry hints are advisory, never authorization for automatic write replay.

| Code | Meaning |
|---|---|
| `INVALID_REQUEST` | Missing/invalid field, malformed operation body or invalid handle use |
| `VERSION_MISMATCH` | No mutually supported protocol revision |
| `UNAUTHORIZED` | Client identity/token not authorized |
| `PERMISSION_DENIED` | Required Android/system permission missing or denied |
| `UNKNOWN_DEVICE` / `UNKNOWN_PORT` | Identifier not known in its scope |
| `DEVICE_UNAVAILABLE` | Known endpoint not accessible or has disappeared |
| `DEVICE_BUSY` | Required native port occupied outside TRAMP or cannot be acquired because it is in use |
| `STALE_SESSION` | Invalid connection/epoch/handle or expired staged operation |
| `LEASE_EXPIRED` | Lease no longer active (normal demand reacquisition may still succeed) |
| `UNSUPPORTED_FORMAT` | Format unavailable or incompatible with endpoint |
| `UNSUPPORTED_OPERATION` | Unknown operation or unsupported capability |
| `METADATA_UNKNOWN` | Operation requires metadata not yet reliably available |
| `MALFORMED_MIDI` | Invalid/incomplete MIDI framing or inconsistent UMP packet/transfer boundary |
| `BUFFER_OVERFLOW` | Receive continuity lost due to bounded buffers |
| `RESOURCE_LIMIT` | Request exceeds resource/size/capacity limits |
| `TIME_IN_PAST` | Scheduled time already passed at acceptance |
| `SCHEDULE_RANGE` | Timestamp exceeds horizon or violates per-handle ordering |
| `UNKNOWN_WRITE` | Write ID absent/evicted; no inference of delivery |
| `TIMEOUT` | Definite timeout before completion, with no uncertain native write |
| `CANCELLED` | Operation definitely cancelled before native submission |
| `NATIVE_FAILURE` | Native error with known outcome |
| `WRITE_UNCERTAIN` | Write may have reached native MIDI partly or fully |
| `DISCONNECTED` | Server/device/stream connection terminated |
| `TRANSPORT_FAILURE` | Client transport or IPC failure (library-generated when appropriate) |
| `SERVICE_UNAVAILABLE` | TRAMP service not reachable/started (library-generated when appropriate) |
| `INTERNAL_ERROR` | Unexpected server failure, known not to have submitted a write; otherwise use uncertainty |

Failures in multi-resource acquire identify the failed port; native status alone is not sufficient to distinguish busy vs unavailable or permission failure. Do not guess ownership when the platform cannot establish it. Errors after an accepted write use the completion event/state, not a second response. Generic transport errors do not override possible write uncertainty. Return unknown optional fields explicitly where required, not fabricated defaults.

## 11. Public library contract

Names are semantic, not mandatory spelling in each language. The client connection and each device handle have deterministic close semantics. C++ uses RAII, Kotlin uses Closeable or equivalent and suspend/callback APIs, Python uses explicit close/context managers over the C++ implementation. Closing must be idempotent and bounded; destructors must not throw or block indefinitely. Native code handles GIL release/reacquisition for Python. No Android main-thread blocking.

```text
client.connect(server_configuration)
client.devices()                         # discover/cache only
client.scan(duration)                    # optional explicit discovery pass
client.watch_devices(callback)
client.device(device_id)                 # logical object; no physical open

device.metadata() / device.status()
device.probe()                           # explicit native metadata-only open
device.connect(port_ids)                 # acquire selected access
device.read(output_port, timeout, max_items)
device.subscribe(output_port, callback)
device.stop_read(output_port)
device.write(input_port, payload, at=None)
device.disconnect(port_ids=None)         # release, object remains usable
device.close()                          # terminal
client.close()
```

Applications inspect the endpoint format/protocol and adapt; payload types distinguish `MidiBytes` and `UmpWords`, not generic channel/value tuples. A write returns an acceptance receipt with a way to observe terminal outcome or wait explicitly; it must not equate a successful method return with physical delivery. Each read returns format, port/endpoint, timestamp, sequence and raw payload. Library objects may expose convenient message builders/parsers separately, but raw access must always remain available. Libraries own IPC/network details, clock conversion, heartbeat and error mapping. Saved device selection, MIDI version-specific application behaviour, instrument configuration and interpretation remain with the consumer.

`snapshot()` is deliberately not a mandatory v1.0 operation. Advertise `snapshot:false`; an attempted snapshot returns `UNSUPPORTED_OPERATION`. A future negotiated capability may expose observed MIDI state with observation timestamp, coverage, unknown and stale fields, and discontinuity tracking. It must never masquerade as the actual instrument's complete state. No hidden state polling or implicit SysEx queries.

## 12. Conformance and implementation order

1. Agree this revision and publish it in the server repository. Pin it in both clients. Establish shared JSON/framing fixtures, metadata and error schema tests, and wire conformance tests.
2. Implement the server core with a deterministic simulated backend, fake lease/MIDI clocks, explicit simulated endpoint metadata and controllable occupancy/disconnect/failure injection. The simulation is disabled in production by default. Implement native USB/BLE/UMP backend with runtime capability gating. Do not block core tests on hardware.
3. Implement Binder and TLS/TCP bindings, then Android and C++ clients, then Python bindings. Run integration tests against the same simulated server. Do not modify the two consumer projects until the contract works.
4. Verify real Android/WIDI hardware when available, including identity across reconnects, screen-off lifecycle, native permissions, native port contention and actual timing. Validate UMP using a real UMP endpoint when available; simulation is not hardware verification. Desktop Bluetooth/USB adapters are later work.

Required conformance cases:

- Fragment/coalesce TCP frames; reject oversized/zero frames and malformed JSON; validate Binder record parity, version negotiation and unauthorized callers.
- Discovery/list/status/handle-open never acquire native MIDI. Probe is explicit and bounded. Multiple endpoint identities, unknown metadata, reappearance and ambiguous IDs; no automatic opening or reconnection.
- Read-only access never opens input. Two writers share exactly one native input. External writer contention returns busy without stealing; final writer releases despite remaining readers. Concurrent acquire/release/expiry and all-or-nothing rollback.
- Heartbeat keeps a silent active listener alive but idle write lease expires; next demand reacquires only needed port. Process death, lost network, shutdown, restart and close release resources. Closed handles are terminal.
- Two independent readers receive the same byte sequence. Slow-reader overflow terminates only its stream; no silent corruption. Byte-stream running status, interleaved real-time, long and fragmented SysEx, system common messages, UMP 32/64/96/128-bit framing, MIDI 1.0 in UMP and actual MIDI 2.0 payloads; preserve native words/bytes and ordering. Reject incomplete transactions; concurrent writes never interleave.
- Golden data: Base64 `kDxk` decodes to `90 3C 64`; UMP word `0x20903C64` is decimal `546323556`; two-word MIDI 2.0 example `0x40903C00 0xFFFF0000` is `[1083194368,4294901760]`. TCP record length equals the UTF-8 byte count (not character count). Test non-ASCII device names and nanosecond values beyond JavaScript's safe integer range.
- Scheduled write acceptance, same-port ordering, cancellation before submission, partial native error, lost acknowledgement and no replay, clock offset/drift and stale epoch. Staging does not claim ports; staging/size/queue limits and expired IDs are enforced.
- Kotlin/C++/Python semantic parity, callback isolation, deterministic close, Python GIL behaviour, build/install independently of sibling repos.

## 13. Decisions and open verification

The following are proposed implementation defaults rather than previously agreed user requirements: JSON/Base64/UMP integer encoding, TLS/TCP and port 43127, the Binder binding shape, explicit token/certificate and local authorization setup, numerical limits/lease times, atomic bounded write transactions, server-clock scheduling and disabling snapshot in v1.0. Review these before freezing protocol 1.0. These defaults intentionally favour simple implementation and correct resource ownership. Adjust through a coordinated specification revision, not ad hoc in an individual repository.

Platform references (implementation must verify against the actual target Android API level and MIDI specifications):

- Android MIDI overview: https://developer.android.com/reference/android/media/midi/package-summary
- Native enumeration/transport APIs: https://developer.android.com/reference/android/media/midi/MidiManager
- Native metadata and default protocol: https://developer.android.com/reference/android/media/midi/MidiDeviceInfo
- Native port ownership: https://developer.android.com/reference/android/media/midi/MidiDevice
- Native status: https://developer.android.com/reference/android/media/midi/MidiDeviceStatus
- Native timestamps: https://developer.android.com/reference/android/media/midi/MidiInputPort
- BLE permissions: https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
- MIDI 1.0 messages: https://midi.org/summary-of-midi-1-0-messages
- UMP and MIDI 2.0 specification: https://midi.org/universal-midi-packet-ump-and-midi-2-0-protocol-specification

No hardware test results are asserted. Native callback framing, UMP endianness, BLE identity stability, OS-level scheduling/foreground service behaviour and actual contention must be verified on the target devices.
