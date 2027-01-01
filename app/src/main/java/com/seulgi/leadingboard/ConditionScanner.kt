package com.seulgi.leadingboard

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v2.0.8 — 조건검색 엔진 공용 스캐너.
 *
 * v1.3~v2.0.7까지 MainActivity 안에만 있던 조건검색 스캔(세력_돌파 · 초강세업글_돌파 · 정배열_이격)을
 * 이 파일로 추출해, 화면이 꺼지거나 앱이 백그라운드여도 [ScanForegroundService]가 같은 로직을
 * 그대로 돌릴 수 있게 했다. WebView JS setInterval은 백그라운드에서 Android가 멈추므로 쓰지 않는다.
 *
 * - 조건식 3종·후보 풀·정렬·신호등·위험 공시/뉴스·일별 기록·최초 포착 시각·돌파 이력: v2.0.7과 100% 동일
 * - 알림 채널 condition_alerts_chime_v2 (2번 상승 3음 차임) / condition_alerts_muted_v2 (무음) — 소리 ON/OFF은
 *   scan_prefs.sound_enabled 값(앱 🔔 버튼이 저장)을 따른다.
 * - SharedPreferences(scan_prefs)의 alerted_today_{yyyy-MM-dd} · first_seen_{yyyy-MM-dd} · records_{yyyy-MM-dd} ·
 *   breakout_history · last_scan_done_at · scan_interval_sec · scan_auto · sound_enabled 를 MainActivity와 동일 형식으로 읽고 쓴다.
 * - 자동 스캔은 평일 07:50~20:05 KST(NXT 장전·정규·시간외)에만 실제 네트워크 요청을 하고, 그 밖에는
 *   ScanForegroundService 상태 문구가 "장외 대기 중" 으로 바뀐다.
 */
object ConditionScanner {

    const val SCAN_PREFS = "scan_prefs"
    const val CHANNEL_ID = "condition_alerts_chime_v2"
    const val CHANNEL_ID_SILENT = "condition_alerts_muted_v2"
    const val NOTIF_ID = 1401
    const val SCAN_STATUS_CHANNEL_ID = "scan_service_status"
    const val SCAN_STATUS_NOTIF_ID = 1410

    // 평일 07:50 ~ 20:05 KST (분 단위) — NXT 프리마켓 08:00 · 정규장 · 시간외 20:00 포함
    const val MARKET_OPEN_MINUTE = 7 * 60 + 50
    const val MARKET_CLOSE_MINUTE = 20 * 60 + 5

    val SCAN_INTERVAL_SECS = listOf(10, 30, 60, 180, 300)
    val SCAN_FORMULAS = listOf("세력_돌파", "초강세업글_돌파", "초강세 시그널", "정배열_이격")
    private val SCAN_EXCLUDE_KEYWORDS = listOf(
        "스팩", "리츠", "KODEX", "TIGER", "ACE", "SOL", "RISE", "PLUS", "HANARO", "ETF", "ETN"
    )
    private const val RISK_CACHE_MS = 15L * 60 * 1000
    private const val INVESTOR_CACHE_MS = 5L * 60 * 1000
    private val RISK_KEYWORDS = listOf(
        "유상증자", "전환사채", "투자경고", "투자위험", "단기과열", "매매거래정지",
        "감자", "상장폐지", "불성실공시", "최대주주 변경", "최대주주변경"
    )
    private val RISK_LATIN_REGEX = Regex("(?<![A-Za-z])(CB|BW)(?![A-Za-z])")

