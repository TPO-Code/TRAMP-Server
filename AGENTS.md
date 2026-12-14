# TRAMP-Server — Agent instructions

Read the workspace-level `AGENTS.md` before changing this project. This repository implements the Android MIDI proxy service and owns the canonical shared protocol specification. It does not implement consumer application logic.

The Bluetooth MIDI registration and reconnection policy below supersedes earlier project or workspace instructions prohibiting automatic BLE MIDI registration or background reconnection. This exception concerns device registration only; client authorisation, on-demand MIDI port acquisition and lease rules remain unchanged.

## Deliverable and lifecycle

- Use a native Android application/service, with Kotlin as the primary implementation language. Provide only the minimal activity necessary for permissions, service start/stop and essential service status. No device-management GUI, pairing wizard, instrument settings or preferred-device configuration.
- Use an appropriately declared foreground service for active proxy operation, with the notification, permissions and lifecycle behaviour required by the target Android version. Handle screen-off operation and OS restrictions honestly; do not promise survival of force-stop or unrestricted background discovery.
- Request required Bluetooth scan/connect and other platform permissions through the normal Android mechanisms. Report missing permissions clearly. Use supported native APIs, not hidden APIs, root, accessibility tricks or ADB as a production dependency.
- Separate native MIDI backends, discovery/identity, device and port ownership, session/lease management, message routing, protocol handling and client transport adapters. Use testable interfaces; a transport handler must not own native hardware independently.
- On service shutdown, stop discovery and retry work, invalidate pending callbacks, and release all acquired ports/devices (including retained Bluetooth MIDI registration handles), subscriptions, scheduled work, sessions and transport resources. On startup, reconcile existing native endpoints and automatically reconnect eligible known Bluetooth MIDI peripherals as described below. Do not restore stale client leases or acquire musical ports on behalf of clients.

## Android MIDI integration

- Use Android `MidiManager`, device info/status callbacks and native MIDI input/output ports for USB and other native MIDI endpoints. Use Android's native BLE MIDI implementation and the Bluetooth registration lifecycle below. USB devices remain opened only on client demand; do not implement a parallel BLE MIDI GATT transport.
- Discover both native byte-stream and UMP endpoints using the appropriate transport-aware APIs when available. Gate platform-specific capabilities by runtime/API availability. Do not claim UMP support on an OS/backend that cannot expose it. Native Bluetooth MIDI may expose byte streams only; report what is actually available.
- Query `MidiDeviceInfo` for available properties, ports and default protocol. The service-assigned `getId()` is transient. Use reliable native Bluetooth/USB identity information where available; handle address changes, missing serial numbers, ambiguous matches and duplicate discovery results without misidentification. BLE advertisements may not include complete MIDI metadata; mark fields unknown until the native device can be queried.
- Represent `PROTOCOL_UNKNOWN` and detailed Android protocol constants accurately. Do not conflate data format, default protocol and active protocol. Preserve the endpoint distinction when Android exposes more than one native transport for a device.
- Track availability and native ownership using callbacks and actual operation results. Discovery cache entries must not be treated as proof of current reachability. Do not open native USB devices or acquire musical ports solely to obtain metadata during discovery. BLE MIDI registration is the explicit exception to device opening on client demand.

### Bluetooth MIDI discovery, registration and reconnection

