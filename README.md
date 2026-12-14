# TRAMP-Server

The Android application and foreground service that makes native MIDI devices on a phone
available to other applications. It owns every physical MIDI resource: clients never open USB or
Bluetooth MIDI devices themselves.

Part of **TRAMP** (Transport-independent Remote Android MIDI Proxy).

* **Canonical protocol:** [`docs/protocol.md`](docs/protocol.md), specification revision
  **0.2.0**, wire protocol **1.0**. This repository is the contract's home.
* **Client transports:** local Binder/AIDL (`dev.tramp.server.ITrampService`, bound at
  `dev.tramp.service.TrampService`) and TLS 1.3 over TCP on the phone's LAN address.
* **MIDI backends:** Android `MidiManager` (USB, Bluetooth LE MIDI, byte-stream and UMP
  endpoints) and a deterministic **simulated** backend for development and tests.

## What it does

* Discovers MIDI endpoints. USB and other native endpoints are opened only for explicit client
  access; confirmed BLE MIDI peripherals are registered with Android's MIDI subsystem using
  `MidiManager.openBluetoothDevice()` and that registration handle is retained while the server
  runs, independently of client connections and port leases. Remembered devices are not implied
  to be reachable.
* Exposes stable device identities where the platform supplies them (USB serial / Bluetooth
  address), never treating Android's transient MIDI id as durable.
* Brokers ports: concurrent TRAMP readers each get an independent copy, concurrent writers are
  serialised by the server, and an externally owned input port is reported busy rather than
  taken.
* Applies short leases with heartbeats: active listening renews them, idle write ownership
  expires, and the native port is released as soon as its last lease ends - even while readers
  remain.
* Carries complete MIDI semantics: MIDI 1.0 byte streams (SysEx, running status, interleaved
  real-time) and UMP (32/64/128-bit packets), with timestamps and scheduled writes.

## Build

Requirements: a JDK from 17 to 25 for the Gradle build (the verified build used JDK 25), Android SDK
with platform 36, and the Gradle wrapper. AGP 9.3.0 has built-in Kotlin support; do **not** apply
`org.jetbrains.kotlin.android`.

The wrapper pins Gradle 9.8.2, which runs on JDK 17 through 27, so the same wrapper serves both a
17–25 system JDK and a newer one. The verified runs used JDK 25 (system) and JDK 27 (Crone's
toolchain); both compiled the app and passed the unit-test suite.

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Artifacts: `app/build/outputs/apk/debug/app-debug.apk`.

The unit-test suite includes protocol conformance against the shared fixtures in `conformance/`
(vendored byte-identically from this repository into the two client repositories) and the core
behaviour tests driven by the simulated backend and a manual clock.

## Install and first run

1. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
2. Open **TRAMP**. Grant the requested permissions (Android 12+ needs Bluetooth scan/connect for a
   `connectedDevice` foreground service; the Start button asks for them first).
3. Toggle **Enable TLS/TCP network access** for the network binding. The port defaults to 43127.
4. Toggle **Expose the deterministic simulated MIDI backend** only when you want the three
   simulated endpoints for development.
5. Press **Start**. The status line shows the server id, epoch, devices, clients, leases and
   backends; the network section shows the listening address, access token and certificate
   SHA-256.
6. **Copy connection details** puts `server_id`, host, port, token and fingerprint on the
   clipboard for a desktop or Android client.

The phone must have a site-local IPv4 address (10/8, 172.16/12 or 192.168/16); the listener
intentionally does not bind every interface, and reports "enabled but not listening" when no such
address exists.

### First real MIDI test (hardware)

This repository's automated tests do not use MIDI hardware, and no physical device has been
verified. When hardware is available:

1. Connect a USB MIDI interface or a BLE MIDI adapter (for example a WIDI Uhost) to the phone and
   confirm it appears in TRAMP's device list with the expected ports.
2. Start the server with simulation off, copy the connection details, and run the desktop
   example: `tramp_example <phone-ip> 43127 <token> <fingerprint> <device-id>`.
3. Send a transaction to an input port and confirm the instrument responds; play the instrument
   and confirm records arrive from an output port with timestamps.

## Local IPC contract

The service is exported and implements `dev.tramp.server.ITrampService`:

```aidl
int open(ITrampServiceCallback callback);
void send(int connectionId, byte[] record);
void close(int connectionId);
int getBinderVersion();
String getProtocolRevision();
```

Each `byte[]` is one JSON record (the same envelopes as the network transport, without the
4-byte length prefix). `ITrampServiceCallback.onRecord(byte[] record)` delivers responses and
events.

