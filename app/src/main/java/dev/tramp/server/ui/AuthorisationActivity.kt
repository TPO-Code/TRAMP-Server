package dev.tramp.server.ui

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.tramp.core.AuthorisationRequestSpec
import dev.tramp.service.RemoteAuthorisationManager

/**
 * The activity-based fallback for an interactive authorisation request.
 *
 * It is opened from the authorisation notification and shows the same verified facts (transport
 * and link identity) and client-supplied claims (application and computer name) as the
 * notification, plus the verification code, with explicit Allow and Deny buttons. Android may
 * suppress notification actions on a locked device or when notifications are restricted; this
 * activity remains reachable from the notification and from the server's main window.
 */
class AuthorisationActivity : Activity() {
    private lateinit var manager: RemoteAuthorisationManager
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = RemoteAuthorisationManager.get(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val scroll = ScrollView(this)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        scroll.addView(list)
        scroll.applySystemBarInsets()
        setContentView(scroll)
        render(intent?.getStringExtra(EXTRA_PENDING_ID))
    }

    private fun render(focused: String?) {
        list.removeAllViews()
        list.addView(
            TextView(this).apply {
                text = "TRAMP authorisation"
                textSize = 22f
                gravity = Gravity.START
                setPadding(0, 0, 0, dp(8))
            },
        )
        val requests = manager.pendingRequests()
        if (requests.isEmpty()) {
            list.addView(
                TextView(this).apply {
                    text = "There is no pending request. It may already have been answered, " +
                        "expired, or cancelled by the client."
                    textSize = 16f
                },
            )
            addClose()
            return
        }
        val ordered = requests.sortedByDescending { it.pendingId == focused }
        for (request in ordered) addRequest(request)
        addClose()
    }

    private fun addRequest(request: AuthorisationRequestSpec) {
        if (request.transport == dev.tramp.core.TransportKind.LOCAL_IPC) {
            addLocalRequest(request)
            return
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        card.addView(
            TextView(this).apply {
                text = request.clientName
                textSize = 18f
            },
        )
        if (!request.clientHost.isNullOrBlank()) {
            card.addView(
                TextView(this).apply {
                    text = "Computer: ${request.clientHost} (supplied by the client)"
                    textSize = 14f
                },
            )
        }
        card.addView(
            TextView(this).apply {
                val transport = when (request.transport.wire) {
                    "network" -> "Wi-Fi"
                    "bluetooth" -> "Bluetooth"
                    "usb" -> "USB"
                    else -> request.transport.wire
                }
                val identity = request.transportIdentity?.takeIf { it.isNotBlank() }
                text = if (identity != null) {
                    "Transport: $transport (verified $identity)"
                } else {
                    "Transport: $transport"
                }
                textSize = 14f
            },
        )
        card.addView(
            TextView(this).apply {
                text = "Verification code: ${request.verificationCode}"
                textSize = 16f
            },
        )
        card.addView(
            TextView(this).apply {
                text = "The application name and computer name are supplied by the client. " +
                    "The transport identity and verification code are verified by this phone."
                textSize = 12f
            },
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row.addView(
            Button(this).apply {
                text = "Allow"
                setOnClickListener {
                    manager.approve(request.pendingId)
                    render(null)
                }
            },
        )
        row.addView(
            Button(this).apply {
                text = "Deny"
                setOnClickListener {
                    manager.deny(request.pendingId)
                    render(null)
                }
            },
        )
        card.addView(row)
        list.addView(card)
    }

    private fun addLocalRequest(request: AuthorisationRequestSpec) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, dp(16))
        }
        card.addView(TextView(this).apply {
            text = "Allow ${request.clientName} to access MIDI through TRAMP?"
            textSize = 22f
        })
        card.addView(TextView(this).apply {
            text = "Application: ${request.transportIdentity?.substringBefore(':')}\n\n" +
                "This lets the application receive your MIDI performance and send MIDI messages. " +
                "Android verified this application's identity.\n\n" +
                "Your decision is remembered. Change it at any time under Local application access in TRAMP."
            textSize = 16f
            setPadding(0, dp(16), 0, dp(16))
        })
        val row = LinearLayout(this)
        row.addView(Button(this).apply {
            text = "Allow"
            setOnClickListener {
                if (manager.approve(request.pendingId) && manager.pendingRequests().isEmpty()) finish()
                else render(null)
            }
        })
        row.addView(Button(this).apply {
            text = "Deny"
            setOnClickListener {
                if (manager.deny(request.pendingId) && manager.pendingRequests().isEmpty()) finish()
                else render(null)
            }
        })
        card.addView(row)
        list.addView(card)
    }

    private fun addClose() {
        val button = Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
        }
        list.addView(
            button,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) },
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_PENDING_ID = "pending_id"
    }
}
