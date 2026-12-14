# TRAMP protocol specification

**Specification revision:** 0.6.0 (adds persistent hardware identity, identity-scoped resolution and remembered-device state — see §14.3)
**Wire protocol:** 1.0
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
    Binder/AIDL              TLS/TCP  |  Bluetooth RFCOMM  |  USB accessory
        +-------------------+------------------+-------------------+
                            |
                      TRAMP-Server
         discovery | identity | sessions | leases | routing
                            |
                  Android native MIDI APIs
                            |
                 USB / BLE MIDI / native endpoints
```

Physical MIDI transport and client-to-server transport are independent. Remote desktop transports are Wi-Fi/LAN (TLS/TCP), Bluetooth Classic RFCOMM and USB (Android Open Accessory), all defined in §2; they enter the same server core and differ only in link framing and platform integration. The Android library uses local Binder IPC. The Python API wraps the C++ implementation.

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

The normal remote workflow is **interactive on-device authorisation** (§2.9): an unknown client asks for access, the operator approves or denies the request on the phone, and the server issues a persistent client credential that the client stores and reuses. Remote clients MAY still present a high-entropy, revocable server-generated access token in `hello` (§3) for headless integrations, automated diagnostics and compatibility, and MAY present a persistent client credential issued earlier. Manual tokens are never part of a normal client application's connection workflow.

The phone's TLS certificate SHA-256 fingerprint remains available for pinning out of band, and an explicitly configured fingerprint is always honoured, but a client is not required to ask the operator for it: interactive authorisation binds the approval to the certificate the client actually observed (§2.9), which establishes trust without manual fingerprint entry. Never accept an unverified TLS peer silently. Tokens and client keys are stored securely, not logged, and not passed in URLs. Revocation closes affected live connections. A separate credential per authorized client installation is recommended. Local IPC must verify the caller's UID and signing identity against explicit user authorization (or an equivalent Android-enforced authorization mechanism); same-signature callers may be preauthorized. Do not trust a client-supplied application name as identity. An exported Binder service must enforce authorization on every entry point. Unknown local callers that declare `dev.tramp.permission.USE_TRAMP` are offered an on-device Allow/Deny notification and confirmation screen; `open` continues to fail with `UNAUTHORIZED` until approved. Local decisions are persisted by package and signing certificate, with denial/revocation suppressing automatic re-prompts. The server settings expose local grants for revocation, which closes the affected client's connections. No remote token or credential is required for local IPC. OS hardware permissions remain the server's responsibility. Reject unauthorized clients before discovery or MIDI access. No auth bypass in production; simulations remain isolated and explicitly enabled.

Authorization is a property of the *client identity*, not of the transport. Every remote transport (network, Bluetooth, USB) requires the same application-level credential; Bluetooth pairing, USB attachment or network reachability MUST NOT grant TRAMP access by itself. Once a client is authorised, the server MAY issue a persistent credential:

- The credential is a pair `client_id` (opaque, stable) and `client_key` (32 random bytes, Base64). The server stores only a SHA-256 hash of the key and compares it in constant time.
- A credential is issued only in response to an authorised `hello` that requests enrolment (`auth.enrol = true`). It is returned once, in the welcome (`client_credential`), and never repeated on later connections.
- A client presents the credential on later connections with `auth.method = "client_key"`, so routine reconnections, application restarts and phone reboots need no repeated token entry or re-authorisation.
- The server records the transports and link identities a client has used (for example a Bluetooth device address) for diagnostics and optional binding. Bindings are advisory by default: the credential remains valid from a new transport. A server MAY require a binding; it then rejects a credential presented from a different identity with `UNAUTHORIZED`.
- Revoking a trusted client destroys its credential immediately and closes that client's live connections. Revocation does not affect other clients.
- Credentials are per client installation. They are not derived from, and do not expose, the access token or the server's TLS key.

### 2.5 Bluetooth binding (RFCOMM)

Bluetooth Classic RFCOMM carries the same records as §2.2 over a reliable ordered stream. The server registers one SDP service record whose service class is the project UUID `6b1d2f8a-3c47-4d15-9a7e-2f0c5b8e4d31`, with the RFCOMM channel chosen by the platform. Clients discover the service and its channel with SDP; they MUST NOT require a manually configured channel number, a virtual serial device or privileged helper commands.

The RFCOMM link MUST use an authenticated and encrypted Bluetooth link (the platform's secure RFCOMM socket). Link-level encryption protects the channel, but authentication and authorisation are still made by the application protocol: `hello` MUST carry a valid token or client credential (§2.4), and pairing alone MUST NOT authorise a client. Framing inside RFCOMM is identical to §2.2: four-byte unsigned big-endian length followed by one UTF-8 JSON record. RFCOMM may fragment or coalesce records arbitrarily; clients and servers buffer accordingly. The server accepts multiple simultaneous RFCOMM sessions where the platform permits; each is an independent session in the shared core.

The server restores the listener automatically when the adapter becomes available again, and releases sockets and sessions when Bluetooth is turned off or the service stops. A client-side connection attempt has a bounded timeout and is cancellable.

### 2.6 USB binding (Android Open Accessory)

The native USB transport uses Android Open Accessory (AOA) v1/v2. The desktop host performs the AOA handshake on the attached device: `ACCESSORY_GET_PROTOCOL` (51), `ACCESSORY_SEND_STRING` (52) for manufacturer, model, description and version (and a URI under AOA v2), then `ACCESSORY_START` (53). The device re-enumerates as an accessory (Google VID `0x18D1`, product `0x2D00`, or `0x2D01` when audio is supported) and exposes two bulk endpoints. Android delivers the accessory attach to the server application, which asks the user to allow access the first time; the grant is then remembered by the platform for that accessory.

Records on the accessory bulk pipe use the §2.2 framing. AOA requires no ADB, no developer mode, no network and no root on the desktop; a narrowly scoped udev rule granting the desktop user access to the TRAMP accessory device is the only installation-time permission. Cable detach terminates the session and releases its resources; reconnection creates a new session with the same server identity and requires no repeated authorisation once a client credential exists.

USB *networking* (tethering) is a different transport and MUST NOT be presented as native USB support. When offered, it carries §2.2 TLS/TCP over the private link and is reported to clients as a network transport.

USB roles are independent: acting as an accessory toward a desktop host (device role) and reading a USB MIDI instrument (host role) need opposite roles and may be impossible simultaneously through a hub. TRAMP supports whichever combinations the hardware permits and MUST NOT claim simultaneous operation without evidence.

### 2.7 Transport equivalence

Every remote transport feeds the same core: registry and revisions, logical handles, read/write leases, shared subscriptions, immediate and scheduled writes, staging, limits, errors and status events are identical regardless of transport. `hello` reports the transport (`transport.kind` is `network`, `bluetooth` or `usb`). Lease arbitration is global: a Bluetooth client holding an input-port write lease prevents a network or USB client from acquiring a conflicting lease (`DEVICE_BUSY`), and shared readers on one port fan out identically to all of them. Closing one transport's session releases only that session. Transports may run simultaneously.

### 2.8 Network server discovery (DNS-SD over mDNS)

The network binding advertises one DNS-SD service of type `_tramp._tcp` on the local link while, and only while, its TLS/TCP listener is enabled, bound and operational. The service instance name should contain the human-readable server name; clients MUST NOT treat the instance name as an identity. The SRV record carries the listener's port. The platform resolves the SRV target to the interface addresses on which the service is reachable.

TXT records:

| Key | Required | Meaning |
|---|---|---|
| `sid` | yes | The stable `server_id` from `hello` (§3). This is the server's own claim until verified by `hello`. |
| `name` | yes | Human-readable server name, UTF-8, at most 63 bytes. |
| `ver` | yes | Comma-separated supported wire versions, highest first, e.g. `1.0`. |
| `fp` | network binding | Lowercase hex SHA-256 of the server certificate's DER encoding, when TLS is used with certificate pinning. |
| `proto` | no | Always `tramp` when present. Reserved for future compatible protocol families. |

DNS-SD TXT values are hints, never proof of authenticity. They MUST NOT contain access tokens, client keys or any other credential. A client verifies the TLS certificate fingerprint (or performs normal certificate and hostname verification) while establishing the connection and confirms `server_id` in the welcome. A `sid` in an advertisement is not trusted until that confirmation succeeds, and a mismatched `server_id` terminates the connection without submitting a stored credential.

The advertisement is withdrawn when the listener stops, is rebound or loses its address, and is re-created when the address or port changes. A client treats a withdrawn service as no longer currently advertised; it does not infer that the server identity no longer exists.

Advertisement is optional. Explicit endpoint configuration remains valid and is the fallback for networks that filter multicast or do not run DNS-SD. Discovery never opens a connection and never authenticates.

### 2.9 Interactive authorisation

Interactive authorisation replaces manual credential entry in normal client applications. It runs on the connection the client wants to use: no second connection, no restart of the attempt and no value typed on the desktop.

The client sends `hello` with `auth.method = "authorize"`:

```json
{"method":"authorize",
 "client_name":"TRAMP Inspector",
 "client_host":"fedora-workstation",
 "client_version":"0.3.0",
 "challenge":"<base64 32 random bytes>"}