Authorization is enforced on every call: the caller's UID must be the same application, share the
server's signing certificate, or hold `dev.tramp.permission.USE_TRAMP` **and** have been allowed
in the activity's *Authorized local applications* list. Unauthorized callers are rejected before
discovery or MIDI access. Client death is detected through Binder death recipients; leases are the
final cleanup mechanism.

## Network contract

TLS 1.3 with a self-signed certificate generated on first start and stored in the app's private
files (`tls-identity.b64`). Clients pin the SHA-256 fingerprint shown in the activity; the access
token is presented in the `hello` request and compared in constant time. Every connection starts
with `hello`; nothing else is processed before negotiation. Records are 4-byte big-endian
length-prefixed JSON with a 256 KiB frame limit.

## Transports

Every transport feeds the same core, so discovery, leases, subscriptions, scheduling and errors
behave identically whatever link a client uses. Listeners are enabled independently in the
activity and survive reboots.

| Transport | Link | Security | Enabled by |
| --- | --- | --- | --- |
| Network | TLS 1.3 / TCP, port 43127 | Certificate fingerprint pinning + access token | *Enable TLS/TCP network access* |
| Bluetooth | RFCOMM, SDP service `6b1d2f8a-3c47-4d15-9a7e-2f0c5b8e4d31` | Authenticated, encrypted link (secure RFCOMM) + application credential | *Enable Bluetooth* |
| USB | Android Open Accessory, bulk endpoints | Application credential; no network involved | *Enable USB accessory* |

The Bluetooth listener is registered through SDP by `listenUsingRfcommWithServiceRecord`, so a
client discovers the channel by UUID and never needs a channel number. It is restored
automatically when the adapter is switched back on, and torn down with its sessions when
Bluetooth is turned off or the service stops.

The USB listener uses AOA (device role). The first attach asks the user to allow the accessory;
Android remembers that grant for the accessory afterwards. AOA needs no ADB, developer mode,
network or root. Note that acting as an accessory (desktop connection) and reading a USB MIDI
instrument (host role) are opposite USB roles: a hub does not guarantee both at once, and TRAMP
does not claim it does.

## Server lifecycle

TRAMP is an autonomous server. Pressing **Start** records `server_enabled`, and `BootReceiver`
restarts the service after an ordinary reboot whenever that flag is set; **Stop** clears it, so a
disabled server stays disabled. The receiver runs after the first unlock (`BOOT_COMPLETED`), not
at locked boot, because the access token, trusted-client store and TLS identity live in
credential-protected storage and the milestone forbids weakening that storage to start earlier.
An Android force-stop cannot be overridden by any application.

The foreground service is declared `connectedDevice`; without `BLUETOOTH_CONNECT` the platform
refuses it, and the activity asks for the permission before starting. The notification shows the
device count, client count and the listeners that are running.

## Authentication and trusted clients

Every remote transport uses the same application credential; Bluetooth pairing or USB attachment
alone never grants MIDI access. A client authenticates with the access token and may enrol a
persistent credential (`auth.enrol`), which the server returns once as `client_credential`. The
server stores only its SHA-256 hash in `files/trusted-clients.json`, together with the client
name, transports and link identities seen. Later connections present `auth.method = "client_key"`,
so reconnects, application restarts and phone reboots need no token re-entry. The activity lists
trusted clients and revokes them; revocation destroys the credential and closes that client's
live sessions only.

## Simulated backend

Enabled only by the explicit switch (off by default, never shown to normal clients otherwise).
`SimulatedBackend.standardTopology()` provides:

| Device | Format | Notes |
| --- | --- | --- |
| `sim:synth-a` | MIDI 1.0 bytes | one input and one output port, complete metadata |
| `sim:ump-b` | UMP | MIDI 2.0-capable metadata, one input and one output port |
| `sim:ble-c` | unknown | partial metadata, ports not yet known (as a BLE advertisement) |

The backend can also inject data, flush, fail opens or sends, mark external ownership and remove
devices; the unit tests use those controls. Its devices are marked `simulated: true` and carry
`transport: "simulated"`.

## Project layout

| Path | Contents |
| --- | --- |
| `docs/protocol.md` | Canonical protocol specification (revision 0.6.0) |
| `conformance/` | Shared golden fixtures (auth, encoding, framing, leases, MIDI, UMP, timing) |
| `app/src/main/java/dev/tramp/protocol` | Strict JSON, wire codec, MIDI 1.0/UMP validation |
| `app/src/main/java/dev/tramp/core` | Transport-independent core: registry, sessions, leases, routing, scheduler |
| `app/src/main/java/dev/tramp/backend` | `MidiBackend` interface, Android `MidiManager` backend, simulated backend |
| `app/src/main/java/dev/tramp/transport` | TLS, framing, TCP/Bluetooth/USB listeners, certificate generation |
| `app/src/main/java/dev/tramp/service` | Foreground service, settings, runtime, boot receiver, trust store, LAN address, TLS identity |
| `app/src/main/java/dev/tramp/ipc` | Local authorization policy |
| `app/src/main/java/dev/tramp/server/ui` | Minimal activity: permissions, start/stop, transports, trusted clients, network and simulation controls |
| `app/src/main/aidl` | `ITrampService` and its callback |

