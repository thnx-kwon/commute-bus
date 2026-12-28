package com.kth.commutebus

/** 출근길 위치 한 점. dist = 정류장까지 거리(m), speed = m/s, acc = 위치 오차(m) */
data class Fix(val t: Long, val dist: Double, val speed: Double, val acc: Double)

/**
 * 집을 나선 뒤 5초 간격으로 모은 위치에서 정류장 도착·버스 출발 시각을 찾는다. (안드로이드 의존 없음 → 단위 테스트)
 *  - 정류장에 가장 가까웠던 거리 + 25m 를 '정류장 앞'으로 본다 (저장한 좌표가 조금 틀려도 맞음)
 *  - 도착 = 정류장 앞에 처음 들어온 시각
 *  - 출발 = 차 속도로 반경을 벗어나기 전, 정류장 앞에 마지막으로 있던 시각
 */
object TrackMath {
    const val VEHICLE_SPEED = 5.0 // m/s (시속 18km)
    private const val SLOW = 2.0
    private const val MAX_ACC = 50.0

    data class Boarding(val arrive: Long, val depart: Long, val exit: Long, val fast: Long)

    private fun near(fixes: List<Fix>, radius: Double): Pair<List<Fix>, Double>? {
        val good = fixes.filter { it.acc <= MAX_ACC }
        val min = good.minOfOrNull { it.dist } ?: return null
        if (min > radius) return null
        return good to minOf(min + 25.0, radius)
    }

    /** 정류장 앞에 처음 도착한 시각 (아직 안 갔으면 null). */
    fun arrival(fixes: List<Fix>, radius: Double): Long? {
        val (good, gate) = near(fixes, radius) ?: return null
        return good.first { it.dist <= gate }.t
    }

    /** 정류장에 섰다가 차 속도로 떠났으면 그 시각들, 아니면 null. */
    fun boarding(fixes: List<Fix>, radius: Double): Boarding? {
        val (good, gate) = near(fixes, radius) ?: return null
        val arrive = good.first { it.dist <= gate }.t
        val depart = good.last { it.dist <= gate }.t
        val exit = good.firstOrNull { it.t > depart && it.dist > radius }?.t ?: return null
        // 차 속도가 두 번 연속이어야 차로 봄 (위치가 한 번 튄 것과 구분)
        val fast = good.filter { it.t >= depart }.zipWithNext()
            .firstOrNull { (a, b) -> a.speed >= VEHICLE_SPEED && b.speed >= VEHICLE_SPEED }?.first?.t ?: return null
        if (fast - depart > 10 * 60_000L) return null
        // 멈춰 선 적 없이 지나가기만 했으면 탑승이 아님
        if (good.none { it.t in arrive..depart && it.speed < SLOW }) return null
        return Boarding(arrive, depart, exit, fast)
    }
}

/** 오늘 출근길 위치 (메모리에만 보관, 탑승이 기록되면 지움). */
object Track {
    private const val MAX = 1500
    val fixes = ArrayList<Fix>()
    fun add(f: Fix) { if (fixes.size >= MAX) fixes.removeAt(0); fixes.add(f) }
    fun clear() = fixes.clear()
}
