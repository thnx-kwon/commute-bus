package com.kth.commutebus

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.util.Calendar

/**
 * 출근 시간대에만 켜지는 측정 서비스 (탑승이 기록되면 바로 꺼짐).
 *  - 집 와이파이가 끊기면 집을 나선 것으로 봄
 *  - 기압으로 엘리베이터가 내려가기 시작한 순간을 찾아 나선 시각을 더 정확히 잡음
 *  - 그때부터 탑승까지만 위치를 5초 간격으로 받아 정류장 도착·버스 출발 시각을 정확히 잼
 *  - 켜져 있는 동안 '몇 시에 나가면 어느 버스' 안내를 알림으로 보여 줌
 */
class MorningService : Service() {
    private val ui = Handler(Looper.getMainLooper())
    private val ssids = HashMap<Network, String?>()
    private var wifiCb: ConnectivityManager.NetworkCallback? = null
    private var gpsOn = false
    private var gpsUntil = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!shouldRun(this@MorningService)) { stopSelf(); return }
            Notifier.updateMorning(this@MorningService)
            ui.removeCallbacks(this)
            ui.postDelayed(this, 60_000L)
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = tick.run()
    }
    private val loc = object : LocationCallback() {
        override fun onLocationResult(r: LocationResult) { r.locations.forEach { onFix(it) } }
    }

    private val sensors = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val t = System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - e.timestamp) / 1_000_000L
            if (e.sensor.type == Sensor.TYPE_PRESSURE) MorningLog.addBaro(Baro(t, e.values[0].toDouble()))
            else MorningLog.addStep(t)
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!goForeground()) { stopSelf(); return }
        Track.clear(); MorningLog.clear()
        val now = System.currentTimeMillis()
        for (k in listOf("wifiOff", "near", "exit", "veh", "lift")) {
            if (!Store.sameDay(Store.getT(this, k), now)) Store.putT(this, k, 0)
        }
        ContextCompat.registerReceiver(this, screen, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
        watchWifi()
        // 기압 1초 간격, 걸음. 30초씩 모아 받아서 배터리를 아낌
        val sm = getSystemService(SensorManager::class.java)
        for (type in listOf(Sensor.TYPE_PRESSURE, Sensor.TYPE_STEP_DETECTOR)) {
            sm.getDefaultSensor(type)?.let { s -> runCatching { sm.registerListener(sensors, s, 1_000_000, 30_000_000, ui) } }
        }
        // 걷는 도중에 다시 켜진 경우 이어서 측정
        val from = maxOf(Store.getT(this, "wifiOff"), Store.getT(this, "near"))
        if (from != 0L && now - from < GPS_MAX) startGps()
        ui.postDelayed(tick, 60_000L)
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (!goForeground()) { stopSelf(); return START_NOT_STICKY }
        if (i?.action == ACT_NEAR) startGps()
        if (!shouldRun(this)) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    private fun goForeground() = runCatching {
        ServiceCompat.startForeground(
            this, Notifier.MORNING_ID, Notifier.morning(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        )
    }.onFailure { Store.putS(this, "svcErr", it.message ?: it.javaClass.simpleName) }
        .onSuccess { Store.putS(this, "svcErr", "") }.isSuccess

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screen) }
        getSystemService(SensorManager::class.java).unregisterListener(sensors)
        wifiCb?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        stopGps()
        super.onDestroy()
    }

    // ---------- 집 와이파이 ----------
    private fun watchWifi() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val cb = if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = wifiUp(n, c)
                override fun onLost(n: Network) = wifiDown(n)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = wifiUp(n, c)
                override fun onLost(n: Network) = wifiDown(n)
            }
        }
        cm.registerNetworkCallback(req, cb, ui)
        wifiCb = cb
    }

    @Suppress("DEPRECATION")
    private fun wifiUp(n: Network, c: NetworkCapabilities) {
        if (c.signalStrength != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
            MorningLog.addRssi(System.currentTimeMillis(), c.signalStrength)
        }
        if (n in ssids) return // 신호 세기만 바뀐 것
        val info = (c.transportInfo as? WifiInfo)
            ?: applicationContext.getSystemService(WifiManager::class.java).connectionInfo
        val ssid = info?.ssid?.takeIf { it.isNotBlank() && !it.contains("unknown ssid") }
        ssids[n] = ssid
        val left = Store.getT(this, "wifiOff") != 0L
        val home = Store.homeWifis(this)
        // 아직 나가지 않았을 때 붙어 있는 와이파이 = 집 와이파이 (공유기가 여러 대면 며칠 쓰면서 모두 익힘)
        if (!left && ssid != null) Store.addHomeWifi(this, ssid)
        if (left && (ssid == null || ssid in home) && Store.getT(this, "near") == 0L) {
            // 잠깐 끊겼거나 다시 집에 들어온 것 → 측정 취소
            Store.putT(this, "wifiOff", 0); stopGps(); Track.clear()
            Notifier.updateMorning(this)
        }
    }

    private fun wifiDown(n: Network) {
        if (n !in ssids) return
        val ssid = ssids.remove(n)
        if (ssid != null && ssid !in Store.homeWifis(this)) return
        if (Store.getT(this, "wifiOff") != 0L) return
        Store.putT(this, "wifiOff", System.currentTimeMillis())
        startGps()
        Notifier.updateMorning(this)
    }

    // ---------- 위치 ----------
    @SuppressLint("MissingPermission")
    private fun startGps() {
        gpsUntil = System.currentTimeMillis() + GPS_MAX
        if (gpsOn) return
        gpsOn = true
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L).setMinUpdateIntervalMillis(3_000L).build()
        runCatching {
            LocationServices.getFusedLocationProviderClient(this).requestLocationUpdates(req, loc, Looper.getMainLooper())
        }.onFailure { gpsOn = false }
    }

    private fun stopGps() {
        if (!gpsOn) return
        gpsOn = false
        LocationServices.getFusedLocationProviderClient(this).removeLocationUpdates(loc)
    }

    private fun onFix(l: Location) {
        if (!gpsOn) return
        val s = Store.settings(this)
        val lat = s.stopLat ?: return
        val lng = s.stopLng ?: return
        val now = System.currentTimeMillis()
        if (now > gpsUntil) { stopGps(); return }
        val t = now - (SystemClock.elapsedRealtimeNanos() - l.elapsedRealtimeNanos) / 1_000_000L
        val d = FloatArray(1)
        Location.distanceBetween(l.latitude, l.longitude, lat, lng, d)
        Track.add(Fix(t, d[0].toDouble(), if (l.hasSpeed()) l.speed.toDouble() else 0.0, if (l.hasAccuracy()) l.accuracy.toDouble() else 999.0, l.latitude, l.longitude))
        val b = TrackMath.boarding(Track.fixes, s.radius.toDouble()) ?: return
        Store.putT(this, "near", b.arrive); Store.putT(this, "exit", b.exit); Store.putT(this, "veh", b.fast)
        Tracker.evaluate(this)
    }

    companion object {
        const val ACT_NEAR = "near"
        private const val GPS_MAX = 40 * 60_000L

        fun shouldRun(c: Context): Boolean {
            val s = Store.settings(c)
            val now = System.currentTimeMillis()
            return s.trackingOn && s.stopLat != null && s.stopLng != null &&
                Tracker.permsOk(c) && Tracker.inWindow(s, now) && !Store.rodeToday(c, now)
        }

        fun start(c: Context, action: String? = null) {
            if (!shouldRun(c)) return
            runCatching { ContextCompat.startForegroundService(c, Intent(c, MorningService::class.java).setAction(action)) }
                .onFailure { Store.putS(c, "svcErr", it.message ?: it.javaClass.simpleName) }
        }

        fun stop(c: Context) { c.stopService(Intent(c, MorningService::class.java)) }

        private fun pi(c: Context) = PendingIntent.getBroadcast(
            c, 11, Intent(c, MorningReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        /** 다음 출근 시간대 시작에 맞춰 켜지도록 예약. */
        fun schedule(c: Context) {
            val am = c.getSystemService(AlarmManager::class.java)
            am.cancel(pi(c))
            val s = Store.settings(c)
            if (!s.trackingOn) return
            val now = System.currentTimeMillis()
            for (day in 0..7) {
                val m = Predictor.toM(s.w1)
                val cal = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_YEAR, day)
                    set(Calendar.HOUR_OF_DAY, m / 60); set(Calendar.MINUTE, m % 60)
                    set(Calendar.SECOND, 5); set(Calendar.MILLISECOND, 0)
                }
                val dow = cal.get(Calendar.DAY_OF_WEEK)
                if (s.weekdaysOnly && (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY)) continue
                if (cal.timeInMillis <= now) continue
                Notifier.setAlarm(c, cal.timeInMillis, pi(c))
                return
            }
        }
    }
}

class MorningReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        MorningService.start(c)
        MorningService.schedule(c)
    }
}
