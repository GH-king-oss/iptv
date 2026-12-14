package com.iptv.tv.data

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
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
        // 通知渠道是 API 26+ 才有的类：minSdk 23、MiTV3S 是安卓 6（API 23），
        // 无条件建渠道会在低版本上 NoClassDefFoundError 崩掉。渠道只在
        // SDK>=26 分支里建，NotificationChannel 的类引用不进低版本执行路径；
        // 下面 NotificationCompat.Builder(context, "reservation") 本身在
        // API 23–25 上会忽略渠道 id、照常发通知，不用换已废弃的无渠道构造。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel("reservation", "预约提醒", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        val open = Intent(context, MainActivity::class.java).apply {
            putExtra("jump_channel_id", channelId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, channelId.hashCode(), open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val note = NotificationCompat.Builder(context, "reservation")
            // API 23–25 没有渠道重要性，靠 priority 拿到和 IMPORTANCE_HIGH
            // 一样的横幅提醒；API>=26 时渠道重要性说了算，priority 被忽略，
            // 行为和原来一模一样。
            .setPriority(NotificationCompat.PRIORITY_HIGH)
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