## Known limitations

* BLE MIDI discovery and registration were verified on a Samsung SM-G996U1 (Android 15) with a
  bonded WIDI Uhost: startup reconciliation of an already-connected peripheral, adapter off/on
  disconnection and reconnection with the same persisted identity, client close without
  unregistering the MIDI device, and reconnection while the server ran in the background with the
  screen off. Android platform code for USB MIDI, UMP endpoints and wide hardware coverage still
  needs verification with the relevant hardware.
* The foreground service requires a qualifying runtime permission on Android 14+; without one the
  platform refuses to start it and the service stops instead of running unreported.
* The network listener binds one site-local IPv4 address only; there is no discovery protocol for
  the server itself (connection details are shared out of band).
* The Bluetooth listener and the USB accessory listener have been started on a Samsung SM-G996U1
  (Android 15) with the server running headless; a full desktop-to-phone Bluetooth session and an
  AOA session still need the physical pairing/verification pass described in the desktop README.
* USB accessory mode needs the phone to act as a USB device. Using it while the phone also reads
  a USB MIDI instrument requires both roles at once; that combination is untested.
* Direct-boot startup before the first unlock is deliberately not supported (credentials stay in
  credential-protected storage).
* The application is versionName `0.2.0` / versionCode `2`. An APK replacement restarts the
  foreground service from `ACTION_MY_PACKAGE_REPLACED` when the persisted `server_enabled` flag is
  set, without opening the activity; a server the user stopped stays stopped, and Android's
  explicit force-stop still blocks every automatic restart until the application is opened again.
  Verified on the SM-G996U1: `install -r` of a running server produced a new process started for
  `dev.tramp.service.BootReceiver`, the same `server_id`, certificate and `trusted-clients.json`,
  and an update after `server_enabled=false` started nothing.
* Interactive authorisation is the normal first-connection workflow (`hello.auth.method =
  "authorize"`, protocol §2.9): the phone posts an Allow/Deny notification and mirrors it in
  `AuthorisationActivity`, the pending request expires after 120 s, at most three are pending and a
  denied identity waits 30 s before asking again. A response that is followed immediately by a
  transport close (identification probes and `connection.close` acknowledgements) is now flushed
  before the socket is closed; without that drain the identification probe randomly failed, which
  is one reason a phone on its own hotspot was not offered over Wi-Fi.
* The protocol revision is 0.6.0; the wire version remains 1.0. Additions are wire-compatible:
  `DeviceInfo.identity` is optional, and the new `devices.identities`, `devices.resolve`,
  `devices.remember` and `devices.forget` operations are opt-in.

## Persistent device identities (revision 0.6.0)

The registry now persists hardware identities separately from transient endpoints. A USB device with
a usable serial is `usb:<vid>:<pid>:<opaque serial token>`; a serial-less device is model-scoped,
`usb:<vid>:<pid>` (the verified Yamaha P-45 is `usb:0499:160f`). Bluetooth identities use the bonded
address, and virtual/simulated devices use their own stable keys. No persistent key contains an
Android MIDI id, ALSA number or USB bus address.

Records are written atomically to `files/device-identities.json`, survive service restarts and phone
reboots, and never restore availability, leases, streams or handles. A remembered device can be
unavailable; availability comes only from the live backend. Several endpoints may share one model
identity: exactly one resolves automatically, none reports `DEVICE_UNAVAILABLE`, and several report
`DEVICE_AMBIGUOUS` with the endpoint list and are never merged. Lost endpoints are retained for
`device_retention_ms` (default 300 s), then removed with `device.removed`; a new endpoint with the
same identity replaces the stale unavailable record, so reconnecting does not accumulate duplicate
pianos. `handle.open` accepts `identity_key` instead of `device_id`, remembers the identity it
opened, and binds the handle to the endpoint resolved at that moment.

## Local application consent

Local apps ask once using an Allow/Deny prompt and notification. Manage or revoke
access under **Local application access**, near the top of the server settings.
See [local app authorization](docs/local-app-authorisation.md) for behavior, client
foreground integration and the checks run on the Samsung phone.
