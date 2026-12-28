package com.kth.commutebus

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import java.util.Calendar
import kotlin.math.abs

/**
 * 탑승 감지
 *  - 정류장 지오펜스 진입(near) → 이탈(exit)
 *  - 차량 탑승 인식 IN_VEHICLE 진입(veh)
 *  출근 시간대에 exit 와 veh 가 10분 안에 함께 일어나면 탑승으로 기록.
 *  기록 시각 = 정류장 앞에 마지막으로 있던 시각(MorningService가 모은 위치), 없으면 둘 중 이른 쪽.
 *  걷는 시간 = 엘리베이터 출발(없으면 집 와이파이 끊김) - 2분 → 정류장 도착.
 */
object Tracker {
    private const val WINDOW = 10 * 60_000L
    private const val DOOR = 120_000L         // 현관문 → 엘리베이터 출발(기다림 포함) 여유. 아침 기록이 쌓이면 조정
    private const val MAX_WALK = 25 * 60_000L // 이보다 길면 바로 버스 타러 간 게 아님

    fun has(c: Context, p: String) =
        ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED

    fun permsOk(c: Context) =
        has(c, Manifest.permission.ACCESS_FINE_LOCATION) &&
            has(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION) &&
            has(c, Manifest.permission.ACTIVITY_RECOGNITION)

    private fun pi(c: Context, cls: Class<out BroadcastReceiver>, code: Int) =
        PendingIntent.getBroadcast(
            c, code, Intent(c, cls),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )

    /** 감지 등록. 성공/실패 메시지를 콜백으로. */
    @SuppressLint("MissingPermission")
    fun start(c: Context, done: (String) -> Unit = {}) {
        val s = Store.settings(c)
        if (!s.trackingOn) { stop(c); done("자동 기록 꺼짐"); return }
        if (s.stopLat == null || s.stopLng == null) { done("정류장 위치를 먼저 정하세요"); return }
        if (!permsOk(c)) { done("권한이 부족해요 (위치 '항상 허용', 신체 활동)"); return }

        val fence = Geofence.Builder()
            .setRequestId("stop")
            .setCircularRegion(s.stopLat, s.stopLng, s.radius.toFloat())
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
            .build()
        val req = GeofencingRequest.Builder()
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofence(fence).build()
        val gpi = pi(c, GeofenceReceiver::class.java, 1)
        val gc = LocationServices.getGeofencingClient(c)
        gc.removeGeofences(gpi).addOnCompleteListener {
            gc.addGeofences(req, gpi)
                .addOnSuccessListener { done("자동 기록 켜짐") }
                .addOnFailureListener { e -> done("지오펜스 등록 실패: ${e.message} (위치·Google 위치 정확도 켜기)") }
        }

        val tr = listOf(
            ActivityTransition.Builder()
                .setActivityType(DetectedActivity.IN_VEHICLE)
                .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build(),
        )
        ActivityRecognition.getClient(c)
            .requestActivityTransitionUpdates(ActivityTransitionRequest(tr), pi(c, ActivityReceiver::class.java, 2))
    }

    @SuppressLint("MissingPermission")
    fun stop(c: Context) {
        LocationServices.getGeofencingClient(c).removeGeofences(pi(c, GeofenceReceiver::class.java, 1))
        if (has(c, Manifest.permission.ACTIVITY_RECOGNITION)) {
            ActivityRecognition.getClient(c).removeActivityTransitionUpdates(pi(c, ActivityReceiver::class.java, 2))
        }
    }

    fun inWindow(s: Settings, ts: Long): Boolean {
        val m = Predictor.minOf(ts)
        if (m < Predictor.toM(s.w1) || m > Predictor.toM(s.w2)) return false
        if (s.weekdaysOnly) {
            val d = Predictor.dowOf(ts)
            if (d == Calendar.SATURDAY || d == Calendar.SUNDAY) return false
        }
        return true
    }

    data class Measured(val left: Long, val walk: Double?, val alert: Long)

    /** 오늘 집을 나선 시각, 정류장까지 걸은 시간, 출발 알림이 울린 시각. ts = 버스 출발 시각 */
    fun measure(c: Context, s: Settings, ts: Long): Measured {
        val off = Store.getT(c, "wifiOff")
        val near = Store.getT(c, "near")
        // 정류장 도착: 위치 기록 우선. 없으면 반경에 들어온 시각 + 반경만큼 걷는 시간(초속 1.2m)
        val arrive = TrackMath.arrival(Track.fixes, s.radius.toDouble())
            ?: if (near != 0L) minOf(near + (s.radius / 1.2 * 1000).toLong(), ts) else 0L
        if (off == 0L || arrive <= off || arrive > ts || arrive - off > MAX_WALK || !Store.sameDay(off, ts)) {
            return Measured(0L, null, 0L)
        }
        // 엘리베이터가 내려가기 시작한 시각이 있으면 그걸로 (와이파이는 내려가는 도중에 늦게 끊김)
        val lift = ElevatorMath.descentStart(MorningLog.baro, off)?.takeIf { it < arrive }
        Store.putT(c, "lift", lift ?: 0L)
        MorningLog.save(c, off, lift, arrive, ts)
        val left = minOf(lift ?: off, off) - DOOR
        val al = Store.getT(c, "alertAt")
        return Measured(left, (arrive - left) / 60_000.0, if (al != 0L && Store.sameDay(al, ts)) al else 0L)
    }

