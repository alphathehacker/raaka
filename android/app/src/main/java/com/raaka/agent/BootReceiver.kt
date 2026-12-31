package com.raaka.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Auto-start after reboot: launches Raaka so it can auto-connect (only when
 * it was connected before and a token is saved; see RaakaApp). Android 10+
 * may block background activity starts, and HyperOS additionally requires
 * Autostart permission for Raaka in system settings; accessibility must
 * still be enabled by the user.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        runCatching {
            val launch = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(launch)
        }
    }
}
