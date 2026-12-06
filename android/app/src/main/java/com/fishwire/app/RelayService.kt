package com.fishwire.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** Keeps the relay running while the app is in the background: turn it on, forget it, get paid. */
class RelayService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        Wallet.load(this); Chain.load(this); Relay.start(this)
        channels(this)
        val n = ongoing(this, "Earning on every payment you carry")
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(ID, n)
        return START_STICKY
    }

    companion object {
        private const val ID = 1
        private const val CH = "relay"
        private const val CH_PAID = "paid"

        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, RelayService::class.java))

        private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        private fun channels(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            nm(ctx).createNotificationChannel(NotificationChannel(CH, "Relay status", NotificationManager.IMPORTANCE_LOW))
            nm(ctx).createNotificationChannel(NotificationChannel(CH_PAID, "Relay earnings", NotificationManager.IMPORTANCE_HIGH))
        }

        private fun open(ctx: Context) = PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

        private fun ongoing(ctx: Context, text: String): Notification = NotificationCompat.Builder(ctx, CH)
            .setSmallIcon(R.drawable.ic_stat_fw).setContentTitle("Fishwire relay is on").setContentText(text)
            .setOngoing(true).setContentIntent(open(ctx)).setColor(0xFF1F6FB2.toInt()).build()

        /** Refresh the always-on line, e.g. "Earned 0.00018 OKB so far". */
        fun status(ctx: Context, text: String) { channels(ctx); try { nm(ctx).notify(ID, ongoing(ctx, text)) } catch (_: Exception) {} }

        /** Heads-up when a delivery this phone carried is paid. */
        fun paid(ctx: Context, text: String) {
            channels(ctx)
            try {
                nm(ctx).notify(2, NotificationCompat.Builder(ctx, CH_PAID).setSmallIcon(R.drawable.ic_stat_fw)
                    .setContentTitle("You got paid").setContentText(text).setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH).setContentIntent(open(ctx)).setColor(0xFF1F6FB2.toInt()).build())
            } catch (_: Exception) {}
        }
    }
}
