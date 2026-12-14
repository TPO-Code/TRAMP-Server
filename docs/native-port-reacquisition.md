# Native input-port reacquisition repair — 2026-12-14

A Yamaha USB MIDI endpoint on the Samsung SM-G996U1 reproduced a native backend bookkeeping defect: with an output/read lease active, the independent idle write lease expired normally, but the next explicit write failed `DEVICE_BUSY: input port is already open`. It repeated after the user closed another MIDI application. This is distinct from a port occupied by an external Android app.

`AndroidDeviceHandle.NativeInput.close()` closed its `MidiInputPort` without removing that object from `inputPorts`. The active reader kept the device handle alive. `openInputPort()` subsequently rejected the stale map entry. The focused fix removes entries referring to the closed native object before closing it; device-close cleanup remains idempotent and no acquisition/retry policy changes.

The user authorised this fix and installing the rebuilt server during P45 application implementation. No instrument-specific server logic or lease keepalive was added.

Validation:

- `ANDROID_HOME=... ./gradlew :app:testDebugUnitTest :app:assembleDebug` passed, 89 JVM tests, including a core case for writer expiry/reacquisition while a reader retains the native device. That simulated case does not itself exercise Android port bookkeeping.
- The server debug APK was installed on the physical phone.
- A P45 instrumentation probe used the public TRAMP Android AAR over Binder, opened a reader, submitted Local Control On, waited four seconds, and submitted Local Control On again. Before the repair the second write failed. After the repair both terminal outcomes were SUBMITTED. These are submission results, not device acknowledgements.
- Physical key and sustain input was observed separately. Audible timbre and instrument Local Control behaviour are tracked in the P45 application's hardware report, not inferred here.

The reproducer and before/after text logs are in the P45 application's `docs/verification/`. No commit or publication was made.
