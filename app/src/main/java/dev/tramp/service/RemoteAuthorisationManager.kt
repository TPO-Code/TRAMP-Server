package dev.tramp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.tramp.core.AuthorisationDecision
import dev.tramp.core.AuthorisationGate
import dev.tramp.core.AuthorisationHandle
import dev.tramp.core.AuthorisationLedger
import dev.tramp.core.AuthorisationRequestSpec
import dev.tramp.core.AuthorisationState
import dev.tramp.server.ui.AuthorisationActivity

/**
 * Presents interactive authorisation requests to the phone's operator.
 *
 * The service is a foreground service, so a request can arrive while TRAMP is closed. Each
 * request becomes one notification with Allow and Deny actions; its content intent opens
 * [AuthorisationActivity], which is the fallback when notification actions are unavailable
 * (locked device, notifications restricted, or an action the platform suppressed).
 *
 * Notifications are keyed by the requesting identity, so a client that retries updates the
 * existing notification instead of adding another. A bounded cooldown suppresses re-prompting
 * immediately after a denial, and every request expires on its own deadline.
 */
class RemoteAuthorisationManager private constructor(context: Context) : AuthorisationGate {
    private val appContext = context.applicationContext
    private val notifications = appContext.getSystemService(NotificationManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val pending = LinkedHashMap<String, PendingRequest>()
    private val deniedUntil = HashMap<String, Long>()
    private val lock = Any()
    private var receiver: BroadcastReceiver? = null

    val ledger = AuthorisationLedger()

    private class PendingRequest(
        val spec: AuthorisationRequestSpec,
        val decided: (AuthorisationDecision) -> Unit,
        val notificationId: Int,
        val identityKey: String,
        val deadlineMs: Long,
    ) {
        var state: AuthorisationState = AuthorisationState.PENDING
    }

    // ------------------------------------------------------------------------------ gate

    override fun request(
        spec: AuthorisationRequestSpec,
        decided: (AuthorisationDecision) -> Unit,
    ): AuthorisationHandle {
        ensureReceiver()
        val identityKey = identityKey(spec)
        val now = System.currentTimeMillis()
        val deadline = now + spec.expiresInMs
        synchronized(lock) {
            pruneExpiredLocked(now)
            val blockedUntil = deniedUntil[identityKey] ?: 0L
            if (now < blockedUntil) {
                ledger.record(spec, AuthorisationState.DENIED, now * 1_000_000L)
                decided(AuthorisationDecision.Denied)
                return FinishedHandle(AuthorisationState.DENIED)
            }
            // A retry from the same client replaces its earlier request; the operator sees one
            // notification per identity rather than a new one per attempt.
            pending.values.filter { it.identityKey == identityKey }.forEach { previous ->
                pending.remove(previous.spec.pendingId)
                previous.state = AuthorisationState.CANCELLED
                ledger.record(previous.spec, AuthorisationState.CANCELLED, now * 1_000_000L)
                notifications.cancel(previous.notificationId)
            }
            if (pending.size >= MAX_PENDING) {
                ledger.record(spec, AuthorisationState.DENIED, now * 1_000_000L)
                decided(AuthorisationDecision.Denied)
                return FinishedHandle(AuthorisationState.DENIED)
            }
            val notificationId = NOTIFICATION_BASE + (identityKey.hashCode() and 0x3FF)
            val entry = PendingRequest(spec, decided, notificationId, identityKey, deadline)
            pending[spec.pendingId] = entry
            ledger.record(spec, AuthorisationState.PENDING, now * 1_000_000L)
            try { postNotification(entry) } catch (e: SecurityException) {
                Log.w(TAG, "notification unavailable; authorisation can be reviewed in TRAMP")
            }
        }
        handler.postDelayed({ expire(spec.pendingId) }, spec.expiresInMs)
        return object : AuthorisationHandle {
            override fun cancel() {
                withdraw(spec.pendingId)
            }

            override fun state(): AuthorisationState = synchronized(lock) {
                pending[spec.pendingId]?.state ?: AuthorisationState.CANCELLED
            }
        }
    }

    private class FinishedHandle(private val value: AuthorisationState) : AuthorisationHandle {
        override fun cancel() = Unit
        override fun state(): AuthorisationState = value
    }

    fun approve(pendingId: String): Boolean = decide(pendingId, AuthorisationDecision.Approved)

    fun deny(pendingId: String): Boolean = decide(pendingId, AuthorisationDecision.Denied)

    private fun decide(pendingId: String, decision: AuthorisationDecision): Boolean {
        val entry: PendingRequest
        synchronized(lock) {
            entry = pending.remove(pendingId) ?: return false
            entry.state = when (decision) {
                AuthorisationDecision.Approved -> AuthorisationState.APPROVED
                AuthorisationDecision.Denied -> AuthorisationState.DENIED
                AuthorisationDecision.Expired -> AuthorisationState.EXPIRED
                AuthorisationDecision.Cancelled -> AuthorisationState.CANCELLED
            }
            ledger.record(entry.spec, entry.state, System.currentTimeMillis() * 1_000_000L)
            if (decision == AuthorisationDecision.Denied) {
                deniedUntil[entry.identityKey] =
                    System.currentTimeMillis() + COOLDOWN_MS
            }
            notifications.cancel(entry.notificationId)
        }
        try {
            entry.decided(decision)
        } catch (e: Throwable) {
            Log.w(TAG, "delivering an authorisation decision failed: ${e.message}")
        }
        return true
    }

    /** Withdraws a request without delivering a decision; the core sends its own error. */
    private fun withdraw(pendingId: String) {
        synchronized(lock) {
            val entry = pending.remove(pendingId) ?: return
            entry.state = AuthorisationState.CANCELLED
            ledger.record(entry.spec, AuthorisationState.CANCELLED, System.currentTimeMillis() * 1_000_000L)
            notifications.cancel(entry.notificationId)
        }
    }

    private fun expire(pendingId: String) {
        val entry = synchronized(lock) { pending[pendingId] } ?: return
        if (System.currentTimeMillis() < entry.deadlineMs) return
        decide(pendingId, AuthorisationDecision.Expired)
    }

    private fun pruneExpiredLocked(now: Long) {
        val expired = pending.values.filter { now >= it.deadlineMs }.map { it.spec.pendingId }
        for (id in expired) {
            val entry = pending.remove(id) ?: continue
            entry.state = AuthorisationState.EXPIRED
            ledger.record(entry.spec, AuthorisationState.EXPIRED, now * 1_000_000L)
            notifications.cancel(entry.notificationId)
            try {
                entry.decided(AuthorisationDecision.Expired)
            } catch (e: Throwable) {
                Log.w(TAG, "expiring ${entry.spec.pendingId} failed: ${e.message}")
            }
        }
    }

    // -------------------------------------------------------------------- presentation

    private fun postNotification(entry: PendingRequest) {
        createChannel()
        val spec = entry.spec
        val who = buildString {
            append(spec.clientName)
            if (!spec.clientHost.isNullOrBlank()) append(" on ").append(spec.clientHost)
        }
        val transport = transportLabel(spec.transport.wire)
        val local = spec.transport == dev.tramp.core.TransportKind.LOCAL_IPC
        val verified = spec.transportIdentity?.takeIf { it.isNotBlank() }
        val open = PendingIntent.getActivity(
            appContext,
            entry.notificationId,
            Intent(appContext, AuthorisationActivity::class.java)
                .putExtra(AuthorisationActivity.EXTRA_PENDING_ID, spec.pendingId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setContentTitle(if (local) "Allow ${spec.clientName} to use MIDI?" else "TRAMP authorisation request")
            .setContentText("$who · $transport")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setAutoCancel(true)
            .setOngoing(false)
            .setDefaults(Notification.DEFAULT_ALL)
            .setPriority(Notification.PRIORITY_HIGH)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setStyle(
                Notification.BigTextStyle().bigText(
                    buildString {
                        if (local) {
                            append("Allow ").append(spec.clientName).append(" to access MIDI through TRAMP?\n")
                            append("Android application: ").append(verified?.substringBefore(':'))
                            append("\nYour decision is remembered. You can revoke access in TRAMP settings.")
                        } else {
                            append(who).append('\n')
                            append(transport)
                            if (verified != null) append(" · ").append("verified ").append(verified)
                            append('\n')
                            append("Verification code ").append(spec.verificationCode)
                            if (!spec.clientHost.isNullOrBlank()) {
                                append('\n').append("The application and computer names are supplied by the client.")
                            }
                        }
                    },
                ),
            )
            .addAction(action(spec.pendingId, ACTION_DENY, "Deny", entry.notificationId * 4 + 1))
            .addAction(action(spec.pendingId, ACTION_ALLOW, "Allow", entry.notificationId * 4 + 2))
        notifications.notify(entry.notificationId, builder.build())
    }

    private fun action(pendingId: String, action: String, label: String, requestCode: Int): Notification.Action {
        val intent = Intent(action)
            .setPackage(appContext.packageName)
            .putExtra(EXTRA_PENDING_ID, pendingId)
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, label, pendingIntent).build()
    }

    private fun createChannel() {
        val manager = notifications ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TRAMP authorisation",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Asks you to allow or deny a client that wants to use TRAMP"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    private fun ensureReceiver() {
        synchronized(lock) {
            if (receiver != null) return
            val created = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val id = intent?.getStringExtra(EXTRA_PENDING_ID) ?: return
                    when (intent.action) {
                        ACTION_ALLOW -> approve(id)
                        ACTION_DENY -> deny(id)
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(ACTION_ALLOW)
                addAction(ACTION_DENY)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(
                        created,
                        filter,
                        PERMISSION_AUTHORISE,
                        null,
                        Context.RECEIVER_NOT_EXPORTED,
                    )
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appContext.registerReceiver(created, filter, PERMISSION_AUTHORISE, null)
                }
                receiver = created
            } catch (e: SecurityException) {
                Log.w(TAG, "authorisation actions are unavailable: ${e.message}")
            }
        }
    }

    /** The requests an activity can present, newest first. */
    fun pendingRequests(): List<AuthorisationRequestSpec> = synchronized(lock) {
        pending.values.map { it.spec }.reversed()
    }

    fun stateOf(pendingId: String): AuthorisationState? = synchronized(lock) {
        pending[pendingId]?.state
    }

    private fun identityKey(spec: AuthorisationRequestSpec): String =
        listOf(spec.transport.wire, spec.transportIdentity ?: "-", spec.clientName.lowercase()).joinToString("|")

    private fun transportLabel(kind: String): String = when (kind) {
        "network" -> "Wi-Fi"
        "bluetooth" -> "Bluetooth"
        "usb" -> "USB"
        "local" -> "On this phone"
        else -> kind
    }

    companion object {
        private const val TAG = "TrampAuthorisation"
        const val CHANNEL_ID = "tramp-authorisation"
        const val ACTION_ALLOW = "dev.tramp.action.AUTHORISATION_ALLOW"
        const val ACTION_DENY = "dev.tramp.action.AUTHORISATION_DENY"
        const val EXTRA_PENDING_ID = "pending_id"
        const val PERMISSION_AUTHORISE = "dev.tramp.permission.AUTHORISE_CLIENT"
        private const val NOTIFICATION_BASE = 42100
        private const val MAX_PENDING = 3
        private const val COOLDOWN_MS = 30_000L

        @Volatile
        private var instance: RemoteAuthorisationManager? = null

        fun get(context: Context): RemoteAuthorisationManager =
            instance ?: synchronized(this) {
                instance ?: RemoteAuthorisationManager(context).also { instance = it }
            }
    }
}