- Distinguish Bluetooth peripheral availability, Android MIDI registration, persistent TRAMP identity, and client port ownership. A Bluetooth connection or advertisement alone does not establish a usable MIDI endpoint.
- Maintain an event-driven registration coordinator (currently `backend/BluetoothMidiRegistrations.kt`) with `AndroidMidiBackend`. Use a filtered BLE scan for the standard MIDI service UUID `03B80E5A-EDE8-4B33-A751-6CE34EC4C700`, Bluetooth adapter state, ACL connection/disconnection, bond changes and native MIDI device lifecycle callbacks. Do not rely on a single initial scan or on witnessing a connection broadcast.
- Automatically register confirmed, eligible BLE MIDI peripherals using `MidiManager.openBluetoothDevice()`. Adopt already-registered Bluetooth MIDI endpoints using `MidiManager.openDevice(info)` where appropriate. Respect the existing identity and association policies; do not open arbitrary Bluetooth peripherals or treat an ACL connection alone as proof of MIDI capability.
- On startup reconcile registered MIDI endpoints, persisted eligible Bluetooth identities, available BLE advertisements and already-connected GATT peripherals with confirmed BLE MIDI capability. Reconcile again on relevant events, permission restoration and adapter re-enablement. No client request or foreground activity is required for BLE MIDI registration.
- Retain the returned `MidiDevice` registration/adoption handle for as long as the eligible Bluetooth endpoint remains registered and available, independently of client leases. Client handles borrow the registration; closing the final client or port must not close the retained registration. Registration neither opens musical input/output ports nor grants access to clients.
- Deduplicate concurrent registration/adoption attempts and native callbacks per peripheral. Invalidate stale attempts after disconnect, permission loss, adapter shutdown or service stop, and close handles returned by obsolete callbacks without disturbing active registrations. Use bounded open timeouts, capped retry/backoff and cooldown for repeated or unstable failures; avoid scan restart loops.
- Release retained registrations when the peripheral disconnects or is removed, Bluetooth is disabled, required permissions are revoked, or the service stops. Mark the live endpoint unavailable, invalidate affected client resources, retain its persistent identity, and automatically reconcile/re-register when eligible and available again. Never silently retarget an ambiguous identity or replay pending MIDI.
- Run discovery and registration within the existing foreground service lifecycle, independently of the activity and screen state, subject to Android restrictions. Handle Bluetooth permission changes and Android-version-specific location requirements (including background location on Android 10/11 where required). Use normal permission flows and report blocked discovery.
- Log meaningful discovery, open/adoption, failure/timeout, retry, registration/release, identity resolution, endpoint availability and client notification events. Include release reasons; suppress repeated advertisements and unchanged state. Do not log raw MIDI or sensitive credentials by default.
- Preserve the existing public protocol, device registry, access controls and availability notification contract. USB and Bluetooth endpoints use the same client-facing discovery and resource interfaces; clients do not implement Bluetooth discovery.

## Native port access and leases

Android's MIDI input port is the device's receiving port and permits one native writer; output ports can have multiple native readers. The server must broker these resources rather than assume each TRAMP client can open its own write port.

- Maintain logical sessions/leases per client, device, port and requested access direction. Share native ports within the server; reference-count or otherwise account for live consumers and in-flight operations.
- Serialize acquisition/release per physical endpoint/port. Handle races between native callbacks, lease expiry, concurrent requests and external applications. A status check alone is not proof of ownership; a successful native port open is authoritative.
- Do not open write ports for readers or reserve unrelated ports. Close a native writing port when its last write lease or legitimately pending operation ends, even if readers remain. Close on-demand native device handles when all native resources are no longer needed. For BLE MIDI, release client-owned ports and borrowed logical handles without closing the separately retained registration handle.
- Report external occupation as busy rather than forcibly taking access. Distinguish ownership by this server from external occupancy and unknown status. Never invent an external application name.
- Use monotonic lease deadlines and independently track live read sessions and idle write leases. Heartbeats preserve explicitly active listening sessions, not indefinite write ownership. Document defaults and renewal rules in the shared specification. Make close, duplicate close and expiry race-safe; bound all pending acquisitions and write operations.
- On device removal, server restart, transport loss or native error, invalidate affected resource leases, discard or report pending data according to the documented contract, and notify clients. Do not automatically reacquire client ports, leases or subscriptions or replay prior MIDI data. Automatic BLE MIDI re-registration is permitted and required for eligible peripherals, but a subsequent authorised client operation is needed to acquire musical port access again.

## Message routing