```

`client_name` and `client_host` are client-supplied labels. They are displayed as claims and are never treated as identity. `challenge` is fresh random data per attempt and is required.

The server holds the `hello` request open, registers a pending authorisation request bound to that specific connection, and sends one `auth.pending` event:

```json
{"event":"auth.pending","body":{
  "pending_id":"pending-example",
  "expires_ns":"120000000000",
  "server_id":"server-example",
  "server_name":"Studio phone",
  "verification_code":"482913",
  "channel_binding":"<lowercase hex SHA-256 of the server certificate DER>",
  "transport":{"kind":"network","identity":"192.168.43.2","secure":true}
}}
```

The connection remains **unauthorised**: only `auth.cancel` and `connection.close` are accepted, no device is enumerated, no resource is acquired and no MIDI is transmitted. The `hello` request still receives exactly one terminal response:

- approval (an established session), carrying the welcome fields of §3 plus the issued `client_credential`;
- `UNAUTHORIZED` with `details.reason` = `DENIED` when the operator denies the request;
- `UNAUTHORIZED` with `details.reason` = `APPROVAL_EXPIRED` when the request times out;
- `UNAUTHORIZED` with `details.reason` = `APPROVAL_CANCELLED` when the client sent `auth.cancel` (the server then closes the connection);
- `RESOURCE_LIMIT` with `details.reason` = `TOO_MANY_PENDING` when the server's bounded pending-request budget is exhausted.

**Verification code and channel binding.** `verification_code` is the first six decimal digits of `SHA-256(channel_binding_bytes || challenge_bytes || pending_id_bytes)`, zero-padded. The client MUST compute the same value. On the network transport `channel_binding` MUST be the SHA-256 of the certificate the client actually observed; a client MUST abort the attempt with `IDENTITY_MISMATCH` when the advertised binding differs, before displaying an approval code or sending any credential. This binds the approval the operator gives on the phone to the exact server identity the client reached, so a machine in the middle cannot have its own certificate approved. Because the binding is cryptographic, comparing the printed code is optional reassurance rather than a required step; client libraries nevertheless expose it so both ends can be compared.

On Bluetooth and USB the link itself already authenticates the peer (an encrypted, paired RFCOMM link; an accessory the phone has admitted). There `channel_binding` is the ASCII string `tramp-server:<server_id>` and the verification code identifies the pending request rather than proving the link.

**Approval UI and states.** The server presents the request through a notification with Allow and Deny actions while the service runs, and MUST make an activity-based confirmation reachable when the platform suppresses notification actions (locked device, notification permission withheld, or a notification the operator dismissed). The request shows the client-supplied application name and host, the transport and its verified link identity, and the verification code, with client-supplied labels visually distinguished from verified facts.

A pending request has exactly one terminal state: `approved`, `denied`, `expired` or `cancelled`.

- Requests expire after `timers.authorisation_ms` (default 120000, bounded to [30000, 600000]).
- Closing the connection, sending `auth.cancel`, or the operator dismissing the request cancels it.
- At most `limits.max_pending_authorisations` (default 3) requests are pending at once, and a request from the same transport identity and client label replaces the earlier one instead of creating a second notification. Re-requesting within `timers.authorisation_reask_ms` (default 5000) reuses the existing notification. A denied identity is not offered again for `timers.authorisation_cooldown_ms` (default 30000).
- Approving issues a credential exactly as §2.4 describes and records the client in the server's trusted-client store; the connection continues without renegotiation.

`auth.cancel` request body `{"pending_id":"pending-example"}` is answered `{}` and then the connection is closed. A request without a matching pending id is `INVALID_REQUEST`.

### 2.10 Identification probe

A client MAY identify an endpoint without authenticating it, and without enumerating anything, by sending `hello` with `auth.method = "identify"`. The server answers with a single successful response containing `version`, `server_id`, `server_name`, `transport` and `capabilities`, marks the connection identified and closes it without accepting any further request. `identify` never authorises a session, never returns a credential and never exposes the device registry. A server MUST bound the rate of identification probes per source and MAY close connections that exceed it.

This probe exists so that a discovered candidate address (for example a network gateway) can be confirmed to be a TRAMP server before it is offered to the operator as an endpoint.

### 2.11 Bounded gateway probing

Some Android configurations do not deliver DNS-SD advertisements over the phone's own hotspot interface. Clients therefore supplement mDNS with a bounded TRAMP-specific probe of the interface's default gateway.

- Candidates are limited to the default gateway of each multicast-capable IPv4 interface, at most four addresses, at the configured port and at the ports previously recorded for trusted servers.
- Each candidate gets one TLS connection and one `identify` request with a short deadline (default 1500 ms).
- A candidate that does not answer as a TRAMP server is not added to the discovered set, is not retried during that enumeration, and is not assumed to be a phone.
- The resulting endpoint is `unverified`: it is listed, associated with the server id it reported only as a claim (§11.2), and gains trust only through a successful interactive authorisation or an existing trusted-server record.
- Probing never scans a subnet, never sweeps a port range, never sends credentials and never opens MIDI resources.

## 3. Negotiation, server identity and connection lifecycle

`hello` MUST be the first request on each authenticated/establishing connection. No other request may be processed until successful negotiation. A remote transport requires a token or an issued client credential; local IPC authenticates the caller through Android and carries neither.

Request body:

```json
{"versions":[{"major":1,"minor":0}],"client_name":"Example client","formats":["midi1_bytes","ump"],
 "auth":{"method":"token","token":"<access token>","enrol":true}}
