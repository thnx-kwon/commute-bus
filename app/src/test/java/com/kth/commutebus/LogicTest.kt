package com.kth.commutebus

import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class LogicTest {
    private val t0 = Calendar.getInstance().apply { set(2026, 11, 29, 8, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
    private fun sec(s: Int) = t0 + s * 1000L

    private val lat0 = 37.2; private val lng0 = 127.0
    /** 진짜 정류장은 x=0. 저장된 좌표는 길을 따라 along, 옆으로 side 만큼 어긋남. */
    private fun fix(s: Int, x: Double, v: Double, along: Double, side: Double) = Fix(
        sec(s), Math.hypot(x - along, side), v, 12.0,
        lat0 + (x + (s * 7 % 9) - 4) / 111_195.0, lng0, // 위치 흔들림 ±4m
    )

    /** 300m 밖에서 걸어와(1.25m/s) 기다린 뒤 버스로 출발. 40m 앞 신호에서 lightS초 정차. */
    private fun trip(waitS: Int, lightS: Int = 0, along: Double = 0.0, side: Double = 0.0, bus: Boolean = true): List<Fix> {
        val out = ArrayList<Fix>()
        var x = 300.0; var v: Double; var s = 0; val dep = 240 + waitS
        var light = lightS; var speed = 0.0
        while (s < dep + lightS + 180) {
            if (s < 240) { v = 1.25; x -= v }
            else if (s < dep) v = 0.0
            else if (!bus) { v = 1.3; x -= v }
            else {
                if (x < -40 && light > 0) { speed = 0.0; light-- } else speed = minOf(speed + 0.8, 11.0)
                v = speed; x -= v
            }
            if (s % 5 == 0) out += fix(s, x, v, along, side)
            s++
        }
        return out
    }

    @Test fun boardingTimesEvenWhenSavedStopIsOff() {
        for (wait in listOf(20, 180, 600)) for ((al, sd) in listOf(0.0 to 0.0, 0.0 to 30.0, 45.0 to 0.0, -45.0 to 10.0)) {
            val m = "wait=$wait along=$al side=$sd"
            val b = TrackMath.boarding(trip(wait, along = al, side = sd), 100.0)
            assertNotNull(m, b)
            assertEquals("arrive $m", 240.0, (b!!.arrive - t0) / 1000.0, 30.0)
            assertEquals("depart $m", 240.0 + wait, (b.depart - t0) / 1000.0, 12.0)
            assertEquals("spot $m", 0.0, TrackMath.meters(b.spot.lat, b.spot.lng, lat0, lng0), 8.0)
        }
    }

    @Test fun trafficLightInsideRadiusDoesNotDelayDeparture() {
        val b = TrackMath.boarding(trip(120, lightS = 90), 100.0)!!
        assertEquals(360.0, (b.depart - t0) / 1000.0, 12.0)
    }

    @Test fun walkingPastOrDrivingPastIsNotBoarding() {
        assertNull(TrackMath.boarding(trip(20, bus = false), 100.0))
        assertNull(TrackMath.boarding((0..60).map { fix(it * 5, 600.0 - it * 50, 10.0, 0.0, 0.0) }, 100.0))
        assertNull(TrackMath.boarding(emptyList(), 100.0))
    }

    @Test fun singleSpeedSpikeIsNotAVehicle() {
        val f = trip(20, bus = false).toMutableList()
        f[f.size - 5] = f[f.size - 5].copy(speed = 9.0)
        assertNull(TrackMath.boarding(f, 100.0))
    }

    private fun at(d: Int, north: Double) = Ride(t0 - d * 86_400_000L, "08:14", "auto", lat = lat0 + north / 111_195.0, lng = lng0)

    @Test fun stopIsLearnedFromBoardings() {
        assertNull(TrackMath.learnStop(listOf(ride(1), ride(2)), 0))
        val l = TrackMath.learnStop(listOf(at(1, -5.0), at(2, 0.0), at(3, 5.0), at(4, 90.0)), 0)!! // 하루 튄 값에 안 끌려감
        assertEquals(4, l.n); assertTrue(TrackMath.meters(l.lat, l.lng, lat0, lng0) < 4)
        assertEquals(100, TrackMath.learnStop((1..5).map { at(it, it * 2.0) }, 0)!!.radius)
        assertEquals(140, TrackMath.learnStop((1..6).map { at(it, if (it % 2 == 0) 60.0 else -60.0) }, 0)!!.radius)
        // 정류장을 직접 바꾼 뒤에는 그 이후 탑승만
        assertEquals(2, TrackMath.learnStop((1..5).map { at(it, 0.0) }, t0 - (2.5 * 86_400_000).toLong())!!.n)
    }

    private val set = Settings()
    private fun ride(d: Int, walk: Double? = null, lead: Double? = null): Ride {
        val ts = t0 - d * 86_400_000L + 14 * 60_000L
        val left = if (walk != null) ts - 10 * 60_000L else 0L
        return Ride(ts, "08:14", "auto", left, walk, if (lead != null) left - (lead * 60_000).toLong() else 0L)
    }

    @Test fun walkIsLearned() {
        assertEquals(5.0 to 0, Predictor.walkFor(listOf(ride(1)), set))
        assertEquals(8.0 to 2, Predictor.walkFor(listOf(ride(1, 6.0), ride(2, 8.0)), set))
        val (w, n) = Predictor.walkFor((1..5).map { ride(it, 5.0 + it) }, set)
        assertEquals(5, n); assertEquals(9.6, w, 1e-9)
    }

    /** 신호에 걸리는 날(걸음 6분↔9분)과 버스 흔들림(0~2분)이 섞여도 고른 확실도만큼 타는지 직접 세어 봄. */
    @Test fun leaveTimeKeepsThePromisedOdds() {
        val walk = listOf(6.0, 6.0, 6.5, 6.0, 9.0, 6.0, 8.5, 6.0, 9.0, 6.0, 7.5, 6.0, 6.0, 9.0, 6.5, 6.0, 8.0, 6.0, 6.0, 9.0)
        val rides = walk.mapIndexed { i, w -> ride(i + 1, w).let { it.copy(ts = it.ts + (i * 7 % 5) * 30_000L) } }
        for (safe in listOf(0.1, 0.25, 0.5)) {
            val p = Predictor.plan(rides, set.copy(safe = safe), "08:14", 0)
            var ok = 0; var all = 0
            for (d in p.delays) for (w in walk) { all++; if (p.leave + w <= 8 * 60 + 14 + d + 1e-9) ok++ }
            val rate = ok.toDouble() / all
            assertTrue("safe=$safe rate=$rate", rate >= 1 - safe - 0.01 && rate < 1 - safe + 0.2)
        }
    }

    @Test fun alertLeadIsLearned() {
        assertEquals(3.0 to 1, Predictor.alertLead(listOf(ride(1, 6.0, 7.0))))
        val (l, n) = Predictor.alertLead((1..5).map { ride(it, 6.0, 4.0 + it) })
        assertEquals(5, n); assertEquals(8.0, l, 1e-6)
        assertEquals(15.0, Predictor.alertLead((1..5).map { ride(it, 6.0, 19.0) }).first, 1e-9)
    }

    private fun cal(h: Int, m: Int) = Calendar.getInstance().apply { set(2026, 11, 29, h, m, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis

    @Test fun walkingShowsBusTimes() {
        // 08:08에 나섬, 임시 5분 → 08:13 도착
        val a = Predictor.walking(emptyList(), set, cal(8, 10), cal(8, 8))
        assertEquals("08:14 버스 타러 가는 중", a.title)
        assertEquals("정류장 08:13쯤 도착 · 다음 버스 08:22, 08:35", a.text)
        assertEquals(494.0, a.bus!!, 1e-9)
        // 08:11에 나섬 → 08:16 도착: 08:14는 빠듯
        val b = Predictor.walking(emptyList(), set, cal(8, 13), cal(8, 11))
        assertEquals("08:22 버스 타러 가는 중", b.title)
        assertEquals("정류장 08:16쯤 도착 · 08:14 버스는 빠듯해요 · 다음 버스 08:35, 08:43", b.text)
        // 정류장에서 기다리는 중 / 막차 / 다 끝남
        assertEquals("다음 버스 08:35, 08:43", Predictor.walking(emptyList(), set, cal(8, 18), cal(8, 8)).text)
        assertEquals("마지막 버스예요", Predictor.walking(emptyList(), set, cal(9, 5), cal(8, 55)).text)
        assertNull(Predictor.walking(emptyList(), set, cal(9, 20), cal(9, 10)).bus)
    }

    /** times = 최신순 "HH:mm", 하루 간격 */
    private fun hist(vararg times: String) = times.mapIndexed { i, t ->
        val m = Predictor.toM(t); Ride(cal(m / 60, m % 60) - (i + 1) * 86_400_000L, Predictor.slotFor(m.toDouble(), set.slots), "auto")
    }

    @Test fun realHistoryDoesNotChangeTheTimetable() {
        val h = hist("08:35", "08:22", "08:22", "07:52", "09:08", "08:41", "06:59", "07:50", "09:08", "08:14", "09:08", "08:14", "07:43",
            "08:43", "09:08", "08:37", "07:41", "07:56", "08:35", "07:40", "08:44", "09:10", "07:00", "09:07", "07:10")
        assertNull(Predictor.learnSlots(h, set.slots, emptyList()))
    }

    @Test fun newBusIsAddedAfterTwoRides() {
        assertNull(Predictor.learnSlots(hist("07:26", "08:14"), set.slots, emptyList()))
        val l = Predictor.learnSlots(hist("07:26", "08:14", "07:27"), set.slots, emptyList())!!
        assertEquals(1, l.added.size); assertTrue(l.added[0] in listOf("07:26", "07:27"))
        assertEquals(set.slots.size + 1, l.slots.size); assertEquals(2, l.assign.size); assertTrue(l.moved.isEmpty())
        assertNull(Predictor.learnSlots(hist("07:26", "07:27"), set.slots, listOf("07:26"))) // 직접 지운 배차
    }

    @Test fun farBusConfirmedByLocationIsAddedAtOnce() {
        val h = hist("07:26", "08:14").map { it.copy(lat = lat0, lng = lng0) }
        assertEquals(listOf("07:26"), Predictor.learnSlots(h, set.slots, emptyList())!!.added)
        assertNull(Predictor.learnSlots(hist("07:16").map { it.copy(lat = lat0, lng = lng0) }, set.slots, emptyList())) // 6분 차이면 한 번 더 봄
    }

    /** 와이파이가 끊긴 때 = 300초 기준, from..to 초 동안 초당 2걸음 */
    private fun walkSteps(vararg r: IntRange) = r.flatMap { x -> x.flatMap { listOf(sec(it), sec(it) + 500) } }
    private fun left(vararg r: IntRange) = DoorMath.leftAt(DoorMath.bursts(walkSteps(*r)), sec(300))?.let { (it - t0) / 1000 }

    @Test fun doorTimeFromSteps() {
        // 집 안 걸음 → 쉼 → 문 나서 엘리베이터 앞까지 → 기다림 → 내려서 걸음
        assertEquals(262L, left(100..130, 240..250, 262..268, 400..600))
        assertEquals(280L, left(280..290, 305..305, 400..600)) // 엘리베이터에 타는 한두 걸음은 무시
        assertEquals(265L, left(200..285, 400..600))           // 집 안에서부터 이어 걸으면 마지막 20초
        assertNull(left(400..600)); assertNull(left(100..130, 400..600)); assertNull(left())
    }

    @Test fun fastPressureSensorKeepsTheWholeMorning() {
        MorningLog.clear()
        for (i in 0 until 30 * 60 * 13) MorningLog.addBaro(Baro(t0 + i * 77L, 1000.0))
        assertTrue(MorningLog.baro.last().t - MorningLog.baro.first().t > 29 * 60_000L)
        MorningLog.clear()
    }

    @Test fun changedBusTimeIsFollowed() {
        val h = hist("08:18", "08:17", "08:18", "08:14", "08:14", "08:13", "08:14", "08:14")
        val l = Predictor.learnSlots(h, set.slots, emptyList())!!
        assertEquals(mapOf("08:14" to "08:18"), l.moved); assertTrue("08:14" !in l.slots)
        assertEquals(498.0, Predictor.plan(h, set, "08:14", 0).bus, 1.0) // 예측도 바뀐 뒤 기록만
        assertNull(Predictor.learnSlots(hist("08:18", "08:14", "08:14", "08:14"), set.slots, emptyList())) // 하루 늦은 건 그대로
    }

    @Test fun upcomingSkipsBusesAlreadyMissed() {
        val now = Calendar.getInstance().apply { set(2026, 11, 29, 8, 10, 30) }.timeInMillis
        // 임시 걷기 5분 + 여유 2분: 08:14는 08:07에 나갔어야 함 → 08:22부터
        assertEquals("08:22", Predictor.upcoming(emptyList(), set, now).first().slot)
    }

    /** 19층(높이 56m)에 있다가 startS초에 내려가기 시작. stops = 중간에 서는 횟수(각 12초). 날씨 변화·잡음 포함. */
    private fun baro(startS: Int, stops: Int = 0, height: Double = 56.0): List<Baro> {
        var h = height; var wait = 0; var left = stops; val out = ArrayList<Baro>()
        for (s in 0..600) {
            if (s >= startS && h > 0) {
                if (wait > 0) wait-- else {
                    h = maxOf(0.0, h - 1.7)
                    if (left > 0 && h < height * left / (stops + 1)) { left--; wait = 12 }
                }
            }
            val noise = ((s * 37) % 11 - 5) * 0.012 + if (s % 97 == 0) 0.8 else 0.0
            out += Baro(sec(s), 1005.0 - h / 8.3 + s * 0.0002 + noise)
        }
        return out
    }

    @Test fun elevatorDescentIsFound() {
        for (stops in listOf(0, 1, 4)) for (lag in listOf(5, 40, 80)) {
            val t = ElevatorMath.descentStart(baro(300, stops), sec(300 + lag))
            assertNotNull(t); assertEquals("stops=$stops lag=$lag", 300.0, (t!! - t0) / 1000.0, 5.0)
        }
    }

    @Test fun noElevatorNoDescent() {
        assertNull(ElevatorMath.descentStart(baro(9999), sec(300)))
        assertNull(ElevatorMath.descentStart(baro(300, height = 9.0), sec(310))) // 3층 계단
        assertNull(ElevatorMath.descentStart(emptyList(), sec(300)))
    }
}
