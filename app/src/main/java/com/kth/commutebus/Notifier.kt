package com.kth.commutebus

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Calendar

object Notifier {
    private const val CH_INFO = "info"
    private const val CH_LEAVE = "leave"
    private const val CH_MORNING = "morning"
    const val MORNING_ID = 3

    private fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_INFO, "탑승 기록", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_LEAVE, "출발 알림", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_MORNING, "출근 시간 안내", NotificationManager.IMPORTANCE_LOW))
    }

    @SuppressLint("MissingPermission")
    private fun post(c: Context, ch: String, id: Int, title: String, text: String) {
        if (!Tracker.has(c, Manifest.permission.POST_NOTIFICATIONS) && Build.VERSION.SDK_INT >= 33) return
        channels(c)
        val open = PendingIntent.getActivity(
            c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(c, ch)
            .setSmallIcon(R.drawable.ic_stat_bus)
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true)
            .setPriority(if (ch == CH_LEAVE) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .build()
        NotificationManagerCompat.from(c).notify(id, n)
    }

    fun info(c: Context, title: String, text: String) = post(c, CH_INFO, 1, title, text)

    /** 출근 시간대에 떠 있는 안내: 몇 시에 나가면 어느 버스를 타는지. */
    fun morning(c: Context): Notification {
        channels(c)
        val s = Store.settings(c)
        val now = System.currentTimeMillis()
        val off = Store.getT(c, "wifiOff")
        val walk = if (off != 0L && Store.sameDay(off, now)) {
            Predictor.walking(Store.rides(c), s, now, off - DoorMath.DEFAULT)
        } else null
        val (title, text) = if (walk != null) walk.title to walk.text else {
            val up = Predictor.upcoming(Store.rides(c), s, now)
            val line = { p: Predictor.Plan -> "${Predictor.hm(p.leave)}에 나가면 ${Predictor.hm(p.bus)} 버스" }
            if (up.isEmpty()) "남은 출근버스가 없어요" to "기록된 배차 기준이에요."
            else line(up[0]) to (up.drop(1).take(2).joinToString("\n", transform = line).ifEmpty { "기록된 마지막 버스예요." })
        }
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(c, CH_MORNING)
            .setSmallIcon(R.drawable.ic_stat_bus).setContentTitle(title).setContentText(text.replace("\n", " · "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        // 버스까지 남은 시간은 시스템이 초 단위로 세어 줌 (앱이 깨어 있지 않아도 됨)
        walk?.bus?.let { m ->
            b.setWhen(now + ((m - Predictor.minOf(now)) * 60_000).toLong())
                .setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        return b.build()
    }

    @SuppressLint("MissingPermission")
    fun updateMorning(c: Context) {
        if (!Tracker.has(c, Manifest.permission.POST_NOTIFICATIONS) && Build.VERSION.SDK_INT >= 33) return
        NotificationManagerCompat.from(c).notify(MORNING_ID, morning(c))
    }

    fun setAlarm(c: Context, at: Long, pi: PendingIntent) {
        val am = c.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    private fun alarmPi(c: Context) = PendingIntent.getBroadcast(
        c, 10, Intent(c, AlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 다음 출근일의 '나갈 시각 - N분'에 알림 예약 (N은 앱이 배움). 주로 타는 버스를 정했을 때만. */
    fun scheduleNext(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        am.cancel(alarmPi(c))
        val s = Store.settings(c)
        if (!s.alarmOn) return
        val slot = s.fav ?: return
        val rides = Store.rides(c)
        val lead = Predictor.alertLead(rides).first
        val now = System.currentTimeMillis()
        for (day in 0..7) {
            val cal = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, day)
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            val dow = cal.get(Calendar.DAY_OF_WEEK)
            if (s.weekdaysOnly && (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY)) continue
            val p = Predictor.plan(rides, s, slot, dow)
            val at = cal.timeInMillis + ((p.leave - lead) * 60_000).toLong()
            if (at <= now + 30_000) continue
            setAlarm(c, at, alarmPi(c))
            Store.putT(c, "nextAlarm", at)
            return
        }
    }

    fun leaveNow(c: Context) {
        val s = Store.settings(c)
        val slot = s.fav ?: return
        val now = System.currentTimeMillis()
        // 이미 나갔거나 탔으면 울리지 않음
        val off = Store.getT(c, "wifiOff")
        if (Store.rodeToday(c, now) || (off != 0L && Store.sameDay(off, now))) return
        Store.putT(c, "alertAt", now)
        val p = Predictor.plan(Store.rides(c), s, slot, Predictor.dowOf(now))
        val range = if (p.ok) {
            val sm = Predictor.toM(slot)
            " (보통 ${Predictor.hm(sm + p.p10)}–${Predictor.hm(sm + p.p90)})"
        } else " (기록 부족 · 예정 시각 기준)"
        post(
            c, CH_LEAVE, 2,
            "${Predictor.hm(p.leave)}에 나가세요 · $slot 버스",
            "버스 예상 ${Predictor.hm(p.bus)}$range · 정류장까지 ${Math.round(p.walk)}분 잡음",
        )
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Notifier.leaveNow(c)
        Notifier.scheduleNext(c)
    }
}
