package com.music.manychord.data.sources

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.music.manychord.MainActivity
import com.music.manychord.R
import com.music.manychord.data.sources.lossless.LosslessProvider
import com.music.manychord.data.sources.lossless.LosslessReminders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android's half of [LosslessReminders]: an alarm at each lead renews the session
 * in the background, and a notification goes up if background renewal fails.
 */
object LosslessReminderAlarms {
    private const val CHANNEL_ID = "lossless_sessions"
    internal const val EXTRA_PROVIDER = "lossless_provider"
    internal const val EXTRA_MINUTES = "lossless_minutes"

    fun install(context: Context, scope: CoroutineScope) {
        val app = context.applicationContext
        LosslessReminders.watch(
            scope,
            cancel = { provider ->
                LosslessReminders.LEADS_MINUTES.forEach { alarms(app).cancel(alarm(app, provider, it)) }
            },
            schedule = { provider, minutes, at ->
                alarms(app).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(app, provider, minutes))
            },
        )
    }

    private fun alarms(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun alarm(context: Context, provider: LosslessProvider, minutes: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode(provider, minutes),
            Intent(context, LosslessReminderReceiver::class.java)
                .putExtra(EXTRA_PROVIDER, provider.id)
                .putExtra(EXTRA_MINUTES, minutes),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun requestCode(provider: LosslessProvider, minutes: Int): Int {
        val slot = (LosslessProvider.all.indexOf(provider).coerceAtLeast(0) + 1) * 10_000
        return slot + minutes.coerceIn(0, 9_999)
    }

    internal fun notifyFailed(context: Context, provider: LosslessProvider, minutes: Int) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Lossless sessions",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val open = PendingIntent.getActivity(
            context,
            requestCode(provider, minutes),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_PROVIDER, provider.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle("${provider.label} session expiring")
            .setContentText("Background renewal failed (${minutes}m left). Tap to renew.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(provider.id.hashCode(), notification) }
    }
}

class LosslessReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val provider = intent.getStringExtra(LosslessReminderAlarms.EXTRA_PROVIDER)
            ?.let(LosslessReminders::provider) ?: return
        val minutes = intent.getIntExtra(LosslessReminderAlarms.EXTRA_MINUTES, 0)
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val outcome = withTimeoutOrNull(8_000L) { LosslessReminders.renew(provider) }
                if (outcome == null || outcome is LosslessReminders.Outcome.Failed) {
                    LosslessReminderAlarms.notifyFailed(app, provider, minutes)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
