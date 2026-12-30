package com.kth.commutebus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * 탑승 기록 하나.
 * ts   = 버스 출발(정류장 이탈) 시각
 * left = 집을 나선 시각 (엘리베이터 출발 또는 와이파이 끊김 - 2분), 모르면 0
 * walk = 집 나섬 → 정류장 도착 (분), 모르면 null
 * alert = 그날 출발 알림이 울린 시각, 없으면 0
 * lat,lng = 버스를 기다린 자리 (정류장 위치·반경 학습용), 모르면 null
 */
data class Ride(
    val ts: Long, var slot: String, val src: String,
    val left: Long = 0L, val walk: Double? = null, val alert: Long = 0L,
    val lat: Double? = null, val lng: Double? = null,
)

data class Settings(
    // 기본 배차: 2026-11~12 탑승 기록에서 찾은 실제 출발 시각 (설정에서 수정)
    val slots: List<String> = listOf("07:00", "07:10", "07:41", "07:52", "08:14", "08:22", "08:35", "08:43", "09:08"),
    val noSlots: List<String> = emptyList(), // 직접 지운 배차 — 앱이 다시 넣지 않음
    val walk: Int = 5,             // 걷는 시간(분) — 아직 한 번도 못 쟀을 때만 사용
    val safe: Double = 0.1,        // 0.1 = 10번 중 9번 탑승, 0.25, 0.5
    val w1: String = "05:50",      // 자동 기록 허용 시간대
    val w2: String = "09:45",
    val weekdaysOnly: Boolean = true,
    val requireVehicle: Boolean = true, // 반경 이탈 + 차량 탑승 둘 다 있어야 기록
    val fav: String? = null,       // 주로 타는 버스
    val stopLat: Double? = null,
    val stopLng: Double? = null,
    val radius: Int = 100,
    val stopSetAt: Long = 0L,      // 정류장을 직접 정한 시각 — 이후 탑승만 위치 학습에 사용
    val alarmOn: Boolean = true,
    val trackingOn: Boolean = false,
    val ghToken: String = "",      // 비공개 저장소 업데이트용 읽기 전용 토큰
)

object Store {
    private const val P = "bus"
    private fun prefs(c: Context) = c.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun rides(c: Context): MutableList<Ride> {
        val arr = JSONArray(prefs(c).getString("rides", "[]"))
        return MutableList(arr.length()) {
            val o = arr.getJSONObject(it)
            rideOf(o)
        }
    }

    private fun rideOf(o: JSONObject) = Ride(
        o.getLong("ts"), o.getString("slot"), o.optString("src", "manual"),
        o.optLong("left", 0L), if (o.has("walk")) o.getDouble("walk") else null, o.optLong("alert", 0L),
        optD(o, "lat"), optD(o, "lng"),
    )

    fun saveRides(c: Context, list: List<Ride>) {
        val arr = JSONArray()
        list.sortedBy { it.ts }.forEach {
            val o = JSONObject().put("ts", it.ts).put("slot", it.slot).put("src", it.src)
            if (it.left != 0L) o.put("left", it.left)
            it.walk?.let { w -> o.put("walk", w) }
            if (it.alert != 0L) o.put("alert", it.alert)
            if (it.lat != null && it.lng != null) o.put("lat", it.lat).put("lng", it.lng)
            arr.put(o)
        }
        prefs(c).edit().putString("rides", arr.toString()).apply()
    }

    /** 20분 안에 기존 기록이 있으면 null(중복). */
    fun addRide(c: Context, ts: Long, src: String, left: Long = 0L, walk: Double? = null, alert: Long = 0L, spot: TrackMath.Spot? = null): Ride? {
        val list = rides(c)
        if (list.any { kotlin.math.abs(it.ts - ts) < 20 * 60_000L }) return null
        val s = settings(c)
        val r = Ride(ts, Predictor.slotFor(Predictor.minOf(ts), s.slots), src, left, walk, alert, spot?.lat, spot?.lng)
        list.add(r)
        saveRides(c, list)
        Notifier.scheduleNext(c)
        return r
    }

    fun removeRide(c: Context, ts: Long) {
        val list = rides(c); list.removeAll { it.ts == ts }; saveRides(c, list); Notifier.scheduleNext(c)
    }

    /** 새로 다니거나 시각이 바뀐 버스를 시간표에 반영. 바뀐 내용을 글로 돌려줌(없으면 null). */
    fun learnSlots(c: Context): String? {
        val s = settings(c)
        val list = rides(c)
        val l = Predictor.learnSlots(list.filter { Tracker.inWindow(s, it.ts) }, s.slots, s.noSlots) ?: return null
        list.forEach { r -> r.slot = l.assign[r.ts] ?: l.moved[r.slot] ?: r.slot }
        saveRides(c, list)
        saveSettings(c, s.copy(slots = l.slots, fav = s.fav?.let { l.moved[it] ?: it }))
        val msg = (l.added.map { "$it 버스 추가" } + l.moved.map { "${it.key} → ${it.value} 변경" }).joinToString(", ")
        putS(c, "slotNote", msg); putT(c, "slotNote", System.currentTimeMillis())
        Notifier.scheduleNext(c)
        return msg
    }

    /** 배차 시각이 바뀌면 모든 기록을 새 배차에 다시 붙임. */
    fun reassign(c: Context, slots: List<String>) {
        val list = rides(c)
        list.forEach { it.slot = Predictor.slotFor(Predictor.minOf(it.ts), slots) }
        saveRides(c, list)
    }