```

`auth` is required on remote transports and absent on local IPC. Four methods exist:

- `{"method":"authorize","client_name":"...","client_host":"...","challenge":"<base64 32 bytes>"}` — interactive authorisation (§2.9). The response is deferred until the operator decides.
- `{"method":"client_key","client_id":"client-...","client_key":"<base64 key>"}` — reconnection with a credential issued earlier (§2.4).
- `{"method":"token","token":"<access token>","enrol":<bool>}` — legacy first authorisation for headless use. `enrol` defaults to `false`; when `true` the server issues a persistent credential in the welcome.
- `{"method":"identify"}` — identification probe only (§2.10); the connection is closed after the response.

For compatibility, a top-level `"token":"<access token>"` field is equivalent to `{"method":"token","enrol":false}`. `auth` and `token` MUST NOT both be present. Clients MUST NOT send credentials on a connection whose peer identity they have not verified (network: pinned certificate fingerprint; Bluetooth: the paired, discovered device; USB: the accessory device).

Response body:

```json
{
  "version":{"major":1,"minor":0},
  "server_id":"server-example",
  "server_name":"Studio phone",
  "epoch":"boot-example",
  "connection_id":"connection-example",
  "formats":["midi1_bytes","ump"],
  "transport":{"kind":"bluetooth","identity":"AA:BB:CC:DD:EE:FF","secure":true},
  "client_credential":{"client_id":"client-example","client_key":"<base64 32 bytes>"},
  "capabilities":{"scheduled_write":true,"snapshot":false,"device_watch":true,"simulated_backend":false,"transports":["network","bluetooth","usb"]},
  "limits":{"frame_bytes":262144,"chunk_bytes":65536,"write_bytes":4194304,"read_queue_bytes":1048576,"read_queue_records":4096,"max_handles":128,"max_pending_requests":64,"max_writes_per_connection":16,"max_staging_bytes":8388608,"max_schedule_ahead_ms":30000,"max_pending_authorisations":3},
  "timers":{"heartbeat_ms":2000,"connection_idle_ms":10000,"read_lease_ms":10000,"write_idle_ms":3000,"acquire_timeout_ms":5000,"staging_idle_ms":5000,"staging_max_ms":30000,"authorisation_ms":120000,"authorisation_reask_ms":5000,"authorisation_cooldown_ms":30000}
}
```

`transport` reports the link this session was established over: `kind` is `network`, `bluetooth` or `usb`; `identity` is the platform link identity when the server knows it (a Bluetooth address, a USB accessory identity, or absent for network); and `secure` states whether the link is confidentiality-protected (TLS, or an authenticated and encrypted Bluetooth link). `server_name` is the human-readable name the operator configured; it is optional in revision 0.4.0 for older servers, is not identity, and may change. `client_credential` appears **only** when this `hello` enrolled the client (§2.4); the client MUST store it securely and never log it. `capabilities.transports` lists the remote transports currently enabled and is advisory.

The example is normative for default limits/timers, but IDs and runtime capabilities are illustrative. The server MAY configure lower/higher resource limits within supported transport bounds; advertise effective values. Both client libraries MUST support both formats. The server advertises formats actually exposed by the platform/backend; lack of UMP on a particular Android version is not a protocol failure. A client cannot write a format the target endpoint does not support. `server_id` persists across ordinary service restarts; `epoch` changes whenever server session state is lost. Reset/reinstallation may produce a new server ID. Saved device references are `(server_id, device_id)`, not connection IDs. Select the highest mutually supported version; unsupported major/minor combinations fail `VERSION_MISMATCH`. Major versions may break compatibility; minor versions are additive and negotiated. Client library and application release versions are separate from wire versions.

A successful connection is a distinct session. Handles, leases, streams and write IDs belong exclusively to it and are invalid after closure or epoch change. Multiple application processes or connections are independent. Closing the client connection cancels its resources, never those of other clients. The server enforces resource bounds per connection and a documented global budget (including connection count); exhaustion returns `RESOURCE_LIMIT`. Heartbeats do not grant access. No automatic replay or session resurrection. A later explicit/demand operation may establish a new authorized server connection and recreate logical handles, after verifying the saved server identity; it MUST NOT reopen unrelated hardware or replay old MIDI writes.

Every client library exposes a public connection lifecycle to its application, covering: an attempt beginning, a connection and authentication succeeding, an attempt failing, an established connection being lost unexpectedly, an explicit close, and an explicit reconnection attempt succeeding or failing. Each notification carries the connection state, the transport kind, the verified `server_id` when known, the `epoch` when known, and a structured reason code and diagnostic message for a failure or termination. Reason codes use the §10 catalogue; `RELEASED` denotes an explicit close. A reconnection that succeeds is reported as a new `Connected` state, not as the same session, and never replays writes.

A library maintains liveness independently of MIDI traffic. It sends `heartbeat` at the negotiated `heartbeat_ms` interval and treats a transport closure, a framing/protocol failure, or a heartbeat that receives no response within `min(heartbeat_ms, connection_idle_ms)` as an unexpected loss. With the default timers (2000 ms each) loss is therefore detected within approximately four seconds even when no MIDI data flows. Applications MUST NOT need to poll a boolean connection property. Detection is bounded, not instant: a silent network partition may take up to that bound to surface.

Callbacks run on a documented library thread, never on the transport receive thread and never while an internal lock is held. A subscription is owned by the client: closing it stops delivery, and destroying the client terminates all callbacks. Delivering a terminal state must not be allowed to re-enter an operation on the same client from inside the callback in a way that deadlocks; libraries document whether terminal callbacks may call `close()`.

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

### 4.1 Persistent hardware identity, endpoints and resolution

Revision 0.6.0 separates three concepts that earlier revisions conflated:

- **Persistent hardware identity** — a stable reference derived from reliable hardware information. It survives USB reconnection, application restarts and phone reboots. It is *not* an endpoint.
- **Current endpoint** — one currently reachable native MIDI endpoint. Its server identifier (`DeviceInfo.id`) is scoped to the endpoint, not to the hardware, and may change whenever the platform assigns a new native id.
- **Active resources** — handles, leases, streams and native ports. They are acquired only by explicit client demand and are never restored from persisted state.

An endpoint carries an `identity` object:

```json
"identity": {
  "key": "usb:0499:160f",
  "scope": "model",
  "stable": true,
  "vendor_id": 1177,
  "product_id": 5647,
  "serial_present": false,
  "manufacturer": "Yamaha Corporation",
  "model": "Digital Piano",
  "collision": false
}
```

`key` is the opaque persistent identity. All fields except `key`, `scope` and `stable` are optional. `scope` is one of:

| Scope | Meaning |
|---|---|
| `serial` | A serial number the hardware actually advertises. Identifies one physical unit. |
| `model` | Model-level identity from stable hardware descriptors (USB vendor/product). Several simultaneous physical units may share it. |
| `bluetooth` | Stable Bluetooth device identity (bonded or advertised link address). |
| `virtual` | A platform virtual endpoint with a stable own identifier. |
| `endpoint` | No reliable hardware identity is available. The key is only valid for the current endpoint and MUST NOT be persisted. |

USB identities are canonical lower-case hexadecimal:

```text
usb:<vendor-id>:<product-id>:<opaque-serial-token>   # when a usable serial exists
usb:<vendor-id>:<product-id>                          # model scope otherwise
usb:0499:160f                                         # Yamaha P-45 (no USB serial)
```

The serial token is a truncated digest of the advertised serial, not the raw value, so the identity does not expose a hardware serial number. Implementations MUST derive it deterministically from the serial alone. When the platform reports a serial number that is obviously unusable (empty, all zeroes, a repeated placeholder or the USB descriptor's default string) it is treated as absent.

Identity rules:

- Android MIDI device ids, ALSA device numbers, USB bus addresses, enumeration paths and TRAMP connection ids MUST NOT appear in a persistent key.
- Manufacturer/product strings, device version and port descriptors are supporting metadata, never identity evidence.
- A `model`-scoped identity is stable but is **not** proof of individual physical-unit identity. Replacing one P-45 with another identical P-45 resolves to the same identity; that is intended.
- `stable:false` identities are current-connection only. The server MUST NOT persist them and MUST prune them as soon as their endpoint disappears.
- If two simultaneously available endpoints advertise the same serial, the identity record reports `collision:true`. The endpoints stay independent and are never merged; identity resolution never auto-selects one of them.
- A shared identity MUST NOT merge different native formats, interfaces or independently addressable ports. Byte-stream and UMP endpoints of one instrument share the identity but remain distinct endpoints.

### 4.2 Identity record operations

The server keeps a bounded, persistent set of identity records. A record remembers hardware identity and descriptive metadata; it never remembers availability, handles, streams or leases.

`devices.identities` body `{}` returns the identity records at the current revision:

```json
{"revision":"42","identities":[
  {"key":"usb:0499:160f","scope":"model","stable":true,"remembered":true,
   "name":"Digital Piano","manufacturer":"Yamaha Corporation","model":"Digital Piano",
   "vendor_id":1177,"product_id":5647,"serial_present":false,"collision":false,
   "last_seen_ns":"12345678900","endpoint_ids":["endpoint-example"],"available_endpoints":1}
]}
```

`endpoint_ids` lists only currently available endpoints. `available_endpoints` is their count and is `0` for a remembered device that is not connected. `remembered:true` means the record persists until explicitly forgotten; `remembered:false` records are temporary discovery observations retained under the documented bound (§14.3) and pruned least-recently-seen first.

`devices.resolve` body:

```json
{"identity_key":"usb:0499:160f","format":"midi1_bytes","require_input":true,"require_output":true}
```

`format`, `require_input` and `require_output` are optional filters; `midi1_bytes` and `ump` are the only valid formats. The response never opens hardware:

```json
{"identity_key":"usb:0499:160f","state":"resolved",
 "endpoint":{DeviceInfo},"endpoints":[{DeviceInfo}]}
