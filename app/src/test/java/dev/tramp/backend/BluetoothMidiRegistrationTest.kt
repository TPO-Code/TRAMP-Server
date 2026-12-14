package dev.tramp.backend

import dev.tramp.protocol.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic regression tests for Bluetooth MIDI registration ownership, duplicate event
 * coalescing, asynchronous open races, bounded retry and reconnection. No Android or MIDI
 * hardware is involved.
 */
class BluetoothMidiRegistrationTest {
    private val widi = BluetoothMidiPeer.from("AA:BB:CC:DD:EE:01", "WIDI Uhost", bonded = true)!!
    private val controller = BluetoothMidiPeer.from("AA:BB:CC:DD:EE:02", "BLE controller", bonded = false)!!

    @Test
    fun registrationHandleOutlivesClientBorrowAndIsReleasedOnDisconnect() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals(1, fixture.bridge.opens.size)
        assertEquals(BluetoothMidiOpenKind.BLUETOOTH_DEVICE, fixture.bridge.opens.single().kind)

        fixture.bridge.succeed(0, "midi-widi")
        assertTrue(fixture.coordinator.isRegistered(widi.key))
        assertEquals(1, fixture.listener.available.size)
        assertFalse("an advertised peripheral was registered, not adopted", fixture.listener.available.single().third)

        val borrow = fixture.coordinator.borrow(widi.key)!!
        assertTrue(borrow.isAvailable)
        assertEquals("midi-widi", borrow.resource)
        borrow.close()
        assertFalse(borrow.isAvailable)
        assertTrue("closing a client handle must not release the registration", fixture.coordinator.isRegistered(widi.key))
        assertTrue(fixture.bridge.closes.isEmpty())

        // Duplicate advertisements cannot start another open or replace the retained handle.
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals(1, fixture.bridge.opens.size)
        assertEquals("midi-widi", fixture.coordinator.borrow(widi.key)!!.resource)

