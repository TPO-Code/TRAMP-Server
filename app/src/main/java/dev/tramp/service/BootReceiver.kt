package dev.tramp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the server after an ordinary device reboot when — and only when — the operator left it
 * enabled.
 *
 * This is deliberately a *post-unlock* start: the server's access token, trusted client store and
 * TLS identity live in credential-protected storage, and the milestone forbids weakening that
 * storage to achieve an earlier start. The application is therefore not direct-boot aware, so
 * `BOOT_COMPLETED` is delivered after the first unlock and `LOCKED_BOOT_COMPLETED` is not
 * registered.
 *
 * An explicit stop clears the persisted flag, so a disabled server stays disabled across reboots.
 * A force-stop by the user is an Android-level restriction that no application can override.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            else -> return
        }
        val runtime = ServerRuntime.get(context.applicationContext)
        if (!runtime.settings.serverEnabled) {
            Log.i(TAG, "boot: the server is disabled; not starting")
            return
        }
        Log.i(TAG, "boot: starting the enabled server")
        try {
            TrampService.start(context)
        } catch (e: Exception) {
            // A background foreground-service start can be refused on some platform versions;
            // the operator can still start the server from the activity.
            Log.w(TAG, "boot: the platform refused to start the service: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "TrampBoot"
    }
}
