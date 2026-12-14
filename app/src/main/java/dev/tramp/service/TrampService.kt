package dev.tramp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import dev.tramp.core.ConnectionRequest
import dev.tramp.core.ConnectionSink
import dev.tramp.core.SendResult
import dev.tramp.core.ServerCore
import dev.tramp.core.TransportKind
import dev.tramp.protocol.Protocol
import dev.tramp.server.ITrampService
import dev.tramp.server.ITrampServiceCallback
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "TrampService"

/**
 * The foreground service that keeps TRAMP available while the screen is off.
 *
 * The service is a thin transport adapter: it owns the local Binder binding and the foreground
 * notification, while all protocol, lease and routing behaviour lives in the shared server core.
 */
class TrampService : Service() {
    private val runtime by lazy { ServerRuntime.get(applicationContext) }
    private val clients = ConcurrentHashMap<Int, IpcClient>()
    private val nextConnectionId = AtomicInteger(1)
    private var authorizationObserver: java.io.Closeable? = null

    private val binder = object : ITrampService.Stub() {
        override fun open(callback: ITrampServiceCallback?): Int {
            val uid = Binder.getCallingUid()
            if (callback == null) throw IllegalArgumentException("a callback is required")
            if (!runtime.ipcAuthorization.isAuthorized(uid)) {
                val identity = Binder.clearCallingIdentity()
                try { runtime.localAuthorisation.request(uid) } finally { Binder.restoreCallingIdentity(identity) }
                throw SecurityException("Authorization required: allow this application in the TRAMP prompt or notification")
            }
            val core = runtime.serverCore()
                ?: throw IllegalStateException("the TRAMP service is not running")
            val localId = nextConnectionId.getAndIncrement()
            val client = IpcClient(localId, uid, callback, core)
            val connectionId = core.openConnection(
                ConnectionRequest(
                    transport = TransportKind.LOCAL_IPC,
                    clientName = "local:uid-$uid",
                    authorized = true,
                ),
                client,
            ) ?: throw IllegalStateException("connection limit reached")
            client.connectionId = connectionId
            clients[localId] = client
            try {
                callback.asBinder().linkToDeath({ onClientDeath(localId) }, 0)
            } catch (e: RemoteException) {
                onClientDeath(localId)
                throw IllegalStateException("the client callback is already dead")
            }
            return localId
        }

        override fun send(connectionId: Int, record: ByteArray?) {
            val client = clients[connectionId]
                ?: throw IllegalArgumentException("unknown connection $connectionId")
            if (Binder.getCallingUid() != client.uid) {
                throw SecurityException("a connection belongs to the UID that opened it")
            }
            if (!runtime.ipcAuthorization.isAuthorized(client.uid)) {
                client.close("local authorization revoked")
                throw SecurityException("Local application authorization revoked")
            }
            val coreConnection = client.connectionId
                ?: throw IllegalStateException("connection is closed")
            if (record == null || record.isEmpty()) {
                throw IllegalArgumentException("a record must not be empty")
            }
            if (record.size > MAX_RECORD_BYTES) {
                throw IllegalArgumentException("record exceeds the frame limit")
            }
            client.core.handleRecord(coreConnection, record)
        }

        override fun close(connectionId: Int) {
            val client = clients[connectionId] ?: return
            if (Binder.getCallingUid() != client.uid) {
                throw SecurityException("a connection belongs to the UID that opened it")
            }
            client.close("client closed the connection")
        }

        override fun getBinderVersion(): Int = 1

        override fun getProtocolRevision(): String = Protocol.SPEC_REVISION
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        authorizationObserver = runtime.settings.observeAuthorization {
            clients.values.toList().filterNot { runtime.ipcAuthorization.isAuthorized(it.uid) }
                .forEach { it.close("local authorization revoked") }
        }
    }

    /**
     * A client binding never enables TRAMP.
     *
     * The operator's explicit Start is what persists the enabled state and starts the foreground
     * service. A bound client therefore gets a binder only when the server is already running;
     * otherwise the binding resolves to `null`, which the client library reports as
     * `SERVICE_UNAVAILABLE` with a recovery action. Starting the core here would silently revive
     * a server the operator deliberately stopped, and a bind-only service may not enter the
     * foreground on current Android versions.
     */
    override fun onBind(intent: Intent?): IBinder? {
        if (!runtime.isRunning()) {
            Log.i(TAG, "refusing a binding: the TRAMP server is not running")
            return null
        }
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!runtime.settings.serverEnabled) {
            // The operator explicitly stopped TRAMP; a sticky restart must respect that.
            Log.i(TAG, "not starting: the server is disabled")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!startInForeground()) {
            // The platform refuses a connectedDevice foreground service until a qualifying
            // runtime permission (Bluetooth connect/scan on modern Android) is granted.
            Log.w(TAG, "cannot enter the foreground; stopping instead of running unreported")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        runtime.start()
        refreshNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        authorizationObserver?.close()
        authorizationObserver = null
        clients.values.toList().forEach { it.close("service shutting down") }
        clients.clear()
        runtime.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun onClientDeath(localId: Int) {
        clients.remove(localId)?.close("client process died")
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TRAMP service",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the TRAMP MIDI proxy running"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("TRAMP")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, dev.tramp.server.ui.MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    private fun startInForeground(): Boolean {
        val notification = buildNotification("Starting")
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            // The platform refuses a connectedDevice foreground service until a qualifying
            // runtime permission (Bluetooth connect/scan on modern Android) is granted.
            Log.w(TAG, "foreground start refused: ${e.message}")
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "foreground start refused: ${e.message}")
            false
        }
    }

    fun refreshNotification() {
        val status = runtime.status()
        val text = if (status == null) {
            "Stopped"
        } else {
            val transports = runtime.transports().filter { it.running }.map { it.kind }
            val listeners = if (transports.isEmpty()) "no listener" else transports.joinToString(", ")
            "${status.knownDevices} device(s) · ${status.connections} client(s) · $listeners"
        }
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private inner class IpcClient(
        val localId: Int,
        val uid: Int,
        private val callback: ITrampServiceCallback,
        val core: ServerCore,
    ) : ConnectionSink {
        var connectionId: String? = null
        @Volatile private var closed = false

        override fun send(record: ByteArray): SendResult {
            if (closed) return SendResult.FAILED
            return try {
                callback.onRecord(record)
                SendResult.OK
            } catch (e: RemoteException) {
                SendResult.FAILED
            } catch (e: RuntimeException) {
                // A Binder transaction failure is a transport failure, not a protocol error.
                SendResult.FAILED
            }
        }

        override fun close() {
            close("closed")
        }

        fun close(reason: String) {
            if (closed) return
            closed = true
            clients.remove(localId)
            try {
                callback.asBinder().unlinkToDeath({}, 0)
            } catch (e: Exception) {
                // The binder is already gone.
            }
            val id = connectionId
            connectionId = null
            if (id != null) core.closeConnection(id, reason)
        }
    }

    companion object {
        private const val CHANNEL_ID = "tramp-service"
        private const val NOTIFICATION_ID = 43127
        private const val MAX_RECORD_BYTES = 262144

        fun start(context: Context) {
            // Remember the operator's intent so the boot receiver restarts the server, and the
            // service does not come back after an explicit stop.
            ServerRuntime.get(context.applicationContext).settings.serverEnabled = true
            val intent = Intent(context, TrampService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            ServerRuntime.get(context.applicationContext).settings.serverEnabled = false
            context.stopService(Intent(context, TrampService::class.java))
        }
    }
}
