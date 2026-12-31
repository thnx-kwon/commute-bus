package com.kth.commutebus

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import android.provider.Settings as AndroidSettings

class MainActivity : AppCompatActivity() {
    private lateinit var root: LinearLayout
    private var sel: String? = null
    private val red = Color.parseColor("#E4002B")
    private val ink get() = if (night()) Color.parseColor("#F2F2F2") else Color.parseColor("#111111")
    private val mut get() = if (night()) Color.parseColor("#9A9A9A") else Color.parseColor("#6B6B6B")
    private val days = arrayOf("", "일", "월", "화", "수", "목", "금", "토")

    private val bgPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        restart(); render()
    }
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askBackground(); render()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(40))
        }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private var latest: Updater.Latest? = null
    private var updErr: String? = null
    private var showAdv = false
    private var updText: String? = null      // 내려받는 동안 버튼에 보일 글
    private var updBtn: Button? = null
    private var pendingApk: File? = null     // 받아 둔 APK ('이 출처 허용'을 켜고 돌아오면 이어서 설치)
    private var busy = false

    override fun onResume() {
        super.onResume(); MorningLog.fixOldWalks(this); Store.learnSlots(this); render()
        MorningService.schedule(this); MorningService.start(this)
        pendingApk?.let { if (Updater.canInstall(this)) { pendingApk = null; Updater.install(this, it) } }
        // 12시간마다 조용히 새 버전 확인
        val last = Store.getT(this, "updCheck")
        if (System.currentTimeMillis() - last > 12 * 3600_000L) checkUpdate(silent = true)
    }

    // ---------- 화면 ----------
    private fun render() {
        root.removeAllViews()
        val s = Store.settings(this)
        val rides = Store.rides(this)
        val now = System.currentTimeMillis()
        val dow = Predictor.dowOf(now)
        val slot = Predictor.pickSlot(rides, s, sel)
        val p = Predictor.plan(rides, s, slot, dow)
        val sm = Predictor.toM(slot)

        rule(10); text("출근버스 예측", 22f, true)
        latest?.takeIf { it.build > BuildConfig.VERSION_CODE }?.let { l ->
            val b = btn(updText ?: "새 버전 build-${l.build} 설치하기 (지금 build-${BuildConfig.VERSION_CODE})", primary = true) { installUpdate(l) }
            updBtn = b
            root.addView(b)
        }

        // 결론
        text("$slot 버스를 타려면 집에서 나갈 시각", 14f, color = mut, top = 18)
        text(Predictor.hm(p.leave), 72f, true, red)
        text("버스 예상 ${Predictor.hm(p.bus)}" +
            if (p.ok) "  ·  보통 ${Predictor.hm(sm + p.p10)}–${Predictor.hm(sm + p.p90)}" else "", 18f, true)
        text(
            if (p.ok) "${walkLabel(p)} · ${safeLabel(s.safe)} · ${p.basis} 기록 ${p.delays.size}개 기준"
            else "기록 ${p.n}개 — 3개부터 예측합니다. 지금은 예정 시각 − 걷는 시간 − 2분.",
            14f, color = mut,
        )

        // 배차 선택
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        s.slots.forEach { x ->
            chips.addView(btn(x, on = x == slot) { sel = x; render() })
        }
        root.addView(HorizontalScrollView(this).apply {
            addView(chips); isHorizontalScrollBarEnabled = false
            setPadding(0, dp(14), 0, 0)
        })
        if (s.fav == slot) text("★ 주로 타는 버스 · 출발 알림 대상", 13f, color = mut)
        else root.addView(btn("이 버스를 주로 타는 버스로 (출발 알림)") {
            Store.saveSettings(this, s.copy(fav = slot)); Notifier.scheduleNext(this); render()
        })
        root.addView(btn("지금 탑승 기록", primary = true) { recordNow() })

        // 배차별 표
        section("배차별 예측")
        tableRow("배차", "예상 도착", "범위", "집 출발", "기록", header = true)
        s.slots.forEach { x ->
            val q = Predictor.plan(rides, s, x, dow); val xm = Predictor.toM(x)
            tableRow(
                x,
                if (q.ok) Predictor.hm(q.bus) else "—",
                if (q.ok) "${Predictor.hm(xm + q.p10)}–${Predictor.hm(xm + q.p90)}" else "—",
                Predictor.hm(q.leave), "${q.n}", hi = x == slot,
            )
        }
        text("최근 40번까지 사용. 같은 요일 기록이 4개 이상이면 요일별로 따로 계산.", 12f, color = mut, top = 6)
        val note = Store.getS(this, "slotNote")
        if (note.isNotEmpty()) text("${SimpleDateFormat("M/d", Locale.KOREA).format(Date(Store.getT(this, "slotNote")))} 시간표 반영: $note", 13f, top = 4)

        // 자동 기록
        section("자동 기록")
        val fmt = SimpleDateFormat("M/d HH:mm", Locale.KOREA)
        fun t(k: String) = Store.getT(this, k).let { if (it == 0L) "—" else fmt.format(Date(it)) }
        val bat = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        text(
            "권한: " + (if (Tracker.permsOk(this)) "OK" else "부족 (위치 '항상 허용' + 신체 활동 필요)") +
                "\n배터리 최적화 예외: " + (if (bat) "OK" else "아님 — 감지가 늦거나 빠질 수 있음") +
                "\n정류장: " + (if (s.stopLat != null) "%.5f, %.5f · 반경 %dm".format(s.stopLat, s.stopLng, s.radius) else "미설정") +
                "\n집 와이파이: " + (if (Store.homeWifis(this).isEmpty()) "아직 모름 — 다음 출근 아침에 저절로 익힘" else "익힘") +
                "\n최근 감지 — 와이파이 끊김 ${t("wifiOff")} · 엘리베이터 ${t("lift")} · 정류장 진입 ${t("near")} · 이탈 ${t("exit")} · 차량 ${t("veh")}" +
                Store.getS(this, "svcErr").let { if (it.isEmpty()) "" else "\n아침 측정 오류: $it" } +
                "\n다음 출발 알림: " + (if (s.alarmOn && s.fav != null) t("nextAlarm") else "꺼짐 (주로 타는 버스를 정하면 켜짐)"),
            14f,
        )
        root.addView(SwitchCompat(this).apply {
            text = "자동 기록 켜기"; textSize = 16f; isChecked = s.trackingOn
            setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { _, v ->
                Store.saveSettings(this@MainActivity, Store.settings(this@MainActivity).copy(trackingOn = v))
                restart(); render()
            }
        })
        val r1 = row()
        r1.addView(btn("권한 설정") { askPerms() })
        r1.addView(btn("배터리 예외") {
            startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
        root.addView(btn("지금 서 있는 곳을 정류장으로") { setHere() })
        val ll = edit("위도,경도 직접 입력 (지도 앱에서 복사)", "", InputType.TYPE_CLASS_TEXT)
        root.addView(btn("입력한 좌표로 정류장 설정") {
            val v = ll.text.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            if (v.size != 2) { toast("예: 37.21234, 127.07123"); return@btn }
            Store.saveSettings(this, Store.settings(this).copy(stopLat = v[0], stopLng = v[1], radius = 100, stopSetAt = System.currentTimeMillis())); restart(); render()
        })

        // 앱이 배우는 값
        section("앱이 알아서 맞추는 값")
        val (wk, wkN) = Predictor.walkFor(rides, s)
        val ws = Predictor.walks(rides)
        val (ld, ldN) = Predictor.alertLead(rides)
        val stN = TrackMath.learnStop(rides, s.stopSetAt)?.n ?: 0
        text(
            "집 문에서 정류장까지: ${Math.round(wk)}분 " + (if (wkN == 0) "(임시값 · 아직 못 쟀어요)" else "(${Math.round(ws.min())}~${Math.round(ws.max())}분 걸림 · 측정 ${wkN}회)") +
                "\n출발 알림: 나갈 시각 ${Math.round(ld)}분 전 " + (if (ldN < 3) "(배우는 중 $ldN/3)" else "(알림 뒤 나서기까지 ${ldN}회 기준)") +
                "\n정류장 위치·반경: ${s.radius}m " + (if (stN < Tracker.LEARN_STOP) "(배우는 중 $stN/${Tracker.LEARN_STOP})" else "(탄 자리 ${stN}번 기준)") +
                "\n버스 출발 시각: 정류장까지의 위치로 보정",
            14f,
        )
        text("출근 시간대에만 안내 알림이 떠요. 집 와이파이가 끊기면 나선 것으로 보고 엘리베이터 시간까지 넣어 계산해요. 버스를 탈 때까지만 위치를 재요. 집에서는 와이파이를 켜 두세요.", 12f, color = mut, top = 6)

        // 기록
        section("탑승 기록 (총 ${rides.size}회)")
        if (rides.isEmpty()) text("아직 기록이 없어요. 버스에 타면 '지금 탑승 기록'을 누르거나 자동 기록을 켜세요.", 14f, color = mut)
        val df = SimpleDateFormat("M/d", Locale.KOREA)
        rides.sortedByDescending { it.ts }.take(40).forEach { r ->
            val m = Predictor.minOf(r.ts); val d = m - Predictor.toM(r.slot)
            val w = r.walk?.let { "  걸음 ${Math.round(it)}분" } ?: ""
            val tv = text(
                "${df.format(Date(r.ts))}(${days[Predictor.dowOf(r.ts)]})  ${Predictor.hm(m)}   ${r.slot} 버스 ${sign(d)}$w   ${if (r.src == "auto") "자동" else "직접"}",
                15f, color = if (d > 3) red else ink, top = 0,
            )
            tv.setPadding(0, dp(10), 0, dp(10))
            tv.setOnClickListener { editRide(r) }
        }
        text("항목을 누르면 배차 변경·삭제", 12f, color = mut)

        // 설정
        section("설정")
        val eSlots = edit("배차 시각 (쉼표로 구분, 간격이 달라도 됨)", s.slots.joinToString(", "), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        root.addView(btn("탑승 기록에서 실제 배차 시각 찾기") { discover() })
        text("얼마나 확실하게 탈까요", 14f, true, top = 10)
        val rg = RadioGroup(this)
        listOf(0.1 to "확실하게 — 10번 중 9번 탑승", 0.25 to "보통 — 4번 중 3번", 0.5 to "빠듯하게 — 반반").forEachIndexed { i, (v, l) ->
            rg.addView(RadioButton(this).apply { id = 100 + i; text = l; textSize = 15f; isChecked = s.safe == v; tag = v })
        }
        root.addView(rg)
        val swAl = switch("출발 알림 받기", s.alarmOn)
        val advBtn = btn(if (showAdv) "고급 설정 접기" else "고급 설정 (보통은 그대로 두세요)") {}
        root.addView(advBtn)
        val advFrom = root.childCount
        val eW1 = edit("자동 기록 시작 시각", s.w1, InputType.TYPE_CLASS_DATETIME)
        val eW2 = edit("자동 기록 끝 시각", s.w2, InputType.TYPE_CLASS_DATETIME)
        val swWd = switch("평일만", s.weekdaysOnly)
        val swVeh = switch("차량 탑승 인식까지 확인 (끄면 반경 이탈만으로 기록)", s.requireVehicle)
        val adv = (advFrom until root.childCount).map { root.getChildAt(it) }
        adv.forEach { it.visibility = if (showAdv) View.VISIBLE else View.GONE }
        advBtn.setOnClickListener {
            showAdv = !showAdv
            adv.forEach { it.visibility = if (showAdv) View.VISIBLE else View.GONE }
            advBtn.text = if (showAdv) "고급 설정 접기" else "고급 설정 (보통은 그대로 두세요)"
        }
        root.addView(btn("설정 저장", primary = true) {
            val sl = eSlots.text.split(Regex("[,\\s]+")).filter { it.isNotBlank() }.mapNotNull {
                runCatching { Predictor.hm(Predictor.toM(it).toDouble()) }.getOrNull()
            }.distinct().sortedBy { Predictor.toM(it) }
            if (sl.isEmpty()) { toast("배차 시각을 확인하세요"); return@btn }
            val okT = { x: String, d: String -> runCatching { Predictor.hm(Predictor.toM(x).toDouble()) }.getOrDefault(d) }
            val cur = Store.settings(this)
            Store.saveSettings(this, cur.copy(
                slots = sl,
                noSlots = (cur.noSlots + (cur.slots - sl.toSet())).filter { it !in sl }.distinct(),
                safe = (rg.findViewById<RadioButton>(rg.checkedRadioButtonId)?.tag as? Double) ?: cur.safe,
                w1 = okT(eW1.text.toString(), cur.w1), w2 = okT(eW2.text.toString(), cur.w2),
                weekdaysOnly = swWd.isChecked, requireVehicle = swVeh.isChecked, alarmOn = swAl.isChecked,
                fav = cur.fav?.takeIf { it in sl },
            ))
            if (sl != cur.slots) Store.reassign(this, sl) // 기존 기록을 새 배차에 다시 붙임
            restart(); Notifier.scheduleNext(this); toast("저장했어요"); render()
        })

        // 백업
        section("백업")
        text("업데이트는 기록·설정이 그대로 이어져요. 앱을 지우거나 폰을 바꿀 때는 전체 백업을 옮기세요.", 13f, color = mut)
        root.addView(btn("전체 백업 공유 (기록 + 정류장 좌표 + 설정)") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, Store.exportAll(this@MainActivity))
            }, "전체 백업"))
        })
        root.addView(btn("아침 센서 기록 공유 (${MorningLog.days(this)}일치)") {
            val txt = MorningLog.text(this)
            if (txt.isEmpty()) { toast("아직 없어요. 버스를 한 번 타면 생겨요"); return@btn }
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, txt)
            }, "아침 센서 기록"))
        })
        text("엘리베이터 기다리는 시간을 맞출 때 써요. 기압·걸음·와이파이 세기만 있고 위치는 없어요.", 12f, color = mut, top = 0)
        root.addView(btn("기록 CSV 공유") {
            val f = SimpleDateFormat("yyyy-MM-dd,HH:mm", Locale.KOREA)
            val hm = SimpleDateFormat("HH:mm", Locale.KOREA)
            val csv = "date,time,slot,src,walk,left,alert\n" + Store.rides(this).sortedBy { it.ts }
                .joinToString("\n") {
                    "${f.format(Date(it.ts))},${it.slot},${it.src}," +
                        (it.walk?.let { w -> "%.1f".format(w) } ?: "") + "," +
                        (if (it.left != 0L) hm.format(Date(it.left)) else "") + "," +
                        (if (it.alert != 0L) hm.format(Date(it.alert)) else "")
                }
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(Intent.EXTRA_TEXT, csv)
            }, "기록 내보내기"))
        })
        val eImp = edit("붙여넣기: 전체 백업 또는 CSV (2026-11-16,07:18 한 줄에 하나)", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        eImp.minLines = 3
        root.addView(btn("붙여넣은 백업·기록 가져오기") {
            val txt = eImp.text.toString().trim()
            if (txt.startsWith("{")) {
                runCatching { Store.importAll(this, txt) }
                    .onSuccess { n -> toast("복원했어요 · 기록 ${n}건 추가, 정류장·설정 적용"); sel = null; restart(); Notifier.scheduleNext(this) }
                    .onFailure { toast("백업을 읽지 못했어요: ${it.message}") }
                render(); return@btn
            }
            var n = 0
            eImp.text.lines().forEach { l ->
                val m = Regex("""(\d{4})-(\d{1,2})-(\d{1,2})[,\t ]+(\d{1,2}):(\d{2})""").find(l) ?: return@forEach
                val (y, mo, d, h, mi) = m.destructured
                val cal = Calendar.getInstance().apply {
                    set(y.toInt(), mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), 0); set(Calendar.MILLISECOND, 0)
                }
                // 선택 열: slot,src,walk,left (내보낸 CSV 그대로 붙여넣기 가능)
                val cols = l.split(",").map { it.trim() }
                val src = cols.getOrNull(3)?.takeIf { it == "auto" || it == "manual" } ?: "manual"
                val walk = cols.getOrNull(4)?.toDoubleOrNull()
                val left = cols.getOrNull(5)?.let { Regex("""(\d{1,2}):(\d{2})""").matchEntire(it) }?.let { lm ->
                    (cal.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, lm.groupValues[1].toInt()); set(Calendar.MINUTE, lm.groupValues[2].toInt())
                    }.timeInMillis
                } ?: 0L
                if (Store.addRide(this, cal.timeInMillis, src, left, walk) != null) n++
            }
            toast("${n}건 가져왔어요"); render()
        })

        // 업데이트
        section("앱 업데이트")
        text("지금 버전: build-${BuildConfig.VERSION_CODE}" +
            (latest?.let { "  ·  최신: build-${it.build}" } ?: "") +
            (updErr?.let { "\n확인 실패: $it" } ?: ""), 14f)
        val eTok = edit("GitHub 토큰 (저장소가 비공개일 때만, 공개면 비워 두세요)", s.ghToken, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        root.addView(btn("업데이트 확인") {
            Store.saveSettings(this, Store.settings(this).copy(ghToken = eTok.text.toString().trim()))
            checkUpdate(silent = false)
        })
    }

    // ---------- 동작 ----------
    private fun restart() {
        Tracker.start(this) { msg -> runOnUiThread { toast(msg); render() } }
        MorningService.schedule(this)
        if (Store.settings(this).trackingOn) MorningService.start(this) else MorningService.stop(this)
    }

    private fun askPerms() {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACTIVITY_RECOGNITION,
        )
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        perms.launch(list.toTypedArray())
    }

    private fun askBackground() {
        if (!Tracker.has(this, Manifest.permission.ACCESS_FINE_LOCATION)) return
        if (Tracker.has(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) { restart(); return }
        AlertDialog.Builder(this)
            .setTitle("위치 '항상 허용'이 필요해요")
            .setMessage("화면이 꺼져 있어도 정류장을 떠나는 순간을 알아채려면, 다음 화면에서 '항상 허용'을 골라 주세요.")
            .setPositiveButton("계속") { _, _ -> bgPerm.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
            .setNegativeButton("나중에", null).show()
    }

    private fun walkLabel(p: Predictor.Plan) =
        "정류장까지 ${Math.round(p.walk)}분 잡음 " + if (p.walkN == 0) "(임시값)" else "(측정 ${p.walkN}회)"

    /** 수동 기록: 출근 시간대가 아니면 한 번 묻고, 기록 뒤에는 되돌리기 제공. */
    private fun recordNow() {
        val now = System.currentTimeMillis()
        val s = Store.settings(this)
        val doIt = {
            val m = Tracker.measure(this, s, now)
            val r = Store.addRide(this, now, "manual", m.left, m.walk, m.alert)
            if (r != null) Tracker.finish(this)
            if (r == null) toast("20분 안에 이미 기록이 있어요")
            else AlertDialog.Builder(this)
                .setMessage("${Predictor.hm(Predictor.minOf(r.ts))} · ${r.slot} 버스로 기록했어요")
                .setPositiveButton("확인", null)
                .setNegativeButton("되돌리기") { _, _ -> Store.removeRide(this, r.ts); render() }
                .show()
            render()
        }
        if (Tracker.inWindow(s, now)) doIt()
        else AlertDialog.Builder(this)
            .setMessage("지금은 출근 시간대(${s.w1}~${s.w2})가 아니에요. 그래도 기록할까요?")
            .setPositiveButton("기록") { _, _ -> doIt() }
            .setNegativeButton("취소", null).show()
    }

    private fun checkUpdate(silent: Boolean) {
        if (busy) return
        busy = true
        val token = Store.settings(this).ghToken
        Thread {
            val res = runCatching { Updater.latest(token) }
            runOnUiThread {
                busy = false
                Store.putT(this, "updCheck", System.currentTimeMillis())
                res.onSuccess { l ->
                    latest = l; updErr = null
                    if (!silent) toast(if (l.build > BuildConfig.VERSION_CODE) "새 버전 build-${l.build}이 있어요" else "최신 버전이에요")
                }.onFailure { updErr = it.message; if (!silent) toast("업데이트 확인 실패: ${it.message}") }
                render()
            }
        }.start()
    }

    private fun showUpd(t: String?) { updText = t; if (t != null) updBtn?.text = t else render() }

    private fun installUpdate(l: Updater.Latest) {
        if (busy) { if (updText == null) toast("잠시 뒤 다시 눌러 주세요"); return }
        busy = true
        showUpd("내려받는 중…")
        val token = Store.settings(this).ghToken
        Thread {
            val res = runCatching { Updater.download(this, l, token) { p -> runOnUiThread { showUpd("내려받는 중 $p%") } } }
            runOnUiThread {
                busy = false
                showUpd(null)
                res.onSuccess { f ->
                    if (!Updater.install(this, f)) { pendingApk = f; toast("'이 출처 허용'을 켜고 뒤로 돌아오면 이어서 설치돼요") }
                }.onFailure { updErr = it.message; toast("다운로드 실패: ${it.message}"); render() }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun setHere() {
        if (!Tracker.has(this, Manifest.permission.ACCESS_FINE_LOCATION)) { askPerms(); return }
        toast("현재 위치 확인 중…")
        LocationServices.getFusedLocationProviderClient(this)
            .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token)
            .addOnSuccessListener { loc ->
                if (loc == null) { toast("위치를 받지 못했어요. 위치를 켜고 다시 시도하세요"); return@addOnSuccessListener }
                val cur = Store.settings(this)
                Store.saveSettings(this, cur.copy(stopLat = loc.latitude, stopLng = loc.longitude, radius = 100, stopSetAt = System.currentTimeMillis()))
                toast("정류장 설정 (오차 약 ${loc.accuracy.toInt()}m)"); restart(); render()
            }
            .addOnFailureListener { toast("위치 오류: ${it.message}") }
    }

    private fun discover() {
        val rides = Store.rides(this)
        val found = Predictor.discoverSlots(rides)
        if (found.isEmpty()) {
            toast("기록이 부족해요 (같은 시간대에 2번 이상 탄 기록이 필요)"); return
        }
        AlertDialog.Builder(this)
            .setTitle("기록에서 찾은 배차 ${found.size}개")
            .setMessage(found.joinToString(", ") +
                "\n\n3분 안쪽으로 모인 탑승 시각이 2번 이상인 묶음의 중앙값이에요. 적용하면 배차 시각을 이걸로 바꾸고, 모든 기록을 가장 가까운 배차에 다시 붙여요.")
            .setPositiveButton("적용") { _, _ ->
                val cur = Store.settings(this)
                Store.saveSettings(this, cur.copy(slots = found, fav = cur.fav?.let { Predictor.nearestSlot(Predictor.toM(it).toDouble(), found) }))
                rides.forEach { it.slot = Predictor.nearestSlot(Predictor.minOf(it.ts), found) }
                Store.saveRides(this, rides); Notifier.scheduleNext(this); sel = null; render()
            }
            .setNegativeButton("취소", null).show()
    }

    private fun editRide(r: Ride) {
        val s = Store.settings(this)
        val opts = (s.slots + listOf("삭제")).toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${Predictor.hm(Predictor.minOf(r.ts))} 기록 — 어느 버스였나요?")
            .setItems(opts) { _, i ->
                val list = Store.rides(this)
                if (i == opts.size - 1) list.removeAll { it.ts == r.ts }
                else list.find { it.ts == r.ts }?.slot = opts[i]
                Store.saveRides(this, list); Notifier.scheduleNext(this); render()
            }.show()
    }

    // ---------- UI 도우미 ----------
    private fun night() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    private fun sign(d: Double) = "${if (d >= 0) "+" else ""}${Math.round(d)}분"
    private fun safeLabel(v: Double) = when (v) { 0.1 -> "10번 중 9번 탑승"; 0.25 -> "4번 중 3번 탑승"; else -> "반반" }

    private fun text(t: String, size: Float, bold: Boolean = false, color: Int? = null, top: Int = 4): TextView =
        TextView(this).apply {
            text = t; textSize = size; setTextColor(color ?: ink)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, dp(top), 0, 0)
            if (size > 40) { includeFontPadding = false; letterSpacing = -0.02f }
            root.addView(this)
        }

    private fun rule(h: Int) = root.addView(View(this).apply {
        setBackgroundColor(ink)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(h)).apply { topMargin = dp(4) }
    })

    private fun section(t: String) {
        root.addView(View(this).apply {
            setBackgroundColor(ink)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5)).apply { topMargin = dp(32) }
        })
        text(t, 20f, true, top = 8)
    }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; root.addView(this) }

    private fun btn(label: String, on: Boolean = false, primary: Boolean = false, f: () -> Unit) =
        Button(this).apply {
            text = label; isAllCaps = false; textSize = 15f
            if (primary || on) { setBackgroundColor(if (primary) red else ink); setTextColor(if (primary) Color.WHITE else if (night()) Color.BLACK else Color.WHITE) }
            // 배경색을 바꾸면 눌림 표시가 사라져서 따로 얹음
            if (primary || on) TypedValue().let { v ->
                theme.resolveAttribute(android.R.attr.selectableItemBackground, v, true)
                foreground = ContextCompat.getDrawable(context, v.resourceId)
            }
            setOnClickListener { f() }
        }

    private fun tableRow(vararg c: String, header: Boolean = false, hi: Boolean = false) {
        val r = row()
        val w = floatArrayOf(0.9f, 1.1f, 2f, 1.1f, 0.6f)
        c.forEachIndexed { i, v ->
            r.addView(TextView(this).apply {
                text = v; textSize = if (header) 12f else 14f
                setTextColor(if (header) mut else if (i == 3) red else ink)
                if (!header && (i == 0 || i == 3)) typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                else if (!header) typeface = Typeface.MONOSPACE
                gravity = if (i == 0) Gravity.START else Gravity.END
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w[i])
            })
        }
        r.setPadding(dp(4), dp(8), dp(4), dp(8))
        if (hi) r.setBackgroundColor(if (night()) Color.parseColor("#1D1D1D") else Color.parseColor("#EFEFEF"))
    }

    private fun edit(label: String, v: String, type: Int): EditText {
        text(label, 14f, true, top = 10)
        return EditText(this).apply { setText(v); inputType = type; textSize = 16f; root.addView(this) }
    }

    private fun switch(label: String, v: Boolean) = SwitchCompat(this).apply {
        text = label; textSize = 15f; isChecked = v; setPadding(0, dp(8), 0, dp(8)); root.addView(this)
    }
}
