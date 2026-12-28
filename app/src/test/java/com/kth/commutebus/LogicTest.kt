package com.kth.commutebus

import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class LogicTest {
    private val t0 = Calendar.getInstance().apply { set(2026, 11, 29, 8, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
    private fun sec(s: Int) = t0 + s * 1000L

    /** 300m 밖에서 걸어와(1.25m/s) stopErr 만큼 어긋난 좌표 앞에서 waitS초 기다린 뒤 버스로 출발. 신호 대기 lightS초. */
    private fun trip(waitS: Int, lightS: Int = 0, stopErr: Double = 0.0, bus: Boolean = true): List<Fix> {
        val out = ArrayList<Fix>()
        var x = 300.0; var v: Double; var s = 0; val walkEnd = 240; val dep = walkEnd + waitS
        var light = lightS; var speed = 0.0
        while (s < dep + lightS + 180) {
            if (s < walkEnd) { v = 1.25; x -= v }
            else if (s < dep) v = 0.0
            else if (!bus) { v = 1.3; x += v }
            else {
                if (x > 60 && light > 0) { speed = 0.0; light-- } else speed = minOf(speed + 0.8, 11.0)
                v = speed; x += v
            }
            if (s % 5 == 0) out += Fix(sec(s), Math.abs(x) + stopErr, v, 12.0)
            s++
        }
        return out
    }

    @Test fun boardingTimes() {
        for (wait in listOf(30, 180, 600)) for (err in listOf(0.0, 20.0)) {
            val b = TrackMath.boarding(trip(wait, stopErr = err), 100.0)!!
            assertEquals("arrive", 240.0, (b.arrive - t0) / 1000.0, 25.0)
            assertEquals("depart", 240.0 + wait, (b.depart - t0) / 1000.0, 12.0)
        }
    }

    @Test fun trafficLightInsideRadiusDoesNotDelayDeparture() {
        val b = TrackMath.boarding(trip(120, lightS = 60), 100.0)!!
        assertEquals(360.0, (b.depart - t0) / 1000.0, 12.0)
    }

    @Test fun walkingPastOrDrivingPastIsNotBoarding() {
        assertNull(TrackMath.boarding(trip(20, bus = false), 100.0))
        val drive = (0..60).map { Fix(sec(it * 5), Math.abs(600.0 - it * 50), 10.0, 10.0) }
        assertNull(TrackMath.boarding(drive, 100.0))
        assertNull(TrackMath.boarding(emptyList(), 100.0))
    }

    @Test fun singleSpeedSpikeIsNotAVehicle() {
        val f = trip(20, bus = false).toMutableList()
        f[f.size - 5] = f[f.size - 5].copy(speed = 9.0)
        assertNull(TrackMath.boarding(f, 100.0))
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
        assertEquals(5, n); assertEquals(9.0, w, 1e-9)
    }

    @Test fun alertLeadIsLearned() {
        assertEquals(3.0 to 1, Predictor.alertLead(listOf(ride(1, 6.0, 7.0))))
        val (l, n) = Predictor.alertLead((1..5).map { ride(it, 6.0, 4.0 + it) })
        assertEquals(5, n); assertEquals(8.0, l, 1e-6)
        assertEquals(15.0, Predictor.alertLead((1..5).map { ride(it, 6.0, 19.0) }).first, 1e-9)
    }

    @Test fun upcomingSkipsBusesAlreadyMissed() {
        val now = Calendar.getInstance().apply { set(2026, 11, 29, 8, 10, 30) }.timeInMillis
        // 임시 걷기 5분 + 여유 2분: 08:14는 08:07에 나갔어야 함 → 08:22부터
        assertEquals("08:22", Predictor.upcoming(emptyList(), set, now).first().slot)
    }
}
