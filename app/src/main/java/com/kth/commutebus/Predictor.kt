package com.kth.commutebus

import java.util.Calendar
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 나갈 시각 예측
 *  1) 배차(예: 07:15)마다 과거 탑승 기록의 "지연(분) = 실제 탑승 - 예정"을 모은다 (최근 40개).
 *     같은 요일 기록이 4개 이상이면 그 요일 것만 쓴다.
 *  2) 예상 도착 = 예정 + 지연의 중앙값
 *  3) 집 출발 = 예정 + (지연 - 집 문에서 정류장까지 걸린 시간)의 하위 분위수(확실도)
 *     걸린 시간은 매일 잰 값(엘리베이터·신호 포함)을 그대로 씀. 버스가 이른 날과 길이 막힌 날을
 *     모두 짝지어 하위 10%를 쓰므로 10번 중 9번은 탄다. 3번 재기 전에는 하나의 값으로 뺌.
 *  기록이 3개 미만이면 예정 시각 - 걷는 시간 - 2분.
 */
object Predictor {
    fun toM(s: String): Int {
        val p = s.trim().split(":")
        return p[0].toInt() * 60 + (p.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    fun hm(m: Double): String {
        val t = ((m.roundToInt() % 1440) + 1440) % 1440
        return "%02d:%02d".format(t / 60, t % 60)
    }

    fun minOf(ts: Long): Double {
        val c = Calendar.getInstance().apply { timeInMillis = ts }
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) + c.get(Calendar.SECOND) / 60.0
    }

    fun dowOf(ts: Long) = Calendar.getInstance().apply { timeInMillis = ts }.get(Calendar.DAY_OF_WEEK)

    /** 탑승 시각 m 이 어느 배차인지: (m + 3분) 이전의 가장 늦은 배차. */
    fun slotFor(m: Double, slots: List<String>): String {
        val sorted = slots.sortedBy { toM(it) }
        return sorted.lastOrNull { toM(it) <= m + 3 } ?: sorted.first()
    }

    fun quantile(a: List<Double>, p: Double): Double {
        if (a.isEmpty()) return Double.NaN
        val b = a.sorted()
        val i = (b.size - 1) * p
        val lo = floor(i).toInt()
        val hi = ceil(i).toInt()
        return b[lo] + (b[hi] - b[lo]) * (i - lo)
    }

    /**
     * 시간표를 모를 때: 탑승 기록(시각만)을 모아 실제 배차를 추정.
     * 하루 중 시각으로 정렬해서 3분 넘게 비는 곳에서 끊고,
     * 2번 이상 탄 묶음마다 중앙값을 배차 시각으로 본다.
     */
    fun discoverSlots(rides: List<Ride>, gap: Double = 3.0, minCount: Int = 2): List<String> {
        val ms = rides.map { minOf(it.ts) }.sorted()
        if (ms.isEmpty()) return emptyList()
        val groups = mutableListOf(mutableListOf(ms[0]))
        for (i in 1 until ms.size) {
            if (ms[i] - ms[i - 1] > gap) groups.add(mutableListOf())
            groups.last().add(ms[i])
        }
        return groups.filter { it.size >= minCount }
            .map { hm(quantile(it, 0.5)) }.distinct()
    }

    /** 가장 가까운 배차 (추정 배차에 기록을 다시 붙일 때). */
    fun nearestSlot(m: Double, slots: List<String>) =
        slots.minByOrNull { kotlin.math.abs(toM(it) - m) } ?: slots.first()

    data class Plan(
        val slot: String, val n: Int, val basis: String, val ok: Boolean,
        val bus: Double, val leave: Double,
        val p10: Double, val med: Double, val p90: Double, val delays: List<Double>,
        val walk: Double = 0.0, val walkN: Int = 0,
    )

    /** 최근 20번 잰 집 문 → 정류장 시간(분). 엘리베이터·횡단보도 신호에 걸린 시간이 모두 들어 있음. */
    fun walks(rides: List<Ride>) = rides.filter { it.walk != null }.sortedByDescending { it.ts }.take(20).map { it.walk!! }

    /** 집 문 → 정류장에 잡아 둘 시간: 고른 확실도만큼의 날을 덮는 값. 1~2번뿐이면 그중 긴 쪽, 없으면 임시값. */
    fun walkFor(rides: List<Ride>, s: Settings): Pair<Double, Int> {
        val w = walks(rides)
        if (w.isEmpty()) return s.walk.toDouble() to 0
        if (w.size < 3) return w.max() to w.size
        return quantile(w, 1 - s.safe) to w.size
    }

    /**
     * 출발 알림을 나갈 시각 몇 분 전에 울릴지: 알림이 울리고 실제로 집을 나서기까지 걸린 시간에서 배움.
     * 최근 20번의 75% 분위수(2~15분). 3번 모이기 전에는 3분.
     */
    fun alertLead(rides: List<Ride>): Pair<Double, Int> {
        val r = rides.filter { it.alert != 0L && it.left > it.alert && it.left - it.alert <= 20 * 60_000L }
            .sortedByDescending { it.ts }.take(20).map { (it.left - it.alert) / 60_000.0 }
        if (r.size < 3) return 3.0 to r.size
        return quantile(r, 0.75).coerceIn(2.0, 15.0) to r.size
    }

    /** 지금 나가면 탈 수 있는 버스들 (나갈 시각이 아직 안 지난 것, 빠른 순). */
    fun upcoming(rides: List<Ride>, s: Settings, now: Long): List<Plan> {
        val nm = minOf(now).toInt()
        return s.slots.sortedBy { toM(it) }.map { plan(rides, s, it, dowOf(now)) }.filter { it.leave >= nm }
    }

    private val DAYS = arrayOf("", "일", "월", "화", "수", "목", "금", "토")

    fun plan(rides: List<Ride>, s: Settings, slot: String, dow: Int): Plan {
        val sm = toM(slot).toDouble()
        val all = rides.filter { it.slot == slot }.sortedByDescending { it.ts }.take(40)
        val same = all.filter { dowOf(it.ts) == dow }
        val use = if (same.size >= 4) same else all
        val dl = use.map { minOf(it.ts) - sm }
        val basis = if (same.size >= 4) "${DAYS[dow]}요일" else "전체"
        val (walk, walkN) = walkFor(rides, s)
        if (all.size < 3) {
            return Plan(slot, all.size, basis, false, sm, sm - walk - 2, 0.0, 0.0, 0.0, dl, walk, walkN)
        }
        val med = quantile(dl, 0.5)
        return Plan(
            slot, all.size, basis, true,
            bus = sm + med,
            // 버스가 이른 정도와 가는 길이 오래 걸린 정도를 모든 날끼리 짝지어, 고른 확실도만큼 타는 시각
            leave = sm + if (walkN < 3) quantile(dl, s.safe) - walk
            else quantile(dl.flatMap { d -> walks(rides).map { w -> d - w } }, s.safe),
            p10 = quantile(dl, 0.1), med = med, p90 = quantile(dl, 0.9), delays = dl,
            walk = walk, walkN = walkN,
        )
    }

    /** 표시할 배차: 고른 것 → 주로 타는 버스 → 아직 나갈 수 있는 첫 배차. */
    fun pickSlot(rides: List<Ride>, s: Settings, sel: String?): String {
        if (sel != null && sel in s.slots) return sel
        if (s.fav != null && s.fav in s.slots) return s.fav
        val now = System.currentTimeMillis()
        val nm = minOf(now)
        val dow = dowOf(now)
        return s.slots.sortedBy { toM(it) }.firstOrNull { plan(rides, s, it, dow).leave >= nm }
            ?: s.slots.first()
    }
}