    /** 탑승이 기록된 뒤 정리: 측정 서비스 끄고 오늘 위치 지움. */
    fun finish(c: Context) {
        MorningService.stop(c); Track.clear(); MorningLog.clear()
    }

    const val LEARN_STOP = 3

    /** 탄 자리가 3번 이상 모이면 정류장 위치·반경을 실제에 맞춤 (10m 넘게 다를 때만). */
    private fun applyLearnedStop(c: Context) {
        val s = Store.settings(c)
        val lat = s.stopLat ?: return
        val lng = s.stopLng ?: return
        val l = TrackMath.learnStop(Store.rides(c), s.stopSetAt) ?: return
        if (l.n < LEARN_STOP) return
        if (TrackMath.meters(l.lat, l.lng, lat, lng) < 10 && l.radius == s.radius) return
        Store.saveSettings(c, s.copy(stopLat = l.lat, stopLng = l.lng, radius = l.radius))
        start(c)
    }

    const val LEARN_STOP = 3

    /** 탄 자리가 3번 이상 모이면 정류장 위치·반경을 실제에 맞춤 (10m 넘게 다를 때만). */
    private fun applyLearnedStop(c: Context) {
        val s = Store.settings(c)
        val lat = s.stopLat ?: return
        val lng = s.stopLng ?: return
        val l = TrackMath.learnStop(Store.rides(c), s.stopSetAt) ?: return
        if (l.n < LEARN_STOP) return
        if (TrackMath.meters(l.lat, l.lng, lat, lng) < 10 && l.radius == s.radius) return
        Store.saveSettings(c, s.copy(stopLat = l.lat, stopLng = l.lng, radius = l.radius))
        start(c)
    }

    /** 조건이 갖춰지면 탑승 기록. 리시버들이 이벤트마다 호출. */
    fun evaluate(c: Context) {
        val s = Store.settings(c)
        val near = Store.getT(c, "near")
        val exit = Store.getT(c, "exit")
        val veh = Store.getT(c, "veh")
        if (exit == 0L) return
        val now = System.currentTimeMillis()

        // 출근 시간대가 아니거나, 정류장에 머문 적 없이 이탈만 왔으면 버림
        if (!inWindow(s, exit) || near == 0L || near > exit || exit - near > 3 * 3600_000L) {
            Store.putT(c, "exit", 0); return
        }
        val vehOk = veh != 0L && abs(veh - exit) <= WINDOW
        if (s.requireVehicle && !vehOk) {
            if (now - exit > 2 * WINDOW) Store.putT(c, "exit", 0) // 너무 오래 기다림 → 포기
            return
        }
        // 위치를 5초 간격으로 모은 날은 정류장 도착·출발을 그걸로 맞추고, 아니면 감지 시각을 씀
        val track = TrackMath.boarding(Track.fixes, s.radius.toDouble())
        val ts = track?.depart ?: if (vehOk) minOf(exit, veh) else exit
        val m = measure(c, s, ts)
        Store.putT(c, "exit", 0); Store.putT(c, "veh", 0); Store.putT(c, "near", 0)
        val r = Store.addRide(c, ts, "auto", m.left, m.walk, m.alert, track?.spot) ?: return
        finish(c)
        applyLearnedStop(c)
        val walk = m.walk
        val d = Predictor.minOf(r.ts) - Predictor.toM(r.slot)
        val w = walk?.let { " · 걸은 시간 ${"%.0f".format(it)}분" } ?: ""
        Notifier.info(c, "탑승 기록 ${Predictor.hm(Predictor.minOf(r.ts))}",
            "${r.slot} 버스 (${if (d >= 0) "+" else ""}${d.toInt()}분)$w · 틀렸으면 앱에서 고치세요")
    }
}

class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val e = GeofencingEvent.fromIntent(i) ?: return
        if (e.hasError()) return
        val t = e.triggeringLocation?.time ?: System.currentTimeMillis()
        if (e.triggeringGeofences?.none { it.requestId == "stop" } != false) return
        when (e.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> {
                Store.putT(c, "near", t)
                MorningService.start(c, MorningService.ACT_NEAR)
            }
            Geofence.GEOFENCE_TRANSITION_EXIT -> { Store.putT(c, "exit", t); Tracker.evaluate(c) }
        }
    }
}

class ActivityReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (!ActivityTransitionResult.hasResult(i)) return
        val r = ActivityTransitionResult.extractResult(i) ?: return
        for (ev in r.transitionEvents) {
            if (ev.activityType == DetectedActivity.IN_VEHICLE &&
                ev.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
            ) {
                // 이벤트 실제 발생 시각(부팅 기준)을 벽시계로 변환
                val ago = (SystemClock.elapsedRealtimeNanos() - ev.elapsedRealTimeNanos) / 1_000_000L
                Store.putT(c, "veh", System.currentTimeMillis() - ago)
            }
        }
        Tracker.evaluate(c)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Tracker.start(c)       // 재부팅하면 지오펜스가 지워지므로 다시 등록
        Notifier.scheduleNext(c)
        MorningService.schedule(c)
        MorningService.start(c)
    }
}