        val activeBorrow = fixture.coordinator.borrow(widi.key)!!
        fixture.coordinator.onAclDisconnected(widi.key)
        assertFalse(activeBorrow.isAvailable)
        assertFalse(fixture.coordinator.isRegistered(widi.key))
        assertEquals(listOf("midi-widi" to "Bluetooth disconnected"), fixture.bridge.closes)
        assertEquals(1, fixture.listener.releaseReasons.size)
        assertEquals("Bluetooth disconnected", fixture.listener.releaseReasons.single())
    }

    @Test
    fun duplicateDiscoveryEventsAndClientAcquiresShareOneOpen() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        fixture.coordinator.onBleAdvertised(widi)
        fixture.coordinator.onAclConnected(widi, confirmed = true)
        fixture.coordinator.onAndroidDeviceAdded(widi)
        assertEquals("only one asynchronous open may be in flight", 1, fixture.bridge.opens.size)

        var borrowed: BluetoothMidiBorrow<String>? = null
        var failure: BluetoothMidiOpenError? = null
        fixture.coordinator.acquire(widi.key, BluetoothMidiOpenKind.REGISTERED_DEVICE) { borrow, error ->
            borrowed = borrow
            failure = error
        }
        assertEquals("a client acquire joins the pending open", 1, fixture.bridge.opens.size)

        fixture.bridge.succeed(0, "midi-widi")
        assertNotNull(borrowed)
        assertNull(failure)
        assertTrue(borrowed!!.isAvailable)
        assertEquals("midi-widi", borrowed!!.resource)
        assertTrue(fixture.coordinator.isRegistered(widi.key))

        // A duplicate late success callback is stale and its handle is closed immediately.
        fixture.bridge.succeed(0, "midi-widi-duplicate")
        assertEquals(1, fixture.listener.available.size)
        assertEquals(listOf("midi-widi-duplicate" to "stale open callback"), fixture.bridge.closes)
    }

    @Test
    fun lateSuccessAfterDisconnectIsClosedAsStale() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals(1, fixture.bridge.opens.size)
        fixture.coordinator.onAclDisconnected(widi.key)
        assertFalse(fixture.coordinator.isPending(widi.key))

        fixture.bridge.succeed(0, "midi-late")
        assertFalse(fixture.coordinator.isRegistered(widi.key))
        assertTrue(fixture.listener.available.isEmpty())
        assertEquals(listOf("midi-late" to "stale open callback"), fixture.bridge.closes)
    }

    @Test
    fun openTimeoutUsesBoundedBackoffAndCooldown() {
        val fixture = Fixture(
            BluetoothMidiRetryPolicy(
                maxAttempts = 3,
                initialDelayMs = 100,
                maxDelayMs = 400,
                openTimeoutMs = 1_000,
                exhaustedCooldownMs = 5_000,
            ),
        )
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals(1, fixture.bridge.opens.size)

        fixture.advance(999)
        assertEquals("no retry before the open timeout", 1, fixture.bridge.opens.size)
        fixture.advance(1)
        fixture.advance(100)
        assertEquals("first timeout retry runs after the initial delay", 2, fixture.bridge.opens.size)

        fixture.bridge.fail(1, "still out of range")
        fixture.advance(199)
        assertEquals(2, fixture.bridge.opens.size)
        fixture.advance(1)
        assertEquals("second retry uses the doubled delay", 3, fixture.bridge.opens.size)

        fixture.bridge.fail(2, "still out of range")
        fixture.advance(4_000)
        assertEquals("retries stop after maxAttempts", 3, fixture.bridge.opens.size)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals("advertisements are ignored during the exhausted cooldown", 3, fixture.bridge.opens.size)
        fixture.advance(1_000)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals("a fresh advertisement after cooldown starts a new bounded cycle", 4, fixture.bridge.opens.size)
    }

    @Test
    fun permissionDeniedStopsRetriesUntilRearmed() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        fixture.bridge.fail(0, "BLUETOOTH_CONNECT is required", permissionDenied = true)

        fixture.advance(60_000)
        assertEquals("a permission failure is not retried on a timer", 1, fixture.bridge.opens.size)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals("duplicate advertisements do not bypass a permission failure", 1, fixture.bridge.opens.size)

        fixture.coordinator.rearmConfirmedPeers()
        assertEquals("a permission grant event re-arms the attempt", 2, fixture.bridge.opens.size)
    }

    @Test
    fun permissionRevocationReleasesRegistrationAndGrantReconnects() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        fixture.bridge.succeed(0, "midi-1")
        val borrow = fixture.coordinator.borrow(widi.key)!!

        fixture.coordinator.releaseAll("Bluetooth permission revoked")
        assertFalse(borrow.isAvailable)
        assertFalse(fixture.coordinator.isRegistered(widi.key))
        assertEquals("Bluetooth permission revoked", fixture.listener.releaseReasons.single())

        fixture.coordinator.rearmConfirmedPeers()
        assertEquals(2, fixture.bridge.opens.size)
        fixture.bridge.succeed(1, "midi-2")
        assertTrue(fixture.coordinator.isRegistered(widi.key))
        assertEquals(widi.key, fixture.listener.available[1].first.key)
    }

    @Test
    fun unconfirmedAclConnectionIsNotOpenedAsMidi() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        assertFalse(fixture.coordinator.onAclConnected(controller, confirmed = false))
        assertTrue("an arbitrary Bluetooth peripheral must never be opened", fixture.bridge.opens.isEmpty())
        assertFalse(fixture.coordinator.isConfirmed(controller.key))

        fixture.coordinator.onBleAdvertised(controller)
        assertEquals(1, fixture.bridge.opens.size)
        assertTrue("an ACL event after confirmation is accepted without another open", fixture.coordinator.onAclConnected(controller, confirmed = false))
        assertEquals(1, fixture.bridge.opens.size)
    }

    @Test
    fun alreadyRegisteredAndroidDeviceIsAdoptedAndKeptAlive() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onAndroidDeviceAdded(widi)
        assertEquals(1, fixture.bridge.opens.size)
        assertEquals(BluetoothMidiOpenKind.REGISTERED_DEVICE, fixture.bridge.opens.single().kind)
        fixture.bridge.succeed(0, "midi-widi")
        assertEquals(1, fixture.listener.available.size)
        assertTrue("adoption of an existing Android MIDI device is reported", fixture.listener.available.single().third)
        assertTrue(fixture.coordinator.isRegistered(widi.key))

        fixture.coordinator.onAndroidDeviceAdded(widi)
        assertEquals("a repeated MIDI device added event creates no second handle", 1, fixture.bridge.opens.size)

        val borrow = fixture.coordinator.borrow(widi.key)!!
        borrow.close()
        assertTrue(fixture.coordinator.isRegistered(widi.key))

        fixture.coordinator.onAndroidDeviceRemoved(widi.key)
        assertFalse(fixture.coordinator.isRegistered(widi.key))
        assertEquals(listOf("midi-widi" to "Android removed the MIDI device"), fixture.bridge.closes)
    }

    @Test
    fun adapterOffReleasesHandleAndAdapterOnReconnectsSameIdentity() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        fixture.bridge.succeed(0, "midi-1")
        val borrow = fixture.coordinator.borrow(widi.key)!!
        assertTrue(borrow.isAvailable)

        fixture.coordinator.onAdapterState(false)
        assertFalse(borrow.isAvailable)
        assertFalse(fixture.coordinator.isRegistered(widi.key))
        assertEquals("Bluetooth adapter turned off", fixture.listener.releaseReasons.single())

        fixture.coordinator.onAdapterState(true)
        assertEquals("adapter recovery reconnects confirmed peers", 2, fixture.bridge.opens.size)
        assertEquals(widi.key, fixture.bridge.opens[1].peer.key)
        fixture.bridge.succeed(1, "midi-2")
        assertTrue(fixture.coordinator.isRegistered(widi.key))
        assertEquals(2, fixture.listener.available.size)
        assertEquals("identity key is restored identically", widi.key, fixture.listener.available[1].first.key)
    }

    @Test
    fun rapidlyRemovedRegistrationsUseBoundedReconnectBackoff() {
        val fixture = Fixture(
            BluetoothMidiRetryPolicy(
                maxAttempts = 3,
                initialDelayMs = 100,
                maxDelayMs = 400,
                openTimeoutMs = 1_000,
                exhaustedCooldownMs = 5_000,
                stableRegistrationMs = 30_000,
            ),
        )
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.onBleAdvertised(widi)
        fixture.bridge.succeed(0, "midi-1")
        fixture.coordinator.onAndroidDeviceRemoved(widi.key)
        assertEquals(1, fixture.bridge.opens.size)

        fixture.coordinator.onBleAdvertised(widi)
        fixture.advance(99)
        assertEquals("advertisements do not bypass the scheduled reconnect backoff", 1, fixture.bridge.opens.size)
        fixture.advance(1)
        assertEquals(2, fixture.bridge.opens.size)
        fixture.bridge.succeed(1, "midi-2")
        fixture.coordinator.onAndroidDeviceRemoved(widi.key)

        fixture.advance(199)
        assertEquals(2, fixture.bridge.opens.size)
        fixture.advance(1)
        assertEquals(3, fixture.bridge.opens.size)
        fixture.bridge.succeed(2, "midi-3")
        fixture.coordinator.onAndroidDeviceRemoved(widi.key)

        fixture.advance(1_000)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals("after repeated unstable registrations no rapid open is allowed", 3, fixture.bridge.opens.size)
        fixture.advance(4_000)
        fixture.coordinator.onBleAdvertised(widi)
        assertEquals("a fresh trigger after cooldown starts another bounded cycle", 4, fixture.bridge.opens.size)
    }

    @Test
    fun startupReconnectKnownPeerAndLaterAdvertisementRestoreSameIdentity() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        fixture.coordinator.reconnectKnown(listOf(widi))
        assertEquals(1, fixture.bridge.opens.size)
        assertEquals(widi.key, fixture.bridge.opens.single().peer.key)
        fixture.bridge.succeed(0, "midi-1")

        val firstIdentity = fixture.listener.available.single().first.key
        fixture.coordinator.onAclDisconnected(widi.key)
        assertEquals("Bluetooth disconnected", fixture.listener.releaseReasons.single())

        fixture.coordinator.onBleAdvertised(widi)
        assertEquals(2, fixture.bridge.opens.size)
        assertEquals(firstIdentity, fixture.bridge.opens[1].peer.key)
        fixture.bridge.succeed(1, "midi-2")
        assertEquals(2, fixture.listener.available.size)
        assertEquals(firstIdentity, fixture.listener.available[1].first.key)
        assertTrue(fixture.coordinator.isRegistered(widi.key))
    }

    @Test
    fun clientFailuresResolveAllWaitersAndUnknownPeerIsRejected() {
        val fixture = Fixture()
        fixture.coordinator.onAdapterState(true)
        var unknownError: BluetoothMidiOpenError? = null
        fixture.coordinator.acquire(widi.key, BluetoothMidiOpenKind.BLUETOOTH_DEVICE) { _, error ->
            unknownError = error
        }
        assertEquals(ErrorCode.UNKNOWN_DEVICE, unknownError?.code)
        assertTrue(fixture.bridge.opens.isEmpty())

        fixture.coordinator.onBleAdvertised(widi)
        val errors = ArrayList<BluetoothMidiOpenError?>()
        fixture.coordinator.acquire(widi.key, BluetoothMidiOpenKind.BLUETOOTH_DEVICE) { _, error -> errors.add(error) }
        fixture.coordinator.acquire(widi.key, BluetoothMidiOpenKind.BLUETOOTH_DEVICE) { _, error -> errors.add(error) }
        assertEquals(1, fixture.bridge.opens.size)
        fixture.bridge.fail(0, "device busy")
        assertEquals(2, errors.size)
        assertTrue(errors.all { it != null })
        assertTrue(errors.all { it!!.code == ErrorCode.DEVICE_UNAVAILABLE })
        assertTrue("failure schedules a bounded retry", errors.all { it!!.retryScheduled })
    }

    // -----------------------------------------------------------------------------------------

    private class Fixture(policy: BluetoothMidiRetryPolicy = BluetoothMidiRetryPolicy()) {
        val time = FakeTime()
        val bridge = FakeBridge()
        val listener = RecordingListener()
        val logs = ArrayList<String>()
        val coordinator = BluetoothMidiRegistrationCoordinator(
            bridge = bridge,
            scheduler = time.scheduler,
            nowMs = { time.now },
            listener = listener,
            policy = policy,
            log = { logs.add(it) },
        )

        fun advance(ms: Long) {
            time.scheduler.advanceTo(time.now + ms)
        }
    }

    private class FakeTime {
        var now: Long = 0L
        private val tasks = ArrayList<Task>()
        private var sequence = 0L
        val scheduler = FakeScheduler()

        inner class FakeScheduler : BluetoothMidiScheduler {
            override fun schedule(delayMs: Long, task: () -> Unit): BluetoothMidiTask {
                val entry = Task(now + delayMs, ++sequence, task)
                tasks.add(entry)
                return object : BluetoothMidiTask {
                    override fun cancel() {
                        entry.cancelled = true
                    }
                }
            }

            fun advanceTo(target: Long) {
                while (true) {
                    val next = tasks
                        .filter { !it.cancelled && it.dueMs <= target }
                        .minWithOrNull(compareBy<Task> { it.dueMs }.thenBy { it.sequence })
                        ?: break
                    tasks.remove(next)
                    now = maxOf(now, next.dueMs)
                    next.task()
                }
                now = maxOf(now, target)
            }
        }

        private data class Task(
            val dueMs: Long,
            val sequence: Long,
            val task: () -> Unit,
            var cancelled: Boolean = false,
        )
    }

    private class FakeBridge : BluetoothMidiRegistrationBridge<String> {
        data class OpenRequest(
            val peer: BluetoothMidiPeer,
            val kind: BluetoothMidiOpenKind,
            val callback: (BluetoothMidiOpenOutcome<String>) -> Unit,
        )

        val opens = ArrayList<OpenRequest>()
        val closes = ArrayList<Pair<String, String>>()

        override fun open(
            peer: BluetoothMidiPeer,
            kind: BluetoothMidiOpenKind,
            callback: (BluetoothMidiOpenOutcome<String>) -> Unit,
        ) {
            opens.add(OpenRequest(peer, kind, callback))
        }

        override fun close(resource: String, reason: String) {
            closes.add(resource to reason)
        }

        fun succeed(index: Int, resource: String) {
            opens[index].callback(BluetoothMidiOpenOutcome.Success(resource))
        }

        fun fail(index: Int, message: String, permissionDenied: Boolean = false) {
            opens[index].callback(BluetoothMidiOpenOutcome.Failure(message, permissionDenied))
        }
    }

    private class RecordingListener : BluetoothMidiRegistrationListener<String> {
        val available = ArrayList<Triple<BluetoothMidiPeer, String, Boolean>>()
        val releaseReasons = ArrayList<String>()

        override fun onRegistrationAvailable(peer: BluetoothMidiPeer, resource: String, adopted: Boolean) {
            available.add(Triple(peer, resource, adopted))
        }

        override fun onRegistrationReleased(peer: BluetoothMidiPeer, resource: String, reason: String) {
            releaseReasons.add(reason)
        }
    }
}