- Preserve full MIDI 1.0 streams and UMP packets, with device/port, format, and native monotonic timestamps. Use correctly framed and validated writes, including fragmented SysEx, running status and real-time interleaving. For concurrent MIDI 1.0 writers, keep parsing/running-status state isolated or require independently valid complete messages; never let one client's status bytes change another client's interpretation. Preserve UMP word order and packet boundaries.
- One native receive path can fan out to multiple independent subscriber queues. Slow consumers must not block native MIDI callbacks or unrelated clients; enforce bounded queues with explicit overflow/discontinuity reporting.
- Serialize competing writes safely per port while retaining per-client ordering and documented scheduling semantics. Do not permit byte-level cross-client corruption. Limit and expire incomplete/oversized writes; never silently truncate. Retain access while a legitimate bounded scheduled operation requires it; document cancellation and uncertainty when native queues have already accepted data.
- Do not implement note/channel remapping, automatic musical cleanup or manufacturer-specific interpretation. If an observed-state snapshot is implemented, keep it separate from raw routing, report unknown/stale data and avoid implying it represents complete hardware state.

## Client interfaces and contract

- Canonical protocol: `docs/protocol.md` in this repository. Coordinate all changes with both client repositories. Document version/capability negotiation, message formats and all lifecycle/timing/error semantics before exposing an implementation as stable.
- Provide a supported local Android IPC interface (AIDL/Binder is the intended initial approach) and a Wi-Fi network transport. They must share the same discovery, ownership and routing core. Keep future desktop Bluetooth and USB transports behind replaceable adapters.
- Use explicit, documented access control for network clients and local IPC callers. Do not expose unauthenticated arbitrary MIDI control on public interfaces or silently bypass Android permissions. Keep setup minimal and avoid unrelated account infrastructure. Do not log raw MIDI payloads or sensitive credentials by default.
- Detect local client death and remote connection loss; use server leases as the final cleanup mechanism. A client disconnect releases only its own claims; retained Bluetooth MIDI registrations are not client claims. Deliver structured errors and status changes across both interfaces.

## Tests and acceptance

Provide a deterministic simulated MIDI backend for development and automated testing, separate from real discovery and clearly marked as simulated. It must support multiple devices/ports, both payload formats, input/output, ownership contention, disappearance and reappearance, and injected failures. Do not expose fake devices to normal clients by default.

Test no unsolicited musical port acquisition during discovery or logical handle creation, and USB device opening only on client demand; shared reads and writes; external writer contention; final-writer release while readers remain; short idle leases and heartbeat behaviour; clean close and client death; concurrent open/close/expiry; reconnect identity and ambiguous identity; unknown metadata; MIDI framing and timestamps; overflow; permission errors; service shutdown; and protocol conformance. Use a fake clock for deterministic expiry tests. Test the actual phone and WIDI adapter when available, but do not represent simulations as hardware verification.

Test BLE MIDI registration ownership independently of client leases, startup reconciliation of known and already-connected peripherals, event-driven discovery, adapter off/on, permission denial/revocation and restoration, duplicate events, stale asynchronous callbacks, open timeouts, bounded retry/cooldown, adoption, stable identity across reconnection/restart and availability notifications. Verify that closing the final client leaves a valid Bluetooth registration available without retaining client-owned ports. Verify no stale leases, subscriptions or messages are restored and that USB behaviour remains unchanged. Exercise background/screen-off operation on actual supported hardware when available; distinguish physical verification from simulated results and report OS versions not tested.

Document build, install, permission/setup and test procedures, platform/API requirements, and known limitations. Verify Android API behaviour against official documentation when necessary:

- https://developer.android.com/reference/android/media/midi/package-summary
- https://developer.android.com/reference/android/media/midi/MidiManager
- https://developer.android.com/reference/android/media/midi/MidiDeviceInfo
- https://developer.android.com/reference/android/media/midi/MidiDeviceStatus
- https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
- https://developer.android.com/develop/background-work/services/fgs/service-types