```

`state` is `resolved` when exactly one currently available endpoint matches, `ambiguous` when several match (all are listed and the caller must choose), and `unavailable` when none match (`endpoint` is `null`). Unknown identities return `UNKNOWN_DEVICE`.

`devices.remember` body `{"identity_key":"..."}` marks a record as explicitly remembered and answers `{}`. `devices.forget` body `{"identity_key":"..."}` removes the record and answers `{}`; a device that is currently connected is re-recorded as an unremembered observation by the next discovery callback. Both operations require a live endpoint or an existing record.

`handle.open` accepts exactly one of `device_id` (an endpoint) or `identity_key` plus optional `format`, `require_input` and `require_output`. Identity-scoped open resolves exactly as `devices.resolve` does and fails `DEVICE_UNAVAILABLE` or `DEVICE_AMBIGUOUS` rather than choosing an endpoint. A handle is always bound to the endpoint that was resolved when it was opened; a later identity resolution never retargets it.

Discovery and identity reconciliation MUST NOT acquire client MIDI ports, open a USB connection, claim a USB interface, or change native MIDI ownership. Android requires a BLE MIDI peripheral to be registered with `MidiManager.openBluetoothDevice()` and the returned `MidiDevice` to stay alive before it appears in Android's MIDI subsystem; the server MAY hold that registration handle independently of client leases, without opening input/output ports or granting any client access.

Android discovery uses `MidiManager` and device/status callbacks, adapter/ACL events and a filtered low-power BLE scan for the standard MIDI service UUID; transport-aware enumeration and default protocol metadata are available on supported Android versions. Confirmed BLE MIDI peripherals are registered through `openBluetoothDevice()` and their registration handles are retained while the server runs, independent of client connections and port leases. Keep native API specifics inside the server. Real metadata may be incomplete before connection and hardware/OS capabilities must be reported honestly.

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
| `identity.changed` | `revision`, `identity` (full identity record as §4.2) |
| `identity.removed` | `revision`, `identity_key` (forgotten or pruned) |
| `scan.finished` | `scan_id`, `ok`, `error` (nullable) |
| `lease.ended` | `lease_id`, `handle_id`, `port_id`, `reason` (error code or `RELEASED`) |
| `midi.data` | fields in section 6 |
| `stream.ended` | `stream_id`, `last_sequence` (`0` if no data), `reason` (error code or `RELEASED`) |
| `write.completed` | `write_id`, `state`, `error` (nullable) |
| `server.stopping` | `reason` (diagnostic string) |

Device notifications are enabled for every negotiated connection. Device revisions are global to a server epoch; take a list snapshot at a specific revision, buffer events during enumeration, apply changes newer than that snapshot, and ignore obsolete revisions. Device events must be emitted in increasing revision order per connection; gaps caused by explicitly coalesced full-state updates require a fresh `devices.list` (simplest v1.0 implementation sends each revision without coalescing). A device becoming unavailable remains in the known list, with changed status. Stream sequences are independent and contiguous until stream termination; no ordering guarantee between different devices/ports or independent streams. A terminal stream event means no further data for that stream. Lease termination and stream termination may appear in either order; clients handle both idempotently. Control responses/events must not be starved by bulk data. Bound outbound queues and disconnect peers that cannot consume control messages. Do not report dropped MIDI as success. A disconnect is an implicit terminal failure for all remaining streams and pending requests; the libraries must notify consumers even without a final event.

A client library exposes a complete device lifecycle rather than only "device changed". Applications receive:

- device discovered (first observation in this connection's snapshot or a later event);
- device removed from the registry (`device.removed`, distinct from becoming unavailable);
- device availability changed;
- device metadata changed (name, identity stability, native format, protocol information, transport description);
- physical/native connection status changed (`native_connection`);
- port set or port metadata changed;
- port ownership, TRAMP access or native occupancy changed (`tramp_open`, `tramp_leases`, `occupancy`).

The initial enumeration and the event subscription are one atomic operation from the application's point of view: a library returns a snapshot at a revision together with an already-registered subscription, and every later event is either newer than that revision or is ignored as already represented. No event between enumeration and subscription may be lost. A library MAY deliver the snapshot as one notification followed by individual events.

Existing logical device objects remain valid when a device disappears. Metadata calls continue to return the last known metadata where that is honest, and operations fail with `DEVICE_UNAVAILABLE`, `UNKNOWN_DEVICE` or `DEVICE_BUSY` as appropriate until the device reappears and a later operation succeeds. A reappearance does not silently reopen hardware or restore a lost read stream. Watchers receive the removal and a later discovery event.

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
| `DEVICE_AMBIGUOUS` | A persistent identity currently resolves to several endpoints; choose one explicitly |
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
client.identities()                      # persistent records; no physical open
client.watch_identities(callback)
client.resolve(identity_key, filters)    # resolved | ambiguous | unavailable
client.instrument(identity_key)          # logical, identity-scoped; no physical open
client.remember(identity_key)
client.forget(identity_key)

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

### 11.1 Persistent client credentials and trusted servers

Each client library provides a reusable trusted-server store. Its contract:

- Records are keyed by the verified `server_id`, never by an IP address, Bluetooth address, USB serial, certificate fingerprint or display name. One record holds the persistent credential issued by §2.4 and zero or more transport endpoints known to reach that server, with enough detail to reconnect over each transport (network host/port and pinned fingerprint; Bluetooth address; USB accessory serial/identifiers).
- A credential is used only after the transport has verified the server's link identity: the pinned TLS certificate, the paired and SDP-advertised Bluetooth peer, or the attached accessory. If the welcome's `server_id` differs from the record's identity, the client MUST close the connection, MUST NOT retry with the same credential, and reports an identity mismatch. A stored credential is never sent to an unverified endpoint.
- After a successful token authorisation with enrolment, the library saves the issued credential without application involvement. After any successful connection it records or refreshes the endpoint used for that verified server. The normal workflow is: discover, choose a server and transport, enrol on first use, then reconnect automatically with the stored credential.
- Credentials are transport-independent. A credential issued over network may be presented over Bluetooth or USB to the same verified server, subject to the link security of that transport. Enrolment is never required per transport, and no transport security requirement (TLS verification, authenticated/encrypted Bluetooth, accessory authorisation) is weakened.
- Storage is user-private: a per-user directory, files readable only by that user, directory traversal not required, and atomic replacement so a crash cannot leave a truncated credential file. A configurable directory and namespace let applications isolate their records. Concurrent writers merge under an exclusive lock; a reader never observes a partially written document.
- Missing storage is an ordinary empty store. Corrupt or unreadable storage produces a clear local error that contains no credential material. The library does not silently overwrite a corrupt store; an explicit forget/clear operation removes it.
- An explicit forget operation removes the locally remembered record. Invalid, expired or revoked credentials surface the server's `UNAUTHORIZED` reason (`UNKNOWN_CLIENT`, `BAD_CLIENT_KEY`, `REVOKED`) to the application, which may request a token and enrol again; the library does not silently delete or rewrite the record on that failure.
- Tokens, client keys and credential material never appear in logs, discovery TXT records, exception messages, ordinary diagnostics or the device registry. Credential fields may be redacted as `"<redacted>"`.

"Remembering" a server never implies connecting to it. No stored credential causes a background or automatic connection.

### 11.2 Unified server discovery model

Discovery is separate from connection and authentication and never opens a connection, claims a MIDI device or submits a credential. The public model represents a server by its stable identity and one or more transport endpoints:

```text
DiscoveredServer
  server_id            stable identity when known, otherwise empty
  name                 advertised human-readable name (a hint, not identity)
  identity             verified | unverified
  endpoints[]          transport, connection details, availability, security/permission state
  formats, versions    advertised capabilities (hints)