    private fun optD(o: JSONObject, k: String) = if (o.has(k) && !o.isNull(k)) o.getDouble(k) else null

    fun settings(c: Context): Settings {
        val raw = prefs(c).getString("settings", null) ?: return Settings()
        return parseSettings(JSONObject(raw))
    }

    private fun parseSettings(o: JSONObject): Settings {
        val d = Settings()
        val sl = o.optJSONArray("slots")
        return Settings(
            slots = if (sl != null) List(sl.length()) { sl.getString(it) } else d.slots,
            noSlots = o.optJSONArray("noSlots")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(),
            walk = o.optInt("walk", d.walk),
            safe = o.optDouble("safe", d.safe),
            w1 = o.optString("w1", d.w1),
            w2 = o.optString("w2", d.w2),
            weekdaysOnly = o.optBoolean("weekdaysOnly", d.weekdaysOnly),
            requireVehicle = o.optBoolean("requireVehicle", d.requireVehicle),
            fav = if (o.has("fav") && !o.isNull("fav")) o.getString("fav") else null,
            stopLat = optD(o, "stopLat"), stopLng = optD(o, "stopLng"),
            radius = o.optInt("radius", d.radius),
            stopSetAt = o.optLong("stopSetAt", 0L),
            alarmOn = o.optBoolean("alarmOn", d.alarmOn),
            trackingOn = o.optBoolean("trackingOn", d.trackingOn),
            ghToken = o.optString("ghToken", ""),
        )
    }

    fun saveSettings(c: Context, s: Settings) {
        prefs(c).edit().putString("settings", settingsJson(s).toString()).apply()
    }

    private fun settingsJson(s: Settings): JSONObject {
        val o = JSONObject()
            .put("slots", JSONArray(s.slots)).put("noSlots", JSONArray(s.noSlots))
            .put("walk", s.walk).put("safe", s.safe)
            .put("w1", s.w1).put("w2", s.w2)
            .put("weekdaysOnly", s.weekdaysOnly).put("requireVehicle", s.requireVehicle)
            .put("radius", s.radius).put("stopSetAt", s.stopSetAt)
            .put("alarmOn", s.alarmOn)
            .put("trackingOn", s.trackingOn)
            .put("ghToken", s.ghToken)
        s.fav?.let { o.put("fav", it) }
        s.stopLat?.let { o.put("stopLat", it) }
        s.stopLng?.let { o.put("stopLng", it) }
        return o
    }

    /** 전체 백업: 설정(정류장 좌표, 배차 등) + 탑승 기록. 토큰은 빼고 내보냄. */
    fun exportAll(c: Context): String {
        val st = settingsJson(settings(c)).apply { remove("ghToken") }
        return JSONObject()
            .put("app", "commute-bus").put("v", 1)
            .put("settings", st)
            .put("rides", JSONArray(prefs(c).getString("rides", "[]")))
            .toString()
    }

    /** 전체 백업 복원: 설정은 백업 것으로 바꾸고(토큰은 지금 것 유지), 기록은 합침. 합친 기록 수를 돌려줌. */
    fun importAll(c: Context, text: String): Int {
        val o = JSONObject(text.trim())
        require(o.optString("app") == "commute-bus") { "출근버스 백업이 아니에요" }
        val cur = settings(c)
        val st = parseSettings(o.getJSONObject("settings")).copy(ghToken = cur.ghToken)
        saveSettings(c, st)
        val list = rides(c)
        val arr = o.getJSONArray("rides")
        var n = 0
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val ts = r.getLong("ts")
            if (list.any { kotlin.math.abs(it.ts - ts) < 20 * 60_000L }) continue
            list += rideOf(r)
            n++
        }
        saveRides(c, list)
        reassign(c, st.slots)
        return n
    }

    // 감지 상태 (집 와이파이 끊김, 정류장 진입/이탈, 차량 탑승 시각)
    fun getT(c: Context, k: String) = prefs(c).getLong("t_$k", 0L)
    fun putT(c: Context, k: String, v: Long) = prefs(c).edit().putLong("t_$k", v).apply()
    fun getS(c: Context, k: String) = prefs(c).getString("s_$k", "") ?: ""
    fun putS(c: Context, k: String, v: String) = prefs(c).edit().putString("s_$k", v).apply()

    // 집 와이파이 이름: 폰 안에만 두고 백업에도 넣지 않음
    fun homeWifis(c: Context): Set<String> = prefs(c).getStringSet("homeWifis", emptySet()) ?: emptySet()
    fun addHomeWifi(c: Context, ssid: String) {
        val cur = homeWifis(c)
        if (ssid !in cur) prefs(c).edit().putStringSet("homeWifis", (cur + ssid)).apply()
    }

    fun sameDay(a: Long, b: Long): Boolean {
        val x = Calendar.getInstance().apply { timeInMillis = a }
        val y = Calendar.getInstance().apply { timeInMillis = b }
        return x.get(Calendar.YEAR) == y.get(Calendar.YEAR) && x.get(Calendar.DAY_OF_YEAR) == y.get(Calendar.DAY_OF_YEAR)
    }

    fun rodeToday(c: Context, now: Long) = rides(c).any { sameDay(it.ts, now) && it.ts <= now + 60_000L }
}
