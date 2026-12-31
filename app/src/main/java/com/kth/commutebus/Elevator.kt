package com.kth.commutebus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 기압 한 점. 아래로 내려갈수록 커짐 (약 8.3m에 1hPa). */
data class Baro(val t: Long, val hPa: Double)

/** 이어서 걸은 한 묶음 (5초 넘게 쉬면 끊음). */
data class Burst(val from: Long, val to: Long, val n: Int)

/** 집 문을 나선 시각을 걸음에서 찾는다. (안드로이드 의존 없음 → 단위 테스트) */
object DoorMath {
    private const val PAUSE = 5_000L
    const val DEFAULT = 60_000L // 걸음을 못 잡은 날: 와이파이가 끊기기 1분 전에 나선 것으로 봄

    fun bursts(steps: List<Long>): List<Burst> {
        val out = ArrayList<Burst>()
        for (t in steps.sorted()) {
            val l = out.lastOrNull()
            if (l != null && t - l.to <= PAUSE) out[out.size - 1] = Burst(l.from, t, l.n + 1) else out += Burst(t, t, 1)
        }
        return out
    }

    /**
     * 와이파이가 끊기기(off) 직전에 마지막으로 걸은 묶음의 시작 = 문을 나서 엘리베이터 앞으로 간 때.
     * 그 뒤에는 엘리베이터를 기다리느라 걸음이 없음. 집 안에서부터 이어 걸었으면 마지막 20초만 침.
     */
    fun leftAt(b: List<Burst>, off: Long): Long? {
        val l = b.lastOrNull { it.n >= 4 && it.to >= off - 120_000L && it.to <= off + 15_000L } ?: return null
        return maxOf(l.from, l.to - 20_000L)
    }
}

/** 엘리베이터로 내려가기 시작한 시각을 기압에서 찾는다. (안드로이드 의존 없음 → 단위 테스트) */
object ElevatorMath {
    const val BEFORE = 6 * 60_000L
    const val AFTER = 4 * 60_000L
    private const val MIN_RISE = 2.5 // hPa ≈ 21m (7층쯤). 이보다 작으면 엘리베이터로 안 봄
    private const val LEFT_TOP = 0.25 // hPa ≈ 2m

    /** 와이파이가 끊긴 시각(off) 앞뒤에서, 맨 위층을 마지막으로 떠난 시각. 없으면 null. */
    fun descentStart(samples: List<Baro>, off: Long): Long? {
        val w = samples.filter { it.t in (off - BEFORE)..(off + AFTER) }.sortedBy { it.t }
        if (w.size < 20) return null
        // 5점 중앙값으로 튀는 값 제거
        val m = w.indices.map { i ->
            Baro(w[i].t, Predictor.quantile(w.subList(maxOf(0, i - 2), minOf(w.size, i + 3)).map { it.hPa }, 0.5))
        }
        val bottom = m.maxByOrNull { it.hPa } ?: return null
        val before = m.filter { it.t <= bottom.t }
        val top = before.minOf { it.hPa }
        if (bottom.hPa - top < MIN_RISE) return null
        return before.last { it.hPa <= top + LEFT_TOP }.t
    }
}

/** 아침 센서 기록: 기압·걸음·와이파이 세기. 메모리에 최근 것만 두고, 나설 때 앞뒤 몇 분만 폰에 남김(최근 10일). */
object MorningLog {
    private const val KEEP = 60 * 60_000L
    val baro = ArrayList<Baro>()
    val steps = ArrayList<Long>()
    val rssi = ArrayList<Pair<Long, Int>>()

    /** 1초에 하나만 둠: 폰에 따라 1초 간격을 부탁해도 훨씬 자주(S24+는 초당 13번) 보내서 앞쪽이 밀려남. */
    fun addBaro(b: Baro) {
        val l = baro.lastOrNull()
        if (l != null && b.t - l.t < 900) return
        baro.add(b); while (baro.size > 4000) baro.removeAt(0)
    }
    fun addStep(t: Long) { steps.add(t); while (steps.isNotEmpty() && steps[0] < t - KEEP) steps.removeAt(0) }
    fun addRssi(t: Long, v: Int) {
        if (rssi.lastOrNull()?.second != v) rssi.add(t to v)
        while (rssi.isNotEmpty() && rssi[0].first < t - KEEP) rssi.removeAt(0)
    }
    fun clear() { baro.clear(); steps.clear(); rssi.clear() }

    private fun file(c: Context) = File(c.filesDir, "morning.jsonl")

    /** 하루치 저장. 위치와 와이파이 이름은 넣지 않음. 시각은 와이파이가 끊긴 때를 0으로 한 초. */
    fun save(c: Context, off: Long, lift: Long?, arrive: Long, depart: Long) {
        if (off == 0L) return
        val r = (off - ElevatorMath.BEFORE)..(off + ElevatorMath.AFTER)
        val s = { t: Long -> (t - off) / 1000 }
        val b = baro.filter { it.t in r }
        val o = JSONObject().put("wifiOff", off).put("arrive", s(arrive)).put("depart", s(depart))
        lift?.let { o.put("lift", s(it)) }
        o.put("baro", JSONArray(b.filterIndexed { i, _ -> i % 3 == 0 }.map { "${s(it.t)}:${"%.2f".format(java.util.Locale.US, it.hPa)}" }))
        // 걸음은 탈 때까지 "시작~끝:걸음수" 묶음으로 (횡단보도에서 멈춘 구간이 보이도록)
        o.put("walks", JSONArray(DoorMath.bursts(steps.filter { it in r.first..depart }).map { "${s(it.from)}~${s(it.to)}:${it.n}" }))
        o.put("rssi", JSONArray(rssi.filter { it.first in r }.map { "${s(it.first)}:${it.second}" }))
        runCatching {
            val f = file(c)
            val old = if (f.exists()) f.readLines() else emptyList()
            f.writeText((old + o.toString()).takeLast(10).joinToString("\n"))
        }
    }

    /** build-9·10에서 잰 걷는 시간을 고침: 그때는 문을 나선 때를 와이파이가 끊기기 2분 전으로 어림했음. 한 번만 실행. */
    fun fixOldWalks(c: Context) {
        if (Store.getT(c, "walkFixed") != 0L) return
        val list = Store.rides(c)
        var n = 0
        for (line in text(c).lines()) runCatching {
            val o = JSONObject(line)
            val a = o.optJSONArray("steps") ?: return@runCatching
            val off = o.getLong("wifiOff")
            val st = List(a.length()) { off + a.getLong(it) * 1000 }
            val i = list.indexOfFirst { kotlin.math.abs(it.ts - (off + o.getLong("depart") * 1000)) < 3000 }
            if (i < 0 || list[i].walk == null) return@runCatching
            val left = DoorMath.leftAt(DoorMath.bursts(st), off) ?: (off - DoorMath.DEFAULT)
            list[i] = list[i].copy(left = left, walk = (off + o.getLong("arrive") * 1000 - left) / 60_000.0)
            n++
        }
        if (n > 0) Store.saveRides(c, list)
        Store.putT(c, "walkFixed", System.currentTimeMillis())
    }

    fun text(c: Context) = runCatching { file(c).readText() }.getOrDefault("")
    fun days(c: Context) = runCatching { file(c).readLines().size }.getOrDefault(0)
}
