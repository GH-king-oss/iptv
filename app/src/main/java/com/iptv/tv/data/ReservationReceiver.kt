package com.iptv.tv.data

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.iptv.tv.ui.MainActivity

/**
 * 预约提醒：到点发一条通知，点通知打开 App 并切到对应频道。
 * App 在前台看电视时，主界面每 30 秒也会自己查一次到点的预约，直接弹确认框。
 */
class ReservationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val channelId = intent.getStringExtra("channel_id") ?: return
        val title = intent.getStringExtra("title") ?: return
        val channelName = intent.getStringExtra("channel_name") ?: ""
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("reservation", "预约提醒", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = Intent(context, MainActivity::class.java).apply {
            putExtra("jump_channel_id", channelId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, channelId.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val note = NotificationCompat.Builder(context, "reservation")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("《$title》开始了")
            .setContentText("$channelName 正在播，点击切换过去看")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(channelId.hashCode(), note)
    }

    companion object {
        /** 登记一个预约闹钟；取消时用同一个 requestCode 取消。 */
        fun schedule(context: Context, r: Reservation) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ReservationReceiver::class.java).apply {
                putExtra("channel_id", r.channelId)
                putExtra("channel_name", r.channelName)
                putExtra("title", r.title)
            }
            val pi = PendingIntent.getBroadcast(
                context, r.channelId.hashCode() + r.startMillis.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.startMillis, pi)
            }
        }

        fun cancel(context: Context, r: Reservation) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ReservationReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context, r.channelId.hashCode() + r.startMillis.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.cancel(pi)
        }
    }
}