    private val kst: TimeZone = TimeZone.getTimeZone("Asia/Seoul")
    private val scanning = AtomicBoolean(false)
    private val scanExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        12, 12, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }
    private val riskCache = ConcurrentHashMap<String, RiskInfo>()
    private val investorCache = ConcurrentHashMap<String, Pair<Long, Long?>>()

    // 주도주 스냅샷(MainActivity)이 오늘 상위 8개 테마 종목코드를 넣어 주면 신호등 겹침 점수에 쓴다.
    @Volatile
    var topThemeCodes: Set<String> = emptySet()

    @Volatile
    private var lastScanDoneMs = 0L
    @Volatile
    private var lastScanDurMs = 0L

    private class RiskInfo(
        val hasRisk: Boolean,
        val hasNews: Boolean,
        val items: JSONArray,
        val ts: Long
    )

    private data class ScanCandidate(
        val code: String,
        val name: String,
        val closeP: Long,
        val rate: Double,
        val mcap: Long
    )

    private data class DayBar(
        val date: String,
        val o: Long,
        val h: Long,
        val l: Long,
        val c: Long,
        val v: Long
    )

    private class ScanHit(
        val formula: String,
        val code: String,
        val name: String,
        val cp: Long,
        val op: Long,
        val hi: Long,
        val lo: Long,
        val prev: Long,
        val rate: Double,
        val tvEok: Long
    ) {
        var prevHit: Boolean = false
        var prevBreakout: String = ""
        var prevSignal: String = ""
        var distToBreakout: Double = 0.0
        var triggerPrice: Long = 0L
        var firstSeen: String = ""

        // v1.7 체크 신호등 입력값
        var disp5: Double = 999.0
        var prevTvEok: Long = 0
        var overlap: Boolean = false
        var hasInvestor: Boolean = false
        var investorNet: Long = 0

        // v1.7 체크 신호등 결과 · 위험 공시/뉴스
        var isOverheated: Boolean = false
        var signalScore: Int = 0
        var signal: String = "yellow"
        var riskHas: Boolean = false
        var newsHas: Boolean = false
        var riskItems: JSONArray = JSONArray()

        fun toJson(): JSONObject = JSONObject().apply {
            put("formula", formula)
            put("code", code)
            put("name", name)
            put("cp", cp)
            put("op", op)
            put("hi", hi)
            put("lo", lo)
            put("prev", prev)
            put("rate", rate)
            put("tv_eok", tvEok)
            put("session", "KRX")
            put("prevHit", prevHit)
            put("prevBreakout", prevBreakout)
            put("prevSignal", prevSignal)
            put("distToBreakout", distToBreakout)
            put("triggerPrice", triggerPrice)
            put("firstSeen", firstSeen)
            put("disp5", Math.round(disp5 * 10.0) / 10.0)
            put("prev_tv_eok", prevTvEok)
            put("overlap", overlap)
            put("hasInvestor", hasInvestor)
            put("investorNet", investorNet)
            put("overheated", isOverheated)
            put("score", signalScore)
            put("signal", signal)
            put("riskHas", riskHas)
            put("newsHas", newsHas)
            put("riskItems", riskItems)
        }
    }

    // ---------------------------------------------------------------------
    // 공용 상태 · 주기 · 장 시간
    // ---------------------------------------------------------------------

    fun isScanning(): Boolean = scanning.get()

    fun intervalLabel(sec: Int): String = when (sec) {
        10 -> "10초"
        30 -> "30초"
        60 -> "1분"
        180 -> "3분"
        300 -> "5분"
        else -> "${sec}초"
    }

    fun scanIntervalSeconds(ctx: Context): Int {
        val s = ctx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE).getInt("scan_interval_sec", 60)
        return if (s in SCAN_INTERVAL_SECS) s else 60
    }

    fun lastScanDoneAt(ctx: Context): Long =
        ctx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE).getLong("last_scan_done_at", 0L)

    fun lastScanTimeLabel(ctx: Context): String {
        val ms = lastScanDoneAt(ctx)
        if (ms <= 0L) return "--:--"
        return SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(Date(ms))
    }

    // 정규장 창: 평일 09:00~15:30 KST (초강세 시그널 자동 스캔 전용)
    fun isRegularMarketWindow(cal: Calendar = Calendar.getInstance(kst)): Boolean {
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return minute in (9 * 60)..(15 * 60 + 30)
    }

    // 자동 스캔 창: 평일 07:50~20:05 KST (주말 제외)
    fun isAutoScanWindow(cal: Calendar = Calendar.getInstance(kst)): Boolean {
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return minute in MARKET_OPEN_MINUTE..MARKET_CLOSE_MINUTE
    }

    // v1.7 주기 옵션: 10초(휴식) · 30초 · 1분(기본) · 3분 · 5분 — 모두 '스캔 완료 시점' 기준으로 다음 스캔을 예약
    fun autoScanWaitMs(ctx: Context): Long {
        return when (val s = scanIntervalSeconds(ctx)) {
            10 -> 10_000L // 직전 스캔 완료 후 10초 대기(실제 간격 ≈ 스캔시간 + 10초 ≈ 22초)
            30 -> max(15_000L, 30_000L - lastScanDurMs) // 완료 후 최소 15초 대기, 목표 주기 30초
            else -> s * 1000L
        }
    }

    // ---------------------------------------------------------------------
    // 스캔 진입점 — MainActivity(수동 ↻ · 첫 화면 채우기)와 ScanForegroundService(백그라운드 자동)가 함께 쓴다.
    // 반환값 true = 이번 호출로 스캔이 시작됨(중첩·장외·자동 OFF·직전 완료 직후면 false)
    // ---------------------------------------------------------------------

    fun startScan(
        ctx: Context,
        auto: Boolean,
        force: Boolean = false,
        onProgress: ((JSONObject) -> Unit)? = null,
        onResult: ((JSONObject) -> Unit)? = null
    ): Boolean {
        val appCtx = ctx.applicationContext
        val prefs = appCtx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE)
        if (lastScanDoneMs <= 0L) lastScanDoneMs = prefs.getLong("last_scan_done_at", 0L)
        val now = System.currentTimeMillis()
        if (auto && !force) {
            if (!prefs.getBoolean("scan_auto", true)) return false
            if (!isAutoScanWindow()) return false
            // 다음 주기는 '직전 스캔 완료 시점' 기준 — 완료 후 대기 시간이 지나야 시작해 중복·중첩을 막는다
            val waitMs = autoScanWaitMs(appCtx)
            if (lastScanDoneMs > 0 && now - lastScanDoneMs < waitMs - 400L) return false
        }
        if (!scanning.compareAndSet(false, true)) return false
        try {
            scanExecutor.execute {
                val startedAt = System.currentTimeMillis()
                val payload = try {
                    buildConditionScan(appCtx, startedAt, auto) { obj -> onProgress?.invoke(obj) }
                } catch (e: Exception) {
                    JSONObject().apply {
                        put("error", e.message ?: e.javaClass.simpleName)
                        put("results", JSONObject())
                    }
                }
                try {
                    handleScanAlerts(appCtx, payload, auto)
                } catch (_: Exception) {
                }
                lastScanDurMs = System.currentTimeMillis() - startedAt
                lastScanDoneMs = System.currentTimeMillis()
                prefs.edit().putLong("last_scan_done_at", lastScanDoneMs).apply()
                scanning.set(false)
                try {
                    onResult?.invoke(payload)
                } catch (_: Exception) {
                }
            }
            return true
        } catch (_: Exception) {
            scanning.set(false)
            return false
        }
    }

    // 오늘 처음 포착된 (formula:code)는 alerted_today_{yyyy-MM-dd} 셋에 기록해
    // 5분/1분마다 같은 종목이 다시 울리지 않게 한다. 새 포착은 auto 스캔(장중)에서만 알림 발송.
    private fun handleScanAlerts(ctx: Context, scanJson: JSONObject, auto: Boolean) {
        if (scanJson.has("error")) return
        val results = scanJson.optJSONObject("results") ?: return
        val prefs = ctx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE)
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = kst }
        val dayKey = "alerted_today_" + dayFmt.format(Date())
        val alerted = HashSet(prefs.getStringSet(dayKey, emptySet()) ?: emptySet())
        val newHits = ArrayList<JSONObject>()
        val curKeys = HashSet<String>()

        for (formula in SCAN_FORMULAS) {
            val arr = results.optJSONArray(formula) ?: continue
            for (i in 0 until arr.length()) {
                val h = arr.optJSONObject(i) ?: continue
                val code = h.optString("code")
                if (code.isEmpty()) continue
                val k = "$formula:$code"
                curKeys.add(k)
                if (k !in alerted) newHits.add(h)
            }
        }

        if (curKeys.isNotEmpty() && !alerted.containsAll(curKeys)) {
            val merged = HashSet(alerted)
            merged.addAll(curKeys)
            val ed = prefs.edit().putStringSet(dayKey, merged)
            // 이전 날짜의 alerted_today_* 키 정리
            for (k in prefs.all.keys) {
                if (k.startsWith("alerted_today_") && k != dayKey) ed.remove(k)
            }
            ed.apply()
        }

        if (auto && newHits.isNotEmpty() && isAutoScanWindow()) {
            sendScanNotification(ctx, newHits)
        }
    }

    private fun sendScanNotification(ctx: Context, hits: List<JSONObject>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return

        val title = "조건검색 포착 (${hits.size}건)"
        val lines = ArrayList<String>()
        for (h in hits.take(4)) {
            val rate = h.optDouble("rate", 0.0)
            val rateStr = (if (rate > 0) "+" else "") + String.format(Locale.US, "%.1f", rate) + "%"
            lines.add("${h.optString("formula")}: ${h.optString("name")} ($rateStr)")
        }
        if (hits.size > 4) lines.add("외 ${hits.size - 4}건")
        val body = lines.joinToString("\n")

        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            ctx, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val soundOn = ctx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE).getBoolean("sound_enabled", true)
        val channelId = if (soundOn) CHANNEL_ID else CHANNEL_ID_SILENT
        val notif = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(R.drawable.ic_stat_scan)
            .setContentTitle(title)
            .setContentText(lines.firstOrNull() ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try {
            nm.notify(NOTIF_ID, notif)
        } catch (_: SecurityException) {
        }
    }

    // ---------------------------------------------------------------------
    // 알림 채널 — v1.7 소리 ON/OFF 채널 2개(2번 상승 3음 차임/무음) + v2.0.8 서비스 상시 상태 채널
    // ---------------------------------------------------------------------

    fun ensureAlertChannels(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        // v1.6의 예전 기본음 채널은 정리 (v2 채널로 교체)
        try {
            nm.deleteNotificationChannel("condition_alerts")
            nm.deleteNotificationChannel("condition_alerts_silent")
        } catch (_: Exception) {
        }
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val soundUri = Uri.parse("android.resource://${ctx.packageName}/raw/scan_alert")
            val channel = NotificationChannel(
                CHANNEL_ID,
                "조건검색 포착 알림 (2번 상승 차임)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "자동검색에서 새 종목이 포착되면 전용 2번 상승 차임·진동으로 알려 줘"
                setSound(soundUri, audioAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 150, 250)
                enableLights(true)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
        if (nm.getNotificationChannel(CHANNEL_ID_SILENT) == null) {
            val silent = NotificationChannel(
                CHANNEL_ID_SILENT,
                "조건검색 포착 알림 (무음)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "소리 OFF일 때 새 종목이 포착되면 진동으로만 알려 줘"
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 150, 250)
                enableLights(true)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(silent)
        }
    }

    fun ensureStatusChannel(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(SCAN_STATUS_CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            SCAN_STATUS_CHANNEL_ID,
            "검색기 백그라운드 감시 상태",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "백그라운드 조건검색 감시가 도는 동안 조용히 표시되는 상시 상태 알림"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = NotificationCompat.VISIBILITY_SECRET
        }
        nm.createNotificationChannel(ch)
    }

    // ---------------------------------------------------------------------
    // 스캔 파이프라인 (v2.0.7 MainActivity에서 그대로 이식)
    // ---------------------------------------------------------------------

    private fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0
    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    private fun fetchJson(url: String, timeoutMs: Int): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchJsonArray(url: String, timeoutMs: Int): JSONArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return JSONArray(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun optStr(o: JSONObject?, key: String, def: String = ""): String {
        if (o == null || !o.has(key)) return def
        val v = o.opt(key)
        if (v == null || v == JSONObject.NULL) return def
        return v.toString()
    }

    private fun parseLong(val0: Any?, default: Long = 0L): Long {
        if (val0 == null || val0 == JSONObject.NULL) return default
        if (val0 is Number) return val0.toLong()
        val s = val0.toString().replace(Regex("[^0-9\\-]"), "")
        if (s.isEmpty() || s == "-") return default
        return s.toLongOrNull() ?: default
    }

    private fun parseDouble(val0: Any?, default: Double = 0.0): Double {
        if (val0 == null || val0 == JSONObject.NULL) return default
        if (val0 is Number) return val0.toDouble()
        val s = val0.toString().replace(",", "").replace("%", "").trim()
        if (s.isEmpty()) return default
        return s.toDoubleOrNull() ?: default
    }

    private fun fetchText(url: String, timeoutMs: Int, limitBytes: Int = 1_048_576): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $url")
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (total < limitBytes) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    val take = min(n, limitBytes - total)
                    out.write(buf, 0, take)
                    total += take
                }
                out.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private fun scanChartUrl(code: String, startCompact: String, endCompact: String): String =
        "https://m.stock.naver.com/front-api/external/chart/domestic/info?symbol=$code&requestType=1&startTime=$startCompact&endTime=$endCompact&timeframe=day"

    // 응답은 파이썬 리터럴 형태([['20261229', 시, 고, 저, 종, 거래량, ...], ...]) → 날짜+숫자 6개 행만 정규식으로 안전 파싱
    private val chartRowRegex = Regex(
        "\\[\\s*[\"']?(\\d{8})[\"']?\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)"
    )

    private fun parseChartRows(txt: String): List<DayBar> {
        val rows = ArrayList<DayBar>()
        for (m in chartRowRegex.findAll(txt)) {
            val g = m.groupValues
            val c = g[5].toLongOrNull() ?: continue
            if (c == 0L) continue
            val o = g[2].toLongOrNull() ?: 0L
            val h = g[3].toLongOrNull() ?: 0L
            val l = g[4].toLongOrNull() ?: 0L
            val v = g[6].toLongOrNull() ?: 0L
            rows.add(DayBar(g[1], o, h, l, c, v))
        }
        return rows
    }

    private fun ema(series: DoubleArray, period: Int): Double {
        val k = 2.0 / (period + 1)
        var value = series[0]
        for (i in 1 until series.size) {
            value = series[i] * k + value * (1 - k)
        }
        return value
    }

    // check.sh 의 calc_rsi_series(Wilder RSI 14)와 동일
    private fun calcRsiSeries(closes: DoubleArray, period: Int = 14): DoubleArray {
        val n = closes.size
        if (n <= period) return DoubleArray(0)
        val gains = DoubleArray(n - 1) { max(closes[it + 1] - closes[it], 0.0) }
        val losses = DoubleArray(n - 1) { max(closes[it] - closes[it + 1], 0.0) }
        var avgG = gains.copyOfRange(0, period).sum() / period
        var avgL = losses.copyOfRange(0, period).sum() / period
        val out = ArrayList<Double>(n - 1 - period)
        for (i in period until gains.size) {
            avgG = (avgG * (period - 1) + gains[i]) / period
            avgL = (avgL * (period - 1) + losses[i]) / period
            out.add(if (avgL == 0.0) 100.0 else 100.0 - 100.0 / (1.0 + avgG / avgL))
        }
        return out.toDoubleArray()
    }

    private fun parseSignedLong(v: Any?): Long? {
        if (v == null || v == JSONObject.NULL) return null
        val t = v.toString().replace(",", "").replace("+", "").trim()
        if (t.isEmpty() || t == "-") return null
        return t.toLongOrNull()
    }

    // 최근 확정 외인+기관 순매수 합계(주) — /api/stock/{code}/trend 첫 행(가장 최근 확정일)
    private fun fetchInvestorNet(codes: List<String>): HashMap<String, Long?> {
        val out = HashMap<String, Long?>()
        if (codes.isEmpty()) return out
        val now = System.currentTimeMillis()
        val todo = ArrayList<String>()
        for (c in codes) {
            val cached = investorCache[c]
            if (cached != null && now - cached.first < INVESTOR_CACHE_MS) {
                out[c] = cached.second
            } else {
                todo.add(c)
            }
        }
        if (todo.isEmpty()) return out
        val futures = todo.map { c ->
            scanExecutor.submit(Callable {
                val net: Long? = try {
                    val arr = fetchJsonArray("https://m.stock.naver.com/api/stock/$c/trend", 5000)
                    val first = arr.optJSONObject(0)
                    if (first == null) null else {
                        val f = parseSignedLong(first.opt("foreignerPureBuyQuant"))
                        val o = parseSignedLong(first.opt("organPureBuyQuant"))
                        if (f == null && o == null) null else (f ?: 0L) + (o ?: 0L)
                    }
                } catch (_: Exception) {
                    null
                }
                c to net
            })
        }
        for (f in futures) {
            try {
                val r = f.get(12, TimeUnit.SECONDS)
                investorCache[r.first] = Pair(now, r.second)
                out[r.first] = r.second
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun htmlUnescape(raw: String): String = raw
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")

    private fun isRiskTitle(title: String): Boolean {
        for (k in RISK_KEYWORDS) if (title.contains(k)) return true
        return RISK_LATIN_REGEX.containsMatchIn(title)
    }

    private fun parseDateTimeMs(raw: String): Long {
        return try {
            if (raw.contains("T")) {
                val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = kst }
                val t = if (raw.length >= 19) raw.substring(0, 19) else raw
                f.parse(t)?.time ?: 0L
            } else if (raw.length >= 12 && raw.substring(0, 12).all { it.isDigit() }) {
                val f = SimpleDateFormat("yyyyMMddHHmm", Locale.US).apply { timeZone = kst }
                f.parse(raw.substring(0, 12))?.time ?: 0L
            } else 0L
        } catch (_: Exception) {
            0L
        }
    }

    // v1.7.1: 같은 날(KST)이면 HH:mm, 아니면 MM.dd
    private fun formatWhen(ms: Long): String {
        if (ms <= 0L) return ""
        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = kst }
        val now = System.currentTimeMillis()
        return if (dayFmt.format(Date(now)) == dayFmt.format(Date(ms))) {
            SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(Date(ms))
        } else {
            SimpleDateFormat("MM.dd", Locale.US).apply { timeZone = kst }.format(Date(ms))
        }
    }

    private fun fetchRiskInfo(codes: List<String>): HashMap<String, RiskInfo> {
        val out = HashMap<String, RiskInfo>()
        if (codes.isEmpty()) return out
        val now = System.currentTimeMillis()
        val todo = ArrayList<String>()
        for (c in codes) {
            val cached = riskCache[c]
            if (cached != null && now - cached.ts < RISK_CACHE_MS) out[c] = cached else todo.add(c)
        }
        if (todo.isEmpty()) return out
        val futures = todo.map { c ->
            scanExecutor.submit(Callable {
                val raw = ArrayList<Triple<Long, String, String>>()
                var hasRisk = false
                var hasNews = false
                try {
                    val arr = fetchJsonArray("https://m.stock.naver.com/api/stock/$c/disclosure", 5000)
                    val limit = min(arr.length(), 10)
                    for (i in 0 until limit) {
                        val o = arr.optJSONObject(i) ?: continue
                        val t = htmlUnescape(optStr(o, "title")).trim()
                        if (t.isEmpty()) continue
                        val ms = parseDateTimeMs(optStr(o, "datetime", ""))
                        raw.add(Triple(ms, "공시", t))
                        if (isRiskTitle(t)) hasRisk = true
                    }
                } catch (_: Exception) {
                }
                try {
                    val groups = fetchJsonArray("https://api.stock.naver.com/news/stock/$c?page=1&pageSize=10", 5000)
                    var added = 0
                    for (i in 0 until groups.length()) {
                        val g = groups.optJSONObject(i) ?: continue
                        val items = g.optJSONArray("items") ?: continue
                        for (j in 0 until items.length()) {
                            val o = items.optJSONObject(j) ?: continue
                            val t = htmlUnescape(optStr(o, "title")).trim()
                            if (t.isEmpty()) continue
                            hasNews = true
                            raw.add(Triple(parseDateTimeMs(optStr(o, "datetime", "")), "뉴스", t))
                            if (isRiskTitle(t)) hasRisk = true
                            added++
                            if (added >= 10) break
                        }
                        if (added >= 10) break
                    }
                } catch (_: Exception) {
                }
                raw.sortByDescending { it.first }
                val itemsJson = JSONArray()
                for (x in raw.take(3)) {
                    itemsJson.put(JSONObject().apply {
                        put("type", x.second)
                        put("title", x.third)
                        put("when", formatWhen(x.first))
                    })
                }
                c to RiskInfo(hasRisk, hasNews, itemsJson, System.currentTimeMillis())
            })
        }
        for (f in futures) {
            try {
                val r = f.get(15, TimeUnit.SECONDS)
                riskCache[r.first] = r.second
                out[r.first] = r.second
            } catch (_: Exception) {
            }
        }
        return out
    }

    // isOverheated: 당일 등락률 >= 15% 또는 윗꼬리 비율((고가-현재)/(고가-저가)) >= 0.45 && 고가>저가 → 🔴 추격금지
    // 아니면 0~4점: 5일선 이격<=107% (+1), 대금>=100억 or 전일대비 2배↑ (+1), 상위 8테마 포함 (+1), 외인+기관 순매수>0 (+1)
    // 3~4점 🟢 주목, 0~2점 🟡 관망
    private fun computeSignal(h: ScanHit) {
        val range = h.hi - h.lo
        val wick = if (range > 0) (h.hi - h.cp).toDouble() / range.toDouble() else 0.0
        h.isOverheated = h.rate >= 15.0 || (range > 0 && wick >= 0.45)
        if (h.isOverheated) {
            h.signal = "red"
            h.signalScore = 0
            return
        }
        var score = 0
        if (h.disp5 > 0 && h.disp5 <= 107.0) score++
        if (h.tvEok >= 100 || (h.prevTvEok > 0 && h.tvEok >= h.prevTvEok * 2)) score++
        if (h.overlap) score++
        if (h.hasInvestor && h.investorNet > 0) score++
        h.signalScore = score
        h.signal = if (score >= 3) "green" else "yellow"
    }

    // 일별 포착 기록: SharedPreferences records_{yyyy-MM-dd} JSON (최근 30일 보관)
    // 같은 날짜+검색기+종목 중복은 최초 포착 시각·포착가 보존, 마지막 조회가만 갱신
    private fun updateDailyRecords(ctx: Context, allHits: List<ScanHit>): JSONObject {
        val prefs = ctx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE)
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = kst }
        val today = dayFmt.format(Date())
        val todayKey = "records_$today"
        val recObj = try {
            JSONObject(prefs.getString(todayKey, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        val nowHm = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(Date())

        for (h in allHits) {
            val k = "${h.formula}:${h.code}"
            val old = recObj.optJSONObject(k)
            val ent = if (old != null) old else JSONObject().apply {
                put("formula", h.formula)
                put("code", h.code)
                put("name", h.name)
                put("time", h.firstSeen.ifEmpty { nowHm })
                put("cp", h.cp) // 최초 포착 당시 가격 — 이후 스캔에서 덮어쓰지 않는다
                put("lastCp", h.cp)
            }
            ent.put("name", h.name)
            ent.put("lastCp", h.cp)
            ent.put("sig", h.signal)
            ent.put("score", h.signalScore)
            ent.put("overheated", h.isOverheated)
            ent.put("rate", h.rate)
            ent.put("riskHas", h.riskHas)
            ent.put("newsHas", h.newsHas)
            recObj.put(k, ent)
        }

        // 오늘 기록 전체의 마지막 조회가 갱신 (실시간 시세 1회 배치 호출)
        val codes = ArrayList<String>()
        for (k in recObj.keys()) {
            val c = recObj.optJSONObject(k)?.optString("code") ?: ""
            if (c.isNotEmpty() && c !in codes) codes.add(c)
        }
        if (codes.isNotEmpty()) {
            try {
                val rtData = fetchJson(
                    "https://polling.finance.naver.com/api/realtime/domestic/stock/${codes.joinToString(",")}",
                    6000
                )
                val datas = rtData.optJSONArray("datas") ?: JSONArray()
                val priceMap = HashMap<String, Long>()
                for (i in 0 until datas.length()) {
                    val it = datas.optJSONObject(i) ?: continue
                    val c = optStr(it, "itemCode")
                    val p = parseLong(it.opt("closePrice"), 0L)
                    if (c.isNotEmpty() && p > 0) priceMap[c] = p
                }
                for (k in recObj.keys().asSequence().toList()) {
                    val ent = recObj.optJSONObject(k) ?: continue
                    val p = priceMap[ent.optString("code")]
                    if (p != null && p > 0) ent.put("lastCp", p)
                }
            } catch (_: Exception) {
            }
        }

        // 최근 30일만 보관
        val cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000L
        val parseFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = kst }
        val ed = prefs.edit().putString(todayKey, recObj.toString())
        for (key in prefs.all.keys.toList()) {
            if (!key.startsWith("records_")) continue
            val d = key.removePrefix("records_")
            val ms = try { parseFmt.parse(d)?.time ?: 0L } catch (_: Exception) { 0L }
            if (ms in 1 until cutoff) ed.remove(key)
        }
        ed.apply()

        val byDate = JSONObject()
        val dateList = ArrayList<String>()
        for (key in prefs.all.keys) {
            if (!key.startsWith("records_")) continue
            val d = key.removePrefix("records_")
            val ms = try { parseFmt.parse(d)?.time ?: 0L } catch (_: Exception) { 0L }
            if (ms in 1 until cutoff) continue
            dateList.add(d)
        }
        dateList.sortDescending()
        for (d in dateList) {
            val o = try {
                JSONObject(prefs.getString("records_$d", "{}") ?: "{}")
            } catch (_: Exception) {
                JSONObject()
            }
            val entries = ArrayList<JSONObject>()
            for (k in o.keys()) o.optJSONObject(k)?.let { entries.add(it) }
            entries.sortBy { it.optString("time") }
            val arr = JSONArray()
            for (e in entries) {
                val cp = e.optLong("cp", 0L)
                val lastCp = e.optLong("lastCp", cp)
                val pct = if (cp > 0) round2((lastCp - cp).toDouble() * 100.0 / cp.toDouble()) else 0.0
                arr.put(JSONObject().apply {
                    put("formula", e.optString("formula"))
                    put("code", e.optString("code"))
                    put("name", e.optString("name"))
                    put("time", e.optString("time"))
                    put("cp", cp)
                    put("lastCp", lastCp)
                    put("pct", pct)
                    put("sig", e.optString("sig", "yellow"))
                    put("score", e.optInt("score", 0))
                    put("overheated", e.optBoolean("overheated", false))
                    put("rate", e.optDouble("rate", 0.0))
                    put("riskHas", e.optBoolean("riskHas", false))
                    put("newsHas", e.optBoolean("newsHas", false))
                })
            }
            byDate.put(d, arr)
        }
        return JSONObject().apply {
            put("today", today)
            put("dates", JSONArray(dateList))
            put("byDate", byDate)
        }
    }

    private fun scanOneStock(
        cand: ScanCandidate,
        startCompact: String,
        endCompact: String,
        lastTraded: String,
        allowSignal: Boolean
    ): List<ScanHit> {
        val txt = fetchText(scanChartUrl(cand.code, startCompact, endCompact), 8000, 1_048_576)
        val rows = parseChartRows(txt)
        val n = rows.size
        if (n < 62 || rows[n - 1].date != lastTraded) return emptyList()

        val d0 = rows[n - 1]
        val d1 = rows[n - 2]
        val o0 = d0.o
        val h0 = d0.h
        val l0 = d0.l
        val c0 = d0.c
        val v0 = d0.v
        val c1 = d1.c
        val v1 = d1.v
        val closes = DoubleArray(n) { rows[it].c.toDouble() }
        val vols = DoubleArray(n) { rows[it].v.toDouble() }
        val matched = ArrayList<ScanHit>()

        val val0 = c0.toDouble() * v0.toDouble()
        val val1 = c1.toDouble() * v1.toDouble()
        var sumVal5 = 0.0
        for (i in n - 6 until n - 1) sumVal5 += rows[i].c.toDouble() * rows[i].v.toDouble()
        val avg5Val = sumVal5 / 5.0
        var hi20 = Long.MIN_VALUE
        for (i in n - 20 until n) if (rows[i].h > hi20) hi20 = rows[i].h
        val ma5b = closes.copyOfRange(n - 5, n).sum() / 5.0
        val disp5b = if (ma5b > 0) (c0.toDouble() / ma5b) * 100.0 else 999.0

        fun addHit(formula: String) {
            matched.add(
                ScanHit(
                    formula = formula,
                    code = cand.code,
                    name = cand.name,
                    cp = c0,
                    op = o0,
                    hi = h0,
                    lo = l0,
                    prev = c1,
                    rate = round2(cand.rate),
                    tvEok = Math.round(val0 / 100_000_000.0)
                ).apply {
                    disp5 = disp5b
                    prevTvEok = Math.round(val1 / 100_000_000.0)
                }
            )
        }

        // 1. 세력_돌파 (5일선 이격도 107% 이하 · v1.5 대금 100억~2,000억 / 전일 50억 이하)
        if (cand.mcap >= 2000 && cand.rate >= 5.0 && cand.rate <= 15.0 &&
            val0 >= 10_000_000_000.0 && val0 <= 200_000_000_000.0 &&
            val1 <= 5_000_000_000.0 && v1 <= 500_000 &&
            avg5Val <= 100_000_000_000.0 && h0 >= hi20 && disp5b <= 107.0
        ) {
            addHit("세력_돌파")
        }

        // 2. 정배열_이격 (시총 1,000억~2조 · 대금 50억 · 양봉 · 5·20선 모두 60일선 돌파 당일 · 5·20 이격 105~112% · RSI 50~65)
        val ma5 = closes.copyOfRange(n - 5, n).sum() / 5.0
        val ma20 = closes.copyOfRange(n - 20, n).sum() / 20.0
        val ma60 = closes.copyOfRange(n - 60, n).sum() / 60.0
        val prevMa5 = closes.copyOfRange(n - 6, n - 1).sum() / 5.0
        val prevMa20 = closes.copyOfRange(n - 21, n - 1).sum() / 20.0
        val prevMa60 = closes.copyOfRange(n - 61, n - 1).sum() / 60.0
        if (cand.mcap >= 1000 && cand.mcap <= 20000 && val0 >= 5_000_000_000.0 && n >= 65 && c0 > o0) {
            val freshCross60 = (ma5 > ma60 && ma20 > ma60) && (prevMa5 <= prevMa60 || prevMa20 <= prevMa60)
            if (freshCross60) {
                val disp520 = (ma5 / ma20) * 100.0
                if (disp520 >= 105.0 && disp520 <= 112.0) {
                    val rsis = calcRsiSeries(closes, 14)
                    if (rsis.isNotEmpty() && rsis.last() >= 50.0 && rsis.last() <= 65.0) {
                        addHit("정배열_이격")
                    }
                }
            }
        }

        // 3. 초강세업글_돌파 (300일 지수 볼린저 상한선 & 엔벨로프(30,10) 상한선 동시 돌파 · 5일 평균거래량 50만주 · 거래대금 100억↑ · 5>224선)
        if (n >= 301 && val0 >= 10_000_000_000.0 && (vols.copyOfRange(n - 5, n).sum() / 5.0) >= 500_000.0) {
            val ma5u = closes.copyOfRange(n - 5, n).sum() / 5.0
            val ma224u = closes.copyOfRange(n - 224, n).sum() / 224.0
            if (ma5u > ma224u) {
                val ma30u = closes.copyOfRange(n - 30, n).sum() / 30.0
                val env30Upper = ma30u * 1.10
                val c300 = closes.copyOfRange(n - 300, n)
                val ema300 = ema(c300, 300)
                val mean300 = c300.sum() / 300.0
                var sq = 0.0
                for (x in c300) sq += (x - mean300) * (x - mean300)
                val std300 = sqrt(sq / 300.0)
                val bb300Upper = ema300 + 2.0 * std300

                // 전일(c1) 기준 상한선: 어제는 둘 중 하나라도 아래였다가 오늘(c0) 둘 다 돌파한 종목만 포착
                val prevCloses = closes.copyOfRange(0, n - 1)
                val pn = prevCloses.size
                val env30UpperPrev = (prevCloses.copyOfRange(pn - 30, pn).sum() / 30.0) * 1.10
                val pc300 = prevCloses.copyOfRange(pn - 300, pn)
                val ema300Prev = ema(pc300, 300)
                val mean300Prev = pc300.sum() / 300.0
                var sqPrev = 0.0
                for (x in pc300) sqPrev += (x - mean300Prev) * (x - mean300Prev)
                val std300Prev = sqrt(sqPrev / 300.0)
                val bb300UpperPrev = ema300Prev + 2.0 * std300Prev

                if ((c0.toDouble() > env30Upper && c0.toDouble() > bb300Upper) &&
                    (c1.toDouble() <= env30UpperPrev || c1.toDouble() <= bb300UpperPrev)
                ) {
                    addHit("초강세업글_돌파")
                }

                // 4. 초강세 시그널 (정규장 전용 · 초강세업글_돌파 쌍둥이 뼈대 + 설거지 5중 차단 선취매)
                if (allowSignal && val0 >= 5_000_000_000.0) {
                    val trigS = max(bb300Upper, env30Upper)
                    val distS = if (trigS > 0.0) (c0.toDouble() - trigS) / trigS * 100.0 else 999.0
                    val notYet = !(c0.toDouble() > bb300Upper && c0.toDouble() > env30Upper)
                    val disp5S = if (ma5u > 0.0) (c0.toDouble() / ma5u) * 100.0 else 999.0
                    val nearHigh = if (h0 > 0L) (c0 - h0).toDouble() / h0.toDouble() >= -0.04 else false
                    if (distS in -8.0..0.0 && notYet && c0 > o0 &&
                        cand.rate in 1.0..7.0 && disp5S <= 107.0 && nearHigh
                    ) {
                        val v20Prev = vols.copyOfRange(n - 21, n - 1).sum() / 20.0
                        var badDump = false
                        for (j in max(1, n - 21) until n - 1) {
                            val prevC = rows[j - 1].c
                            if (prevC > 0L &&
                                (rows[j].c - prevC).toDouble() / prevC.toDouble() <= -0.07 &&
                                rows[j].v.toDouble() >= 1.5 * v20Prev
                            ) {
                                badDump = true
                                break
                            }
                        }
                        var badWick = false
                        if (!badDump) {
                            for (j in max(1, n - 11) until n - 1) {
                                val rng = rows[j].h - rows[j].l
                                if (rng > 0L &&
                                    (rows[j].h - max(rows[j].o, rows[j].c)).toDouble() / rng.toDouble() >= 0.50 &&
                                    rows[j].v.toDouble() >= 1.5 * v20Prev
                                ) {
                                    badWick = true
                                    break
                                }
                            }
                        }
                        if (!badDump && !badWick) {
                            matched.add(
                                ScanHit(
                                    formula = "초강세 시그널",
                                    code = cand.code,
                                    name = cand.name,
                                    cp = c0,
                                    op = o0,
                                    hi = h0,
                                    lo = l0,
                                    prev = c1,
                                    rate = round2(cand.rate),
                                    tvEok = Math.round(val0 / 100_000_000.0)
                                ).apply {
                                    disp5 = disp5S
                                    prevTvEok = Math.round(val1 / 100_000_000.0)
                                    distToBreakout = round2(distS)
                                    triggerPrice = Math.round(trigS)
                                }
                            )
                        }
                    }
                }
            }
        }

        return matched
    }

    private fun buildConditionScan(
        ctx: Context,
        startedAt: Long,
        auto: Boolean,
        onProgress: ((JSONObject) -> Unit)?
    ): JSONObject {
        fun progress(done: Int, total: Int, phase: String) {
            val obj = JSONObject().apply {
                put("done", done)
                put("total", total)
                put("elapsed", round1((System.currentTimeMillis() - startedAt) / 1000.0))
                put("phase", phase)
            }
            try {
                onProgress?.invoke(obj)
            } catch (_: Exception) {
            }
        }

        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = kst }
        val cal = Calendar.getInstance(kst)
        val todayCompact = dayFmt.format(cal.time)
        val startCal = cal.clone() as Calendar
        startCal.add(Calendar.DAY_OF_YEAR, -520)
        val startCompact = dayFmt.format(startCal.time)

        progress(0, 0, "collect")

        // 0) 기준 거래일 = 삼성전자(005930) 마지막 일봉 날짜 (주말·휴일·장 마감 후에도 정상 스캔)
        val samRows = parseChartRows(fetchText(scanChartUrl("005930", startCompact, todayCompact), 8000))
        val lastTraded = samRows.lastOrNull()?.date?.takeIf { it.length == 8 } ?: todayCompact
        val lastTradedIso = "${lastTraded.substring(0, 4)}-${lastTraded.substring(4, 6)}-${lastTraded.substring(6, 8)}"
        val lastTradedLabel = "${lastTraded.substring(4, 6)}/${lastTraded.substring(6, 8)} 종가 기준"

        // 1) 후보 풀: check.sh와 동일 — KOSPI·KOSDAQ × page 1..11 × pageSize 50, rate >= 1.0%, 우·스팩·리츠·ETF 제외
        val pageUrls = ArrayList<String>()
        for (market in listOf("KOSPI", "KOSDAQ")) {
            for (page in 1..11) {
                pageUrls.add("https://m.stock.naver.com/api/stocks/marketValue/$market?page=$page&pageSize=50")
            }
        }
        val pageFutures = pageUrls.map { u ->
            scanExecutor.submit(Callable {
                try {
                    fetchJson(u, 8000)
                } catch (_: Exception) {
                    null
                }
            })
        }
        val cands = ArrayList<ScanCandidate>()
        val seenCodes = HashSet<String>()
        var okPages = 0
        for (f in pageFutures) {
            val data = try {
                f.get(30, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            } ?: continue
            okPages++
            val arr = data.optJSONArray("stocks") ?: continue
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val code = optStr(s, "itemCode")
                val name = optStr(s, "stockName")
                if (code.isEmpty() || code in seenCodes) continue
                if (name.endsWith("우") || name.endsWith("우B") ||
                    SCAN_EXCLUDE_KEYWORDS.any { it in name }
                ) continue
                val rate = parseDouble(s.opt("fluctuationsRatio"))
                val closeP = parseLong(s.opt("closePrice"))
                val mcap = parseLong(s.opt("marketValue"))
                if (rate >= 1.0) {
                    seenCodes.add(code)
                    cands.add(ScanCandidate(code, name, closeP, rate, mcap))
                }
            }
        }
        if (okPages == 0) throw IOException("후보 종목 목록을 불러오지 못했어")

        val total = cands.size
        progress(0, total, "scan")

        // 2) 후보 전 종목 일봉 병렬 스캔 (12스레드) + 16종목마다 진행률 전송
        val allowSignal = !auto || isRegularMarketWindow()
        val done = AtomicInteger(0)
        val futures = cands.map { c ->
            scanExecutor.submit(Callable {
                val hits = try {
                    scanOneStock(c, startCompact, todayCompact, lastTraded, allowSignal)
                } catch (_: Exception) {
                    emptyList<ScanHit>()
                }
                val d = done.incrementAndGet()
                if (d % 16 == 0 || d == total) progress(d, total, "scan")
                hits
            })
        }
        val allHits = ArrayList<ScanHit>()
        for (f in futures) {
            try {
                allHits.addAll(f.get(60, TimeUnit.SECONDS))
            } catch (_: Exception) {
            }
        }

        // 3) 돌파 이력 저장/조회 (SharedPreferences) — check.sh의 breakout_history와 동일한 의미
        val prefs = ctx.getSharedPreferences(SCAN_PREFS, Context.MODE_PRIVATE)
        val hist = try {
            JSONObject(prefs.getString("breakout_history", "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        var histDirty = false
        for (h in allHits) {
            if (h.formula == "세력_돌파" || h.formula == "초강세업글_돌파") {
                val ent = hist.optJSONObject(h.code) ?: JSONObject().apply {
                    put("name", h.name)
                    put("formulas", JSONArray())
                    put("last_date", lastTradedIso)
                }
                ent.put("name", h.name)
                val oldArr = ent.optJSONArray("formulas") ?: JSONArray()
                val list = ArrayList<String>()
                for (i in 0 until oldArr.length()) {
                    val f = oldArr.optString(i)
                    if (f.isNotEmpty()) list.add(f)
                }
                if (h.formula !in list) list.add(h.formula)
                ent.put("formulas", JSONArray(list))
                ent.put("last_date", lastTradedIso)
                hist.put(h.code, ent)
                histDirty = true
            }
        }
        if (histDirty) prefs.edit().putString("breakout_history", hist.toString()).apply()

        // 3-1) 초강세 시그널 이력 저장/조회 (SharedPreferences) — 이후 초강세업글_돌파 시 '🔥 시그널 출신' 표시
        val sigHist = try {
            JSONObject(prefs.getString("signal_history", "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        var sigHistDirty = false
        for (h in allHits) {
            if (h.formula == "초강세 시그널") {
                sigHist.put(h.code, JSONObject().apply {
                    put("name", h.name)
                    put("price", h.cp)
                    put("trigger_price", h.triggerPrice)
                    put("date", lastTradedIso)
                })
                sigHistDirty = true
            }
        }
        if (sigHistDirty) prefs.edit().putString("signal_history", sigHist.toString()).apply()

        // 4) 정배열_이격: 이력에 있으면 prevHit=true · 초강세업글_돌파: 시그널 이력에 있으면 prevSignal 연결
        for (h in allHits) {
            if (h.formula == "정배열_이격") {
                val ent = hist.optJSONObject(h.code)
                if (ent != null) {
                    val fs = ent.optJSONArray("formulas")
                    val list = ArrayList<String>()
                    if (fs != null) for (i in 0 until fs.length()) {
                        val f = fs.optString(i)
                        if (f.isNotEmpty()) list.add(f)
                    }
                    h.prevHit = true
                    h.prevBreakout = "${list.joinToString(", ")} (${ent.optString("last_date")})"
                }
            } else if (h.formula == "초강세업글_돌파") {
                val sEnt = sigHist.optJSONObject(h.code)
                if (sEnt != null) {
                    val pFmt = String.format(Locale.US, "%,d원", sEnt.optLong("price", 0L))
                    h.prevSignal = "${sEnt.optString("date")} ($pFmt)"
                }
            }
        }

        // 4-1) 오늘 처음 포착된 시각(firstSeen) — first_seen_{yyyy-MM-dd} 맵에 "formula:code" -> "HH:mm"
        //      이미 기록된 (formula:code)는 덮어쓰지 않고 그 시각을 그대로 유지한다.
        val seenDayKey = "first_seen_" + SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = kst }.format(Date())
        val firstSeenMap = try {
            JSONObject(prefs.getString(seenDayKey, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
        val nowHm = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(Date())
        var firstSeenDirty = false
        for (h in allHits) {
            val key = "${h.formula}:${h.code}"
            var seen = firstSeenMap.optString(key, "")
            if (seen.isEmpty()) {
                seen = nowHm
                firstSeenMap.put(key, seen)
                firstSeenDirty = true
            }
            h.firstSeen = seen
        }
        if (firstSeenDirty) {
            val ed = prefs.edit().putString(seenDayKey, firstSeenMap.toString())
            for (k in prefs.all.keys) {
                if (k.startsWith("first_seen_") && k != seenDayKey) ed.remove(k)
            }
            ed.apply()
        }

        // 4-2) v1.7 체크 신호등 — 겹침(상위 8테마)·최근 확정 외인+기관 순매수 조회 후 점수 계산
        val investorTargets = allHits.sortedByDescending { it.rate }.map { it.code }.distinct().take(40)
        val investorMap = fetchInvestorNet(investorTargets)
        for (h in allHits) {
            h.overlap = h.code in topThemeCodes
            val net = investorMap[h.code]
            if (net != null) {
                h.hasInvestor = true
                h.investorNet = net
            }
            computeSignal(h)
        }

        // 4-3) v1.7 위험 공시·뉴스 뱃지 — 포착 종목만(최대 20종목) 캐시 조회
        val riskTargets = allHits.sortedByDescending { it.rate }.map { it.code }.distinct().take(20)
        val riskMap = fetchRiskInfo(riskTargets)
        for (h in allHits) {
            val ri = riskMap[h.code] ?: continue
            h.riskHas = ri.hasRisk
            h.newsHas = ri.hasNews
            h.riskItems = ri.items
        }

        // 4-4) v1.7 일별 포착 기록 (SharedPreferences · 최근 30일)
        val recordsJson = updateDailyRecords(ctx, allHits)

        // 5) 결과 JSON — 섹션별 정렬(정배열_이격은 재포착 우선, 초강세업글_돌파는 시그널 출신 우선)
        val formulas = SCAN_FORMULAS
        val resultsJson = JSONObject()
        for (formula in formulas) {
            val list = allHits.filter { it.formula == formula }.sortedWith(
                compareByDescending<ScanHit> {
                    when (formula) {
                        "정배열_이격" -> it.prevHit
                        "초강세업글_돌파" -> it.prevSignal.isNotEmpty()
                        else -> false
                    }
                }
                    .thenByDescending { it.rate }
                    .thenByDescending { it.tvEok }
            )
            val arr = JSONArray()
            for (h in list) arr.put(h.toJson())
            resultsJson.put(formula, arr)
        }

        // 주도주 탭 뱃지용: 종목코드 → 포착 조건식 목록
        val hitMap = HashMap<String, ArrayList<String>>()
        for (h in allHits) {
            val l = hitMap.getOrPut(h.code) { ArrayList() }
            if (h.formula !in l) l.add(h.formula)
        }
        val hitMapJson = JSONObject()
        for ((code, l) in hitMap) hitMapJson.put(code, JSONArray(l))

        val elapsedSec = round1((System.currentTimeMillis() - startedAt) / 1000.0)
        val scannedAt = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(Date())
        val scannedAtSec = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = kst }.format(Date())

        return JSONObject().apply {
            put("lastTradedDate", lastTradedIso)
            put("lastTradedLabel", lastTradedLabel)
            put("candidateCount", total)
            put("elapsedSec", elapsedSec)
            put("scannedAt", scannedAt)
            put("scannedAtSec", scannedAtSec)
            put("results", resultsJson)
            put("hitMap", hitMapJson)
            put("records", recordsJson)
        }
    }
}
