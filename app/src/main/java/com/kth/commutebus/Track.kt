package com.kth.commutebus

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot

/** 출근길 위치 한 점. dist = 저장된 정류장까지 거리(m), speed = m/s, acc = 위치 오차(m) */
data class Fix(val t: Long, val dist: Double, val speed: Double, val acc: Double, val lat: Double, val lng: Double)

/**
 * 집을 나선 뒤 5초 간격으로 모은 위치에서 정류장 도착·버스 출발 시각을 찾는다. (안드로이드 의존 없음 → 단위 테스트)
 *  - 서 있던 자리 중 저장된 정류장에 가장 가까운 곳을 '기다린 자리'로 본다 (저장한 좌표가 조금 틀려도 맞음)
 *  - 도착 = 기다린 자리 25m 안에 처음 들어온 시각
 *  - 출발 = 차 속도로 반경을 벗어나기 전, 그 25m 안에 마지막으로 있던 시각
 */
object TrackMath {
    const val VEHICLE_SPEED = 5.0 // m/s (시속 18km)
    private const val STILL = 1.0
    private const val SLOW = 2.0
    private const val MAX_ACC = 50.0
    private const val GATE = 25.0

    data class Spot(val lat: Double, val lng: Double)
    data class Boarding(val arrive: Long, val depart: Long, val exit: Long, val fast: Long, val spot: Spot)

    /** 두 점 사이 거리(m). 몇 km 안에서는 평면으로 충분. */
    fun meters(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
        val k = 111_195.0
        return hypot((aLat - bLat) * k, (aLng - bLng) * k * cos((aLat + bLat) / 2 * PI / 180))
    }

    private fun spot(good: List<Fix>, radius: Double): Spot? {
        val inside = good.filter { it.dist <= radius }
        // 멈춰 있던 점이 없으면(걸어와서 바로 탄 날) 걷던 점 중 가장 가까운 곳
        val pool = inside.filter { it.speed < STILL }.ifEmpty { inside.filter { it.speed < SLOW } }
        val a = pool.minByOrNull { it.dist } ?: return null
        val near = pool.filter { meters(it.lat, it.lng, a.lat, a.lng) <= GATE }
        return Spot(Predictor.quantile(near.map { it.lat }, 0.5), Predictor.quantile(near.map { it.lng }, 0.5))
    }

    private fun at(f: Fix, s: Spot) = meters(f.lat, f.lng, s.lat, s.lng) <= GATE

    /** 기다린 자리에 처음 도착한 시각 (아직 안 갔으면 null). */
    fun arrival(fixes: List<Fix>, radius: Double): Long? {
        val good = fixes.filter { it.acc <= MAX_ACC }
        val s = spot(good, radius) ?: return null
        return good.firstOrNull { at(it, s) }?.t
    }

    /** 정류장에 섰다가 차 속도로 떠났으면 그 시각들, 아니면 null. */
    fun boarding(fixes: List<Fix>, radius: Double): Boarding? {
        val good = fixes.filter { it.acc <= MAX_ACC }
        val s = spot(good, radius) ?: return null
        val arrive = good.firstOrNull { at(it, s) }?.t ?: return null
        val depart = good.last { at(it, s) }.t
        val exit = good.firstOrNull { it.t > depart && it.dist > radius }?.t ?: return null
        // 차 속도가 두 번 연속이어야 차로 봄 (위치가 한 번 튄 것과 구분)
        val fast = good.filter { it.t >= depart }.zipWithNext()
            .firstOrNull { (a, b) -> a.speed >= VEHICLE_SPEED && b.speed >= VEHICLE_SPEED }?.first?.t ?: return null
        if (fast - depart > 10 * 60_000L) return null
        return Boarding(arrive, depart, exit, fast, s)
    }

    data class Stop(val lat: Double, val lng: Double, val radius: Int, val n: Int)

    /**
     * 실제로 버스를 탄 자리들에서 정류장 위치와 반경을 배움. since 이후 기록만 사용(정류장을 직접 바꾸면 새로 배움).
     *  위치 = 최근 20번의 중앙값, 반경 = 탄 자리의 90%가 들어오는 거리 + 여유 75m (100~200m)
     *  100m보다 작으면 폰의 저전력 감지가 자주 놓쳐서 더 줄이지 않음.
     */
    fun learnStop(rides: List<Ride>, since: Long): Stop? {
        val r = rides.filter { it.lat != null && it.lng != null && it.ts > since }.sortedByDescending { it.ts }.take(20)
        if (r.isEmpty()) return null
        val lat = Predictor.quantile(r.map { it.lat!! }, 0.5)
        val lng = Predictor.quantile(r.map { it.lng!! }, 0.5)
        val spread = Predictor.quantile(r.map { meters(it.lat!!, it.lng!!, lat, lng) }, 0.9)
        val radius = (Math.ceil((spread + 75) / 10) * 10).toInt().coerceIn(100, 200)
        return Stop(lat, lng, radius, r.size)
    }
}

/** 오늘 출근길 위치 (메모리에만 보관, 탑승이 기록되면 지움). */
object Track {
    private const val MAX = 1500
    val fixes = ArrayList<Fix>()
    fun add(f: Fix) { if (fixes.size >= MAX) fixes.removeAt(0); fixes.add(f) }
    fun clear() = fixes.clear()
}