```

An endpoint is `network` (host, port, certificate fingerprint), `bluetooth` (address and discovered RFCOMM channel) or `usb` (accessory serial and USB identifiers). USB endpoints additionally report whether the device is already in accessory mode, whether TRAMP compatibility is confirmed or merely possible, and whether access is blocked by permissions or another user.

Matching a display name, IP address, Bluetooth address or USB identifier does NOT establish a shared server identity. A server id claimed in an mDNS TXT record is unverified until `hello` confirms it. A library may group endpoints under one server when the identity is established by successful verification: a stored trusted-server record provides that evidence for later sessions, and a live successful connection provides it immediately. Endpoints whose identity is not established are represented as unverified, either alone or grouped only with other endpoints of the same transport instance. They are reconciled with the verified server after a successful connection.

The discovery API provides a bounded snapshot enumeration and a subscription delivering: initial snapshot, server discovered, server updated (address/port/name/endpoint changes) and server removed (no longer advertised through any known transport). Cancellation stops browsing promptly. Manual endpoint entry remains supported.

USB discovery enumerates attached accessories and candidate hosts without initiating an AOA transition, detaching interfaces, interrupting ADB, or changing the USB configuration. AOA mode changes occur only as part of an explicit connection request. A read-only AOA protocol query may be used to classify a candidate, and permission/busy failures are reported rather than bypassed.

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
- Two independent readers receive the same byte sequence. Slow-reader overflow terminates only its stream; no silent corruption. Byte-stream running status, interleaved real-time, long and fragmented SysEx, system common messages, UMP 32/64/128-bit framing (the only UMP packet sizes), MIDI 1.0 in UMP and actual MIDI 2.0 payloads; preserve native words/bytes and ordering. Reject incomplete transactions; concurrent writes never interleave.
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

## 14. Revision history and revision 0.2.0 clarifications

| Revision | Wire protocol | Status |
|---|---|---|
| 0.1.0 | 1.0 (proposed) | Superseded proposal; retained for history. |
| 0.2.0 | 1.0 | First implemented contract. TRAMP-Server, TRAMP-android and TRAMP-Desktop implement and test revision 0.2.0. |
| 0.3.0 | 1.0 | Adds Bluetooth and USB bindings and persistent client identities; wire-compatible with 0.2.0. |
| 0.4.0 | 1.0 | Adds mDNS server discovery, complete device/connection lifecycle contracts and trusted-server storage requirements; wire-compatible with 0.2.0 and 0.3.0. |
| 0.5.0 | 1.0 | Adds interactive on-device authorisation (§2.9), the identification probe (§2.10), bounded gateway discovery (§2.11) and authoritative pending/approved/denied/expired/cancelled authorisation states; wire-compatible with 0.2.0–0.4.0. |
| 0.6.0 | 1.0 | Adds persistent hardware identity, identity records, identity-scoped resolution and remembered-device semantics (§4.1–4.2, §14.3); wire-compatible with 1.0. |

Revision 0.2.0 makes no wire-incompatible change. Every item below is either an internal-inconsistency fix, a resolution of an ambiguity that two independent implementations could otherwise resolve differently, or an additive optional field that an older peer may ignore. Wire protocol remains 1.0, and `hello` continues to offer `(1,0)`.

The clarifications are normative. Where they refine text in §1–§13, the refinement wins; nothing else in those sections changes.

1. **Version selection.** A version is a `(major, minor)` pair ordered by major then minor. Minor versions are additive, so a client offering `(major, m)` can speak every `(major, m')` with `m' ≤ m`. A server version is selectable when the client offers the same major with an equal or greater minor; the greatest selectable server version wins. Revision 0.2.0 servers support exactly `{(1,0)}`, so every client that offers major 1 is compatible. No selectable version fails `VERSION_MISMATCH` before any other request is processed. A client MUST offer every major version it can speak and the highest minor it implements; the server never guesses an unoffered version.
2. **JSON number discipline.** Numbers are integers only where the schema says integer. Fractional notation (`1.0`), exponent notation (`1e3`), `NaN`/`Infinity`, and out-of-range values are invalid. Nanosecond timestamps, revisions and sequence numbers are unsigned decimal strings (no leading zeros). UMP words are JSON integers in [0, 4294967295]. No record contains a JSON string where a number is specified, or the reverse.
3. **Frame accounting.** `limits.frame_bytes` counts UTF-8 bytes of one record, excluding the four-byte length header. Base64 expands binary payloads by 4/3; `limits.chunk_bytes` is measured in decoded payload bytes. An implementation MUST refuse to emit a record that would exceed `frame_bytes` and reports `RESOURCE_LIMIT` instead of splitting a record. Inbound zero or oversized frames remain fatal framing errors.
4. **`midi.data` payload exclusivity.** Exactly one of `bytes` (base64, `format: midi1_bytes`) and `words` (array of JSON integers, `format: ump`) is present. `words` are the native packet words in transmission order, never byte-swapped, never repacked.
5. **Revision recording.** Each library exposes the supported specification revision (`0.2.0`) and wire version (`1.0`) as public constants. Only the wire version participates in `hello` negotiation; the specification revision is informational and for compatibility documentation.
6. **Lease arrays.** `lease.acquire` returns one `LeaseInfo` per requested port, in request order. `handle.status` returns only non-terminal leases. Re-acquiring a port already leased by that handle returns the same `lease_id` and renews it; an explicit acquisition may renew a write lease, ordinary heartbeats never do.
7. **Heartbeat results.** `heartbeat` renews only the read leases named in `read_lease_ids`. `expired_lease_ids` lists every requested lease ID that is not active for that connection, whether it expired, was released, was lost or is unknown. A renewed read lease expires `read_lease_ms` after the heartbeat is processed.
8. **Read stream format.** `read.start` returns the endpoint format of the addressed port. If the format is unknown before the implicit native open, the server resolves it during that open; if it still cannot be determined, the request fails `METADATA_UNKNOWN` rather than guessing. `read.start` on an input (write-direction) port fails `INVALID_REQUEST`.
9. **Discovery scans.** `devices.scan` takes an optional `duration_ms` (default 3000, clamped to [100, 10000]). `scan.finished` is delivered to the requesting connection only, carrying `scan_id`, `ok` and a nullable `error`. A scan never opens or claims a port.
10. **Unknown port metadata.** A port's `number` may be `null` when the platform exposes no number. `ports: []` means the endpoint is known to have no ports; `ports: null` means ports are not yet known.
11. **Simulated endpoints.** `DeviceInfo` gains the optional additive field `simulated` (boolean, default `false`). Simulated endpoints set `simulated: true` and `transport: "simulated"`, and are exposed only when the operator deliberately runs the server with its simulated backend enabled (a clearly marked development/testing mode). That mode also advertises `capabilities.simulated_backend: true`. Normal production discovery never lists a simulated endpoint.
12. **Transport values.** `DeviceInfo.transport` is informational; the values in use are `usb`, `bluetooth_le`, `virtual`, `bluetooth`, `simulated`, `other` and `unknown`.
13. **Write staging units and format binding.** `total_bytes` and `offset_bytes` are byte offsets in the decoded payload for both formats. For `ump`, all sizes and offsets are multiples of four and `total_bytes = 4 × word_count`. `write.begin` fixes `at_ns` for the whole transaction. The declared `format` must equal the endpoint format of the target port (`midi1_bytes` for a byte-stream endpoint, `ump` for a UMP endpoint); otherwise the request fails `UNSUPPORTED_FORMAT`. Commit validates the complete transaction and rejects it with `MALFORMED_MIDI`.
14. **Error details.** A multi-port acquisition failure includes `details.port_id` naming the failing port. A format or operation failure includes a diagnostic `details.reason`. An expired or unknown staged transaction reports `STALE_SESSION` with `details.write_id`.
15. **Stream termination reasons.** `stream.ended.reason` is an error code or `RELEASED`. Revision 0.2.0 servers use `LEASE_EXPIRED`, `BUFFER_OVERFLOW`, `RELEASED`, `DEVICE_UNAVAILABLE`, `NATIVE_FAILURE`, `DISCONNECTED` or `SERVICE_UNAVAILABLE`. A terminal stream event is final; clients MUST also treat transport loss as terminal for all streams.
16. **UMP framing table.** UMP packet sizes are 32, 64 and 128 bits only: message types `0x0`–`0x2` and `0xF` are one word, `0x3`, `0x4` and `0x8`–`0xC` are two words, `0x5`, `0xD` and `0xE` are four words. Types `0x6` and `0x7` are reserved with no defined size, so a transaction containing them cannot be framed and is rejected as `MALFORMED_MIDI` rather than guessed. SysEx7 (`0x3`) and SysEx8 (`0x5`) sequences must be complete within one transaction (a `complete` packet, or `start` … `end`); an isolated continuation packet is `MALFORMED_MIDI`, consistent with §7.2.
17. **Write history.** Terminal write status is retained for 60 seconds or 4096 entries per connection, whichever is reached first. After eviction, `write.status` returns `UNKNOWN_WRITE`, which is not evidence that nothing was sent.
18. **Clock echo.** `clock.sync` echoes `client_send_ns` verbatim. `midi.data.timestamp_ns` is nullable. Scheduling accepts only server-clock values; a client library offering local-clock scheduling MUST reject a request it cannot convert with a current synchronised sample.
19. **Connection close.** `connection.close` is answered before the transport is closed whenever the transport still allows it. All remaining leases, streams and pending writes of that connection are released; other connections are unaffected.
20. **Local authorization.** The local Binder entry points reject callers that are not authorized. The server preauthorizes callers signed with its own certificate, and requires an explicit user grant, recorded by the server's own minimal configuration UI, for any other package. An unauthorized `open` fails; unauthorized `send`/`close` calls affect nothing. The client library maps this to its `UNAUTHORIZED` error and never falls back to direct hardware access.
21. **Server identity.** `server_id` is persisted by the server and survives ordinary restarts and reconnects; `epoch` is newly generated whenever server session state (handles, leases, streams, write history) is lost. Device references saved by an application are `(server_id, device_id)` pairs. A changed `epoch` invalidates connection-scoped identifiers only.
22. **Authentication methods.** `hello.auth.method` is `token` or `client_key`. The legacy top-level `token` field is equivalent to method `token` with `enrol:false`. Supplying both forms, an unknown method, or a method's missing fields fails `UNAUTHORIZED` with `details.reason` in `MISSING_CREDENTIALS`, `BAD_TOKEN`, `UNKNOWN_CLIENT`, `BAD_CLIENT_KEY` or `REVOKED`. Credential comparison is constant-time. Local IPC carries no `auth` object.
23. **Credential issue and lifetime.** A credential is issued only by an authorised `hello` with `auth.enrol:true`; it is returned once as `client_credential` and never repeated. The server stores a SHA-256 hash of the key. A client MUST treat the credential as a secret, MUST NOT log it, and MUST NOT reuse it across different servers. Revocation is immediate and closes that client's live sessions.
24. **Transport reporting.** `hello` responses report `transport.kind` (`network`, `bluetooth`, `usb`) and, when known, `transport.identity`. A client library exposes the active transport to applications. `capabilities.transports` lists enabled remote transports and is advisory; a transport that is not listed MUST NOT be assumed reachable.
25. **Bluetooth framing.** RFCOMM carries the same four-byte big-endian length framing as TLS/TCP. The SDP service class is the project UUID `6b1d2f8a-3c47-4d15-9a7e-2f0c5b8e4d31`; clients discover the RFCOMM channel through SDP and MUST NOT require manual channel configuration. Pairing alone never authorises a client.
26. **USB accessory frame limits.** The AOA accessory bulk pipe carries the same framing; the endpoint's maximum packet size is not a record boundary. Hosts and the server buffer partial records, and a single record may span many bulk transfers. Bulk transfer sizes should be at least 16 KiB to keep throughput reasonable for dense MIDI streams.
27. **USB versus USB networking.** Native USB means Android Open Accessory. USB tethering, if used, is a network transport carrying §2.2 and MUST be reported as `network`. A client MUST NOT present one as the other.
28. **Cross-transport arbitration.** Registry state, handles, leases, subscriptions, staging and write history belong to the server core, not to a transport. A lease held by a client on one transport is visible to and blocks clients on every other transport exactly as it does within one transport.

The conformance fixtures in `conformance/` encode the revision 0.2.0 encodings, framing, negotiation, metadata, error catalogue, MIDI 1.0 transactions, UMP packets and timing cases. Each repository vendors a byte-identical copy of that directory and its automated tests consume it; the server copy is canonical.

### 14.1 Revision 0.4.0 additions (normative)

Revision 0.4.0 is wire-compatible with 1.0 and adds no required request or response field that an older peer must understand.

29. **Welcome server name.** `hello` MAY include `server_name`, a human-readable, non-identity string. Clients expose it for display but key trust and credentials on `server_id`.
30. **DNS-SD service.** The network binding advertises `_tramp._tcp` only while listening, with TXT keys `sid`, `name`, `ver` and optionally `fp`/`proto` (§2.8). No credential or token may appear in a TXT record. Withdrawal means "not currently advertised", not "identity deleted".
31. **Connection liveness.** Libraries send heartbeats independent of MIDI traffic and declare a loss when a transport closes or a heartbeat gets no response within the negotiated bound (§3). Applications are not required to poll a connection property. An explicit close is reported as `RELEASED`; an unexpected loss carries `TRANSPORT_FAILURE`, `TIMEOUT` or the protocol error that caused it.
32. **Complete device lifecycle.** Libraries surface discovered, removed, availability, metadata, native connection, port, ownership and access changes, with an atomic initial snapshot plus subscription (§8). A removal is not a temporary unavailability. Logical handles remain valid across both.
33. **Identity rules for discovery.** Advertised `sid`, names, addresses and USB identifiers are hints. Identity becomes verified only after a successful `hello`; a stored trusted-server mapping from an earlier verified connection may reconcile endpoints later (§11.2). A verified `server_id` mismatch terminates the connection and must never result in credential reuse.
34. **Credential storage.** The trusted-server store described in §11.1 is a client requirement, not a server protocol feature. No server stores client-side endpoint history beyond what §2.4 already permits.
35. **USB discovery safety.** Enumerating USB candidates, including a read-only AOA protocol query, MUST NOT transition a device to accessory mode, detach kernel interfaces, interrupt ADB or reconfigure endpoints. A transition occurs only inside an explicit connection request.

### 14.2 Revision 0.5.0 additions (normative)
Revision 0.5.0 is wire-compatible with 1.0 and adds no required request or response field that an older peer must understand.


36. **Interactive authorisation.** `auth.method = "authorize"` defers the `hello` response until the operator approves or denies the request on the server device, exactly as §2.9 describes. A deferred `hello` MUST NOT grant access to discovery, leases or MIDI before approval.
37. **Authorisation events.** The server sends exactly one `auth.pending` event per deferred `hello`. Clients MUST treat the event as informational: the `hello` response remains the only terminal response, and the connection is not authorised until it succeeds.
38. **Authorisation states.** A pending request has exactly one terminal state (`approved`, `denied`, `expired`, `cancelled`). Servers bound the number of pending requests, coalesce repeated requests from the same identity and enforce a bounded post-denial cooldown (§2.9).
39. **Channel binding.** On the network transport `auth.pending.channel_binding` MUST equal the SHA-256 of the server certificate's DER encoding, and a client MUST abort with `IDENTITY_MISMATCH` if the certificate it observed differs. The approval is thereby bound to the connection and the server identity without manual fingerprint entry.
40. **Identification probe.** `auth.method = "identify"` returns identity and capabilities only, then closes the connection. It MUST NOT authorise a session, issue a credential or expose devices.
41. **Gateway discovery.** Clients MAY supplement DNS-SD with the bounded gateway probe of §2.11. A probed endpoint is unverified until a successful authorisation (or an existing trusted-server record with a matching identity) establishes trust; no subnetwork sweep or port scan is permitted.

### 14.3 Revision 0.6.0 additions (normative)

Revision 0.6.0 is wire-compatible with 1.0: every addition is an optional request field, an optional response field, a new operation, a new event or a new error code that an older peer never has to send or understand.

42. **Identity object.** `DeviceInfo` gains the optional additive `identity` object of §4.1. An older server omits it; an older client ignores it. When it is present, `identity.key` is the persistent identity and `DeviceInfo.id` is the current endpoint.
43. **Identity derivation.** A server derives `identity.key` from reliable hardware descriptors only: USB vendor/product and a usable serial (hashed), a stable Bluetooth link identity, or a platform virtual endpoint's own stable identifier. It MUST NOT include Android MIDI ids, USB bus addresses, ALSA numbers, enumeration paths or connection ids. Serialless USB devices use model scope; the Yamaha P-45 therefore resolves as `usb:0499:160f`.
44. **Identity records.** `devices.identities`, `devices.resolve`, `devices.remember` and `devices.forget` are additive operations. `devices.resolve` never opens hardware. `devices.identities` is bounded by `limits.max_known_identities` (default 128).
45. **Identity events.** `identity.changed` and `identity.removed` are additive events. They are emitted in increasing revision order together with `device.changed`/`device.removed`, and follow the same revision-ordering rules as §8.
46. **Identity-scoped open.** `handle.open` accepts `identity_key` instead of `device_id`. `DEVICE_AMBIGUOUS` is a new error code used only when an identity resolves to several endpoints and the caller did not choose one. A handle opened from an identity is bound to the resolved endpoint.
47. **Remembered and observed records.** A record becomes `remembered:true` when the operator or a client explicitly remembers it, or when any client opens a handle from it. Remembered records persist until `devices.forget`. Unremembered records are temporary observations: a server retains at most `limits.max_known_identities` of them and prunes least-recently-seen first. `stable:false` records are never persisted and are pruned when their endpoint disappears.
48. **Endpoint retention.** Endpoint records are in memory only. A lost endpoint stays listed with `availability:"unavailable"` for a bounded retention window (server default 300000 ms) and is then removed with `device.removed`. A new endpoint whose identity matches an unavailable retained endpoint replaces it: the obsolete record is removed with `device.removed` before the new one is announced. Reconnection therefore never grows an unbounded list of indistinguishable unavailable endpoints.
49. **Persistence boundaries.** Only identity records and their descriptive metadata are persisted. Availability, handles, streams, leases, queued writes and native ownership are runtime state and MUST NOT be restored. Stored records are replaced atomically; malformed or incompatible stored data is discarded as an empty store with a diagnostic, never partially applied.
50. **No resource acquisition.** Identity reconciliation, `devices.identities`, `devices.resolve` and the port helpers of §11 acquire no native resource. Resolving an identity that becomes available again MUST NOT open hardware, restore a stream, replay a write or reactivate managed keyboard mode.
51. **Port helpers.** A client library MAY offer automatic port resolution: when an endpoint has exactly one available `input` port it may be selected for writing, and when it has exactly one available `output` port it may be selected for reading. An explicit selection is remembered while it remains valid and unambiguous. Port helpers are client-side conveniences over `DeviceInfo.ports` and never claim a native port.
