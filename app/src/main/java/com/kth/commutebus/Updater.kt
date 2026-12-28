package com.kth.commutebus

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 인앱 업데이트: GitHub Releases의 최신 빌드(build-N)와 내 버전(versionCode=N)을 비교해
 * 새 APK를 받아 설치 화면을 띄운다. 비공개 저장소면 읽기 전용 토큰을 설정에 넣어야 함.
 */
object Updater {
    private const val REPO = "thnx-kwon/commute-bus"

    data class Latest(val build: Int, val assetUrl: String, val notes: String)

    private fun open(url: String, token: String, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 30_000
            instanceFollowRedirects = false
            setRequestProperty("Accept", accept)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${token.trim()}")
        }

    /** 백그라운드 스레드에서 호출. */
    fun latest(token: String): Latest {
        val con = open("https://api.github.com/repos/$REPO/releases/latest", token, "application/vnd.github+json")
        val code = con.responseCode
        if (code == 404 || code == 401) throw IllegalStateException(
            if (token.isBlank()) "저장소가 비공개라 토큰이 필요해요" else "토큰이 맞지 않거나 만료됐어요 (HTTP $code)")
        if (code != 200) throw IllegalStateException("GitHub 응답 HTTP $code")
        val o = JSONObject(con.inputStream.bufferedReader().readText())
        val build = o.getString("tag_name").removePrefix("build-").toIntOrNull() ?: 0
        val assets = o.getJSONArray("assets")
        var url = ""
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name").endsWith(".apk")) url = a.getString("url")
        }
        if (url.isEmpty()) throw IllegalStateException("최신 빌드에 APK가 없어요")
        return Latest(build, url, o.optString("name", "build-$build"))
    }

    /** APK 내려받기 (백그라운드 스레드). GitHub → 저장소 서버로 리다이렉트될 때 토큰은 떼고 받는다. */
    fun download(act: Activity, l: Latest, token: String, progress: (Int) -> Unit = {}): File {
        var con = open(l.assetUrl, token, "application/octet-stream")
        var hops = 0
        while (con.responseCode in 300..399 && hops++ < 5) {
            val next = con.getHeaderField("Location")
            con = (URL(next).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 60_000
            }
        }
        if (con.responseCode != 200) throw IllegalStateException("다운로드 실패 HTTP ${con.responseCode}")
        val dir = File(act.cacheDir, "apk").apply { mkdirs() }
        val f = File(dir, "update.apk")
        val total = con.contentLengthLong
        var got = 0L
        var last = -1
        con.inputStream.use { inp ->
            f.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n); got += n
                    val pct = if (total > 0) (got * 100 / total).toInt() else 0
                    if (pct != last) { last = pct; progress(pct) }
                }
            }
        }
        if (total > 0 && got != total) throw IllegalStateException("받다가 끊겼어요. 다시 눌러 주세요")
        return f
    }

    fun canInstall(act: Activity) = act.packageManager.canRequestPackageInstalls()

    /** UI 스레드에서 호출: 설치 화면 열기. 처음 한 번은 '이 출처 허용'이 필요. */
    fun install(act: Activity, f: File): Boolean {
        if (!canInstall(act)) {
            act.startActivity(Intent(AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
            return false
        }
        val uri = FileProvider.getUriForFile(act, "${act.packageName}.files", f)
        act.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        return true
    }
}
