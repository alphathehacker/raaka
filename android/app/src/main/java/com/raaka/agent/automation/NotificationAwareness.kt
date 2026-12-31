package com.raaka.agent.automation

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.raaka.agent.data.NotificationUpdatePayload
import java.time.Instant

/** Pure redaction for notification title/text (mirrors backend relay_memory). */
object NotificationRedaction {
    private val markers = listOf(
        "password", "passcode", "otp", "one-time", "verification code",
        "cvv", "upi pin", "enter pin", "bank", "seed phrase",
    )
    private val codeRegex = Regex("""\b\d{4,8}\b""")

    fun redact(text: String): String {
        val capped = text.take(300)
        val lowered = capped.lowercase()
        return if (markers.any { it in lowered }) {
            codeRegex.replace(capped, "[REDACTED]")
        } else {
            capped
        }
    }
}

/**
 * Notification awareness: forwards posted notifications (app/title/text,
 * capped + OTP-redacted) to the backend while connected. Inactive until the
 * user grants Notification Access in Android settings; toggle in Raaka
 * Settings ("Notification awareness", default ON) also gates sending.
 */
class RaakaNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val appName = runCatching {
            val info = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault("")
        val payload = NotificationUpdatePayload(
            packageName = sbn.packageName,
            appName = appName.take(128),
            title = NotificationRedaction.redact(title),
            text = NotificationRedaction.redact(text),
            postedAt = Instant.ofEpochMilli(sbn.postTime).toString(),
        )
        listener?.invoke(payload)
    }

    companion object {
        /** Set by RaakaApp; null when disconnected / toggle off. */
        @Volatile
        var listener: ((NotificationUpdatePayload) -> Unit)? = null
    }
}
