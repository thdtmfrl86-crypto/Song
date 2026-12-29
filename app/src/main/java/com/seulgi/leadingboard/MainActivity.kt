package com.seulgi.leadingboard

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.WindowCompat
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    @Volatile
    private var pageLoaded = false
    private val loading = AtomicBoolean(false)
    private val scanning = AtomicBoolean(false)

    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        12, 12, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    // v1.3 조건검색 전용 워커 풀 (12스레드) — 스냅샷 풀과 분리해 서로 굶기지 않게
    private val scanExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        12, 12, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val kst: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

    @Volatile
    private var autoScanEnabled = true
    @Volatile
    private var soundEnabled = true
    @Volatile
    private var lastScanDoneMs = 0L
    private var initialAutoScanStarted = false
    private val mainHandler = Handler(Looper.getMainLooper())

    // 앱이 백그라운드(화면 꺼짐·다른 앱)일 땐 JS 타이머가 멈출 수 있어
    // 15초마다 자동검색 ON · 장중 여부 · 경과 시간을 확인해 필요하면 자동 스캔한다.
    private val autoScanLoop = object : Runnable {
        override fun run() {
            try {
                if (pageLoaded && autoScanEnabled && isAutoScanWindow()) {
                    startConditionScan(auto = true, force = false)
                }
            } catch (_: Exception) {
            } finally {
                mainHandler.postDelayed(this, AUTO_SCAN_TICK_MS)
            }
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun requestLive() {
            startSnapshot()
        }

        @JavascriptInterface
        fun runConditionScan(): Boolean = startConditionScan(auto = false, force = true)

        @JavascriptInterface
        fun runAutoConditionScan(): Boolean = startConditionScan(auto = true, force = false)

        @JavascriptInterface
        fun setAutoScan(on: Boolean) {
            autoScanEnabled = on
            getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).edit().putBoolean("scan_auto", on).apply()
        }

        @JavascriptInterface
        fun setScanInterval(minutes: Int) {
            val m = if (minutes == 1 || minutes == 3 || minutes == 5) minutes else 5
            getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).edit().putInt("scan_interval_min", m).apply()
        }

        @JavascriptInterface
        fun setSoundEnabled(enabled: Boolean) {
            soundEnabled = enabled
            getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).edit().putBoolean("sound_enabled", enabled).apply()
        }

        // 반환값: "sent"(발송) · "permission"(권한 요청함) · "disabled"(알림 꺼짐)
        @JavascriptInterface
        fun testNotification(): String = sendTestNotification()

        // 종목코드를 클립보드에 복사한 뒤 한국투자증권 앱(신MTS → 구 스마트 → 플레이스토어)을 연다.
        @JavascriptInterface
        fun openKoreaInvest(code: String, name: String) {
            runOnUiThread { launchKoreaInvest(code, name) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scanPrefs = getSharedPreferences(SCAN_PREFS, MODE_PRIVATE)
        autoScanEnabled = scanPrefs.getBoolean("scan_auto", true)
        soundEnabled = scanPrefs.getBoolean("sound_enabled", true)
        lastScanDoneMs = scanPrefs.getLong("last_scan_done_at", 0L)
        createNotificationChannel()
        requestNotificationPermissionIfNeeded()

        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = if (night) Color.parseColor("#0F172A") else Color.parseColor("#F3F5F8")

        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !night
        controller.isAppearanceLightNavigationBars = !night

        val root = FrameLayout(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(bgColor)
        }
        webView = WebView(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(bgColor)
        }
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            loadsImagesAutomatically = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(false)
            builtInZoomControls = false
        }
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                if (!initialAutoScanStarted) {
                    initialAutoScanStarted = true
                    // 앱을 열면 자동으로 1회 조건검색 스캔 (장외에도 화면을 채우도록 force)
                    mainHandler.postDelayed({
                        if (!isDestroyed) startConditionScan(auto = true, force = true)
                    }, 400L)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (_: Exception) {
                    }
                    return true
                }
                return false
            }
        }
        webView.loadUrl("file:///android_asset/index.html")
        mainHandler.postDelayed(autoScanLoop, AUTO_SCAN_TICK_MS)
    }

    override fun onResume() {
        super.onResume()
        if (pageLoaded && ::webView.isInitialized) {
            startSnapshot()
            // 자동검색 ON + 장중 + 완료 후 설정 주기(1/3/5분) 이상 지났을 때만 재스캔
            startConditionScan(auto = true, force = false)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        scanExecutor.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Background snapshot: same logic as mini-apps/leading-board/app.py
    // ---------------------------------------------------------------------

    private fun startSnapshot() {
        if (!loading.compareAndSet(false, true)) return
        executor.execute {
            val json = try {
                buildSnapshot().toString()
            } catch (e: Exception) {
                JSONObject().apply {
                    put("error", e.message ?: e.javaClass.simpleName)
                    put("themes", JSONArray())
                }.toString()
            } finally {
                loading.set(false)
            }
            val quoted = JSONObject.quote(json)
            runOnUiThread {
                if (!isDestroyed && ::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "window.onNativeData && window.onNativeData($quoted);",
                        null
                    )
                }
            }
        }
    }

    private data class Stock(
        val code: String,
        val name: String,
        var cp: Long,
        var rate: Double,
        var tvEok: Long,
        var op: Long = 0,
        var hi: Long = 0,
        var lo: Long = 0,
        var prev: Long = 0,
        var session: String = "KRX"
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("code", code)
            put("name", name)
            put("cp", cp)
            put("rate", rate)
            put("tv_eok", tvEok)
            put("op", op)
            put("hi", hi)
            put("lo", lo)
            put("prev", prev)
            put("session", session)
        }
    }

    private class ThemeDetail(
        val no: String,
        val name: String,
        val changeRate: Double,
        val riseCount: Int,
        val fallCount: Int,
        val totalCount: Int,
        val desc: String,
        val validStocks: List<Stock>
    ) {
        var top4: List<Stock> = emptyList()
        var totalTv: Long = 0
        var maxTv: Long = 0
        var score: Double = 0.0
    }

    private class PickedTheme(
        val no: String,
        val name: String,
        val desc: String,
        val riseCount: Int,
        val fallCount: Int,
        val totalCount: Int,
        val themeRate: Double,
        val stocks: List<Stock>,
        val isIndividual: Boolean = false
    ) {
        var avgRate: Double = themeRate
        var totalTv: Long = 0
    }

    private fun isExcludedIndividual(name: String, endType: String): Boolean {
        // ETF/ETN 등 파생상품·리츠류는 종목 유형부터 제외 (stockEndType == "stock"만 통과)
        if (endType.isNotEmpty() && endType != "stock") return true
        val upper = name.uppercase(Locale.ROOT)
        if (EXCLUDE_INDIVIDUAL_KEYWORDS.any { it in upper }) return true
        // 우선주: 이름이 "우", "우B" 등으로 끝나는 종목
        if (Regex("우[A-Z]?$").containsMatchIn(upper)) return true
        return false
    }

    // 오늘의 개별이슈: 코스피·코스닥 상승률 상위 25종목에서 테마 밖 단독 급등 종목 4개 선정
    private fun fetchIndividualStocks(usedCodes: Set<String>): List<Stock> {
        val fKospi = executor.submit(Callable {
            try {
                fetchJson("https://m.stock.naver.com/api/stocks/up/KOSPI?page=1&pageSize=25", 6000)
            } catch (_: Exception) {
                null
            }
        })
        val fKosdaq = executor.submit(Callable {
            try {
                fetchJson("https://m.stock.naver.com/api/stocks/up/KOSDAQ?page=1&pageSize=25", 6000)
            } catch (_: Exception) {
                null
            }
        })

        val cands = ArrayList<Stock>()
        val seenCand = HashSet<String>()
        for (f in listOf(fKospi, fKosdaq)) {
            val json = try {
                f.get(10, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            }
            val arr = json?.optJSONArray("stocks") ?: continue
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val stopCode = optStr(s.optJSONObject("tradeStopType"), "code", "1")
                if (stopCode != "1" && stopCode.isNotEmpty()) continue
                val code = optStr(s, "itemCode")
                if (code.isEmpty() || code in usedCodes || !seenCand.add(code)) continue
                val name = optStr(s, "stockName").trim()
                if (isExcludedIndividual(name, optStr(s, "stockEndType"))) continue
                val cp = parseLong(s.opt("closePrice"))
                if (cp < 1000) continue
                val tvEok = parseTvEok(s.opt("accumulatedTradingValue"))
                val rate = parseDouble(s.opt("fluctuationsRatio"))
                cands.add(
                    Stock(
                        code = code,
                        name = name,
                        cp = cp,
                        rate = rate,
                        tvEok = tvEok
                    )
                )
            }
        }

        fun rank(minTv: Long): List<Stock> =
            cands.filter { it.tvEok >= minTv }
                .sortedWith(
                    compareByDescending<Stock> { it.rate * 0.55 + min(it.tvEok, 4000L) / 140.0 }
                        .thenByDescending { it.tvEok }
                )
                .take(4)

        var top = rank(50)
        if (top.size < 4) top = rank(10)
        return top
    }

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

    private fun parseTvEok(val0: Any?): Long {
        if (val0 == null || val0 == JSONObject.NULL) return 0L
        if (val0 is Number) {
            val num = val0.toDouble()
            return Math.round(if (num > 100) num / 100.0 else num)
        }
        val s = val0.toString().replace(",", "").replace("원", "").trim()
        val mJo = Regex("([0-9.]+)\\s*조").find(s)
        val mEok = Regex("([0-9.]+)\\s*억").find(s)
        val jo = mJo?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
        val eok = mEok?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
        if (mJo != null || mEok != null) return Math.round(jo * 10000 + eok)
        val num = s.toDoubleOrNull() ?: return 0L
        return Math.round(if (num > 100) num / 100.0 else num)
    }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    private fun isExcludedTheme(name: String): Boolean = EXCLUDE_THEME_KEYWORDS.any { it in name }

    private fun cleanThemeName(name: String): String =
        name.replace(Regex("\\([^)]*\\)"), "").trim().ifEmpty { name }

    private fun fetchIndexBasic(symbol: String): JSONObject = try {
        val b = fetchJson("https://m.stock.naver.com/api/index/$symbol/basic", 4000)
        JSONObject().apply {
            put("price", optStr(b, "closePrice", "-"))
            put("rate", parseDouble(b.opt("fluctuationsRatio")))
            put("status", optStr(b, "marketStatus"))
        }
    } catch (_: Exception) {
        JSONObject().apply {
            put("price", "-")
            put("rate", 0.0)
            put("status", "")
        }
    }

    private fun fetchThemeDetail(group: JSONObject): ThemeDetail? {
        val no = optStr(group, "no")
        if (no.isEmpty()) return null
        return try {
            val d = fetchJson("https://m.stock.naver.com/api/stocks/theme/$no?page=1&pageSize=12", 5000)
            val stocksArr = d.optJSONArray("stocks") ?: JSONArray()
            var desc = optStr(d, "themeDescription").trim()
            if (desc.length > 46) desc = desc.substring(0, 45).trimEnd() + "…"

            val valid = ArrayList<Stock>()
            for (i in 0 until stocksArr.length()) {
                val s = stocksArr.optJSONObject(i) ?: continue
                val stopCode = optStr(s.optJSONObject("tradeStopType"), "code", "1")
                if (stopCode != "1" && stopCode.isNotEmpty()) continue
                val code = optStr(s, "itemCode")
                if (code.isEmpty()) continue
                val tvEok = parseTvEok(s.opt("accumulatedTradingValue"))
                val rate = parseDouble(s.opt("fluctuationsRatio"))
                valid.add(
                    Stock(
                        code = code,
                        name = optStr(s, "stockName").trim(),
                        cp = parseLong(s.opt("closePrice")),
                        rate = rate,
                        tvEok = tvEok
                    )
                )
            }
            if (valid.isEmpty()) return null

            ThemeDetail(
                no = no,
                name = optStr(group, "name").trim(),
                changeRate = parseDouble(group.opt("changeRate")),
                riseCount = parseLong(group.opt("riseCount")).toInt(),
                fallCount = parseLong(group.opt("fallCount")).toInt(),
                totalCount = parseLong(group.opt("totalCount")).toInt(),
                desc = desc,
                validStocks = valid
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun buildSnapshot(): JSONObject {
        // 1. Indices + top 50 rising themes in parallel
        val fKospi = executor.submit(Callable { fetchIndexBasic("KOSPI") })
        val fKosdaq = executor.submit(Callable { fetchIndexBasic("KOSDAQ") })
        val fThemes = executor.submit(
            Callable {
                fetchJson("https://m.stock.naver.com/api/stocks/theme?page=1&pageSize=50", 6000)
            }
        )

        val kospi = fKospi.get(10, TimeUnit.SECONDS)
        val kosdaq = fKosdaq.get(10, TimeUnit.SECONDS)
        val themesRaw = fThemes.get(10, TimeUnit.SECONDS)

        val groups = ArrayList<JSONObject>()
        val groupsArr = themesRaw.optJSONArray("groups") ?: JSONArray()
        for (i in 0 until groupsArr.length()) {
            val g = groupsArr.optJSONObject(i) ?: continue
            if (isExcludedTheme(optStr(g, "name"))) continue
            groups.add(g)
            if (groups.size >= 36) break
        }

        // 2. Fetch details of top 36 candidate themes in parallel
        val detailFutures = groups.map { g ->
            executor.submit(Callable { fetchThemeDetail(g) })
        }
        val details = ArrayList<ThemeDetail>()
        for (f in detailFutures) {
            try {
                val res = f.get(12, TimeUnit.SECONDS)
                if (res != null) details.add(res)
            } catch (_: Exception) {
            }
        }

        // Pre-score themes: favor real liquid leaders + strong change rate
        for (th in details) {
            val valid = th.validStocks
            var strong = valid.filter { it.tvEok >= 30 && it.rate > 0 }
            if (strong.size < 2) strong = valid.filter { it.tvEok >= 10 }
            if (strong.size < 2) strong = valid
            val sorted = strong.sortedWith(
                compareByDescending<Stock> { if (it.rate >= 5.0) 1 else 0 }
                    .thenByDescending { it.rate * 0.6 + min(it.tvEok, 3000L) / 150.0 }
            )
            val top4 = sorted.take(4)
            th.top4 = top4
            th.totalTv = top4.sumOf { it.tvEok }
            th.maxTv = top4.maxOfOrNull { it.tvEok } ?: 0L
            th.score = th.changeRate * 1.4 +
                min(th.maxTv, 3500L) / 350.0 +
                min(th.totalTv, 8000L) / 1600.0
        }
        details.sortByDescending { it.score }

        // 3. Pick 8 DISTINCT strong themes with real liquid leaders
        val picked = ArrayList<PickedTheme>()
        val usedCodes = HashSet<String>()
        val usedKeywords = HashSet<String>()

        for (th in details) {
            if (picked.size >= 8) break
            val baseName = cleanThemeName(th.name)
            val top4 = th.top4
            if (top4.size < 2) continue
            if (th.maxTv < 300 || th.totalTv < 600) continue
            val topCodes = top4.map { it.code }.toSet()
            if (topCodes.intersect(usedCodes).size >= 2) continue
            val shortKey = baseName.take(3)
            if (shortKey in usedKeywords) continue

            val desc = th.desc.ifEmpty {
                "상승 ${th.riseCount} / 하락 ${th.fallCount} (총 ${th.totalCount}종목)"
            }
            picked.add(
                PickedTheme(
                    no = th.no,
                    name = th.name,
                    desc = desc,
                    riseCount = th.riseCount,
                    fallCount = th.fallCount,
                    totalCount = th.totalCount,
                    themeRate = th.changeRate,
                    stocks = top4
                )
            )
            usedCodes.addAll(topCodes)
            usedKeywords.add(shortKey)
        }

        // Fallback if strict filter returned fewer than 8
        if (picked.size < 8) {
            val existingNos = picked.map { it.no }.toSet()
            for (th in details) {
                if (picked.size >= 8) break
                if (th.no in existingNos) continue
                val top4 = th.top4
                if (top4.isEmpty()) continue
                val topCodes = top4.map { it.code }.toSet()
                if (topCodes.intersect(usedCodes).size >= 3) continue
                val desc = th.desc.ifEmpty {
                    "상승 ${th.riseCount} / 하락 ${th.fallCount}"
                }
                picked.add(
                    PickedTheme(
                        no = th.no,
                        name = th.name,
                        desc = desc,
                        riseCount = th.riseCount,
                        fallCount = th.fallCount,
                        totalCount = th.totalCount,
                        themeRate = th.changeRate,
                        stocks = top4
                    )
                )
                usedCodes.addAll(topCodes)
            }
        }

        // 3-1. 개별이슈: 테마 밖 단독 급등 종목 (테마 8개 종목은 usedCodes로 중복 제외)
        val individualStocks = try {
            fetchIndividualStocks(usedCodes)
        } catch (_: Exception) {
            emptyList()
        }
        if (individualStocks.isNotEmpty()) {
            val indAvg = round2(individualStocks.sumOf { it.rate } / individualStocks.size)
            val ind = PickedTheme(
                no = "0",
                name = "개별이슈",
                desc = "테마 밖 단독 급등 · 거래대금 상위 종목",
                riseCount = individualStocks.count { it.rate > 0 },
                fallCount = individualStocks.count { it.rate < 0 },
                totalCount = individualStocks.size,
                themeRate = indAvg,
                stocks = individualStocks,
                isIndividual = true
            )
            // index 2(3번째 자리)에 삽입, 테마가 2개 미만이면 맨 뒤에 추가
            val insertIdx = if (picked.size >= 2) 2 else picked.size
            picked.add(insertIdx, ind)
        }

        // 4. Batch fetch real OHLC + trading value + after-market session for all picked stocks
        val allCodes = ArrayList<String>()
        val seen = HashSet<String>()
        for (p in picked) {
            for (s in p.stocks) {
                if (seen.add(s.code)) allCodes.add(s.code)
            }
        }

        val rtMap = HashMap<String, JSONObject>()
        if (allCodes.isNotEmpty()) {
            try {
                val joined = allCodes.joinToString(",")
                val rtData = fetchJson(
                    "https://polling.finance.naver.com/api/realtime/domestic/stock/$joined",
                    6000
                )
                val datas = rtData.optJSONArray("datas") ?: JSONArray()
                for (i in 0 until datas.length()) {
                    val item = datas.optJSONObject(i) ?: continue
                    val code = optStr(item, "itemCode")
                    if (code.isNotEmpty()) rtMap[code] = item
                }
            } catch (_: Exception) {
            }
        }

        for (p in picked) {
            val rates = ArrayList<Double>()
            for (s in p.stocks) {
                val rt = rtMap[s.code]
                if (rt != null) {
                    var cp = parseLong(rt.opt("closePrice"), s.cp)
                    val op = parseLong(rt.opt("openPrice"), cp)
                    var hi = parseLong(rt.opt("highPrice"), cp)
                    var lo = parseLong(rt.opt("lowPrice"), cp)
                    var rate = parseDouble(rt.opt("fluctuationsRatio"), s.rate)
                    val diff = parseLong(rt.opt("compareToPreviousClosePrice"), 0)
                    val prev = if (cp - diff > 0) cp - diff else cp
                    val tvParsed = parseTvEok(rt.opt("accumulatedTradingValue"))
                    val tvEok = if (tvParsed != 0L) tvParsed else s.tvEok

                    var session = "KRX"
                    val ov = rt.optJSONObject("overMarketPriceInfo")
                    if (ov != null) {
                        val ovPrice = ov.opt("overPrice")
                        val hasOverPrice = !(ovPrice == null || ovPrice == JSONObject.NULL ||
                            (ovPrice is Number && ovPrice.toDouble() == 0.0) ||
                            (ovPrice is String && ovPrice.isEmpty()))
                        val tsType = optStr(ov, "tradingSessionType")
                        if (hasOverPrice && (tsType == "AFTER_MARKET" || tsType == "PRE_MARKET")) {
                            val ovCp = parseLong(ovPrice, cp)
                            if (ovCp > 0) {
                                cp = ovCp
                                rate = parseDouble(ov.opt("fluctuationsRatio"), rate)
                                hi = max(hi, cp)
                                lo = if (lo > 0) min(lo, cp) else cp
                                session = "NXT"
                            }
                        }
                    }

                    s.cp = cp
                    s.op = op
                    s.hi = hi
                    s.lo = lo
                    s.prev = prev
                    s.rate = round2(rate)
                    s.tvEok = tvEok
                    s.session = session
                } else {
                    s.op = s.cp
                    s.hi = s.cp
                    s.lo = s.cp
                    s.prev = s.cp
                    s.session = "KRX"
                }
                rates.add(s.rate)
            }
            p.avgRate = if (rates.isNotEmpty()) {
                round2(rates.sum() / rates.size)
            } else {
                round2(p.themeRate)
            }
            // v1.6: 테마 카드 표시·정렬 기준 — 테마 종목 4개의 거래대금 합계(억)
            p.totalTv = p.stocks.sumOf { it.tvEok }
        }

        // v1.6: 테마 8개는 거래대금 합계(totalTv) 내림차순으로 최종 배치. 개별이슈는 기존대로 3번째 자리.
        val individualTheme = picked.firstOrNull { it.isIndividual }
        val orderedPicked = ArrayList<PickedTheme>(
            picked.filter { !it.isIndividual }.sortedByDescending { it.totalTv }
        )
        if (individualTheme != null) {
            val insertIdx = if (orderedPicked.size >= 2) 2 else orderedPicked.size
            orderedPicked.add(insertIdx, individualTheme)
        }

        val cal = Calendar.getInstance(kst)
        val dateStr = SimpleDateFormat("MM.dd", Locale.US).apply { timeZone = kst }.format(cal.time)
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(cal.time)
        val weekdays = "월화수목금토일"
        val wdIdx = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7

        val themesJson = JSONArray()
        for (p in orderedPicked) {
            val arr = JSONArray()
            for (s in p.stocks) arr.put(s.toJson())
            themesJson.put(
                JSONObject().apply {
                    put("no", if (p.isIndividual) 0 else p.no)
                    put("name", p.name)
                    put("desc", p.desc)
                    put("riseCount", p.riseCount)
                    put("fallCount", p.fallCount)
                    put("totalCount", p.totalCount)
                    put("themeRate", p.themeRate)
                    put("avgRate", p.avgRate)
                    put("totalTv", p.totalTv)
                    put("isIndividual", p.isIndividual)
                    put("stocks", arr)
                }
            )
        }

        return JSONObject().apply {
            put("date", dateStr)
            put("weekday", weekdays[wdIdx].toString())
            put("time", timeStr)
            put("kospi", kospi)
            put("kosdaq", kosdaq)
            put("themes", themesJson)
        }
    }

    // =====================================================================
    // v1.3 조건검색 스캔 — scheduled-actions/🔎-장중-통합-조건검색기-5분-체크/check.sh
    // 의 후보 풀·3개 조건식(세력_돌파 · 정배열_이격 · 초강세업글_돌파)을 그대로 이식.
    // 기준일은 오늘이 아니라 '가장 최근 거래일'(삼성전자 005930 마지막 일봉)을 쓴다.
    // =====================================================================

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
        var firstSeen: String = ""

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
            put("firstSeen", firstSeen)
        }
    }

    private fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0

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

    private fun postScanProgress(done: Int, total: Int, startedAt: Long, phase: String) {
        val elapsed = round1((System.currentTimeMillis() - startedAt) / 1000.0)
        val obj = JSONObject().apply {
            put("done", done)
            put("total", total)
            put("elapsed", elapsed)
            put("phase", phase)
        }
        val quoted = JSONObject.quote(obj.toString())
        runOnUiThread {
            if (!isDestroyed && ::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.onScanProgress && window.onScanProgress($quoted);",
                    null
                )
            }
        }
    }

    // Android 8+는 한 번 만든 채널의 소리를 코드로 바꿀 수 없다 → 소리 ON/OFF 채널 2개를 분리해 둔다.
    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val channel = NotificationChannel(
                CHANNEL_ID,
                "조건검색 포착 알림",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "자동검색에서 새 종목이 포착되면 소리·진동으로 알려 줘"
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

    private fun activeChannelId(): String = if (soundEnabled) CHANNEL_ID else CHANNEL_ID_SILENT

    // ----- v1.6 한국투자증권 앱 바로 열기 -----
    private fun launchKoreaInvest(code: String, name: String) {
        val c = code.trim()
        if (c.isNotEmpty()) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("종목코드", c))
                Toast.makeText(this, "종목코드 $c 복사됨", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
        // 실제 구글플레이 한국투자증권 패키지 순서대로 시도: 신MTS(한투) → eFriend Smart → 레거시
        for (pkg in KOREA_INVEST_PACKAGES) {
            val launch = packageManager.getLaunchIntentForPackage(pkg) ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(launch)
                return
            } catch (_: Exception) {
            }
        }
        // 없으면 플레이스토어 설치 페이지로 안내
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=com.truefriend.neosmartarenewal")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            )
            Toast.makeText(this, "한국투자증권 앱 설치 후 다시 눌러 주세요", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "한국투자증권 앱이 설치돼 있지 않아", Toast.LENGTH_LONG).show()
        }
    }

    // "테스트" 버튼: 현재 소리 설정(ON/OFF)에 맞는 채널로 즉시 테스트 알림을 보낸다.
    // JavaBridge 스레드에서 호출되므로 권한 요청·토스트·알림 발송은 UI 스레드로 넘긴다.
    private fun sendTestNotification(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runOnUiThread {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
                Toast.makeText(this, "알림 권한을 허용한 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show()
            }
            return "permission"
        }
        val nm = NotificationManagerCompat.from(this)
        if (!nm.areNotificationsEnabled()) {
            runOnUiThread {
                Toast.makeText(this, "알림이 꺼져 있어 — 설정에서 알림을 허용한 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show()
            }
            return "disabled"
        }
        runOnUiThread {
            val body = "세력_돌파: 테스트 종목 (+7.5%) — 소리/진동 정상!"
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, activeChannelId())
                .setSmallIcon(R.drawable.ic_stat_scan)
                .setContentTitle("조건검색 알림 테스트")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            try {
                nm.notify(TEST_NOTIF_ID, notif)
            } catch (_: SecurityException) {
            }
        }
        return "sent"
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    // 자동 스캔은 평일 09:00~20:00 KST에만 (수동 ↻ 스캔은 언제나 실행)
    private fun isAutoScanWindow(): Boolean {
        val cal = Calendar.getInstance(kst)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return hour in 9..19
    }

    // 1분 / 3분 / 5분 (기본 5분) — 5초 같은 짧은 주기로 544종목 일봉 전수 스캔을 돌리지 않는다
    private fun scanIntervalMinutes(): Int {
        val m = getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).getInt("scan_interval_min", 5)
        return if (m == 1 || m == 3 || m == 5) m else 5
    }

    private fun startConditionScan(auto: Boolean, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (auto && !force) {
            if (!autoScanEnabled) return false
            if (!isAutoScanWindow()) return false
            // 다음 주기는 '직전 스캔 완료 시점' 기준 — 완료 후 설정 주기가 지나야 시작해 중복·중첩을 막는다
            val intervalMs = scanIntervalMinutes() * 60_000L
            if (lastScanDoneMs > 0 && now - lastScanDoneMs < intervalMs - 5_000L) return false
        }
        if (!scanning.compareAndSet(false, true)) return false
        executor.execute {
            val startedAt = System.currentTimeMillis()
            val payload = try {
                buildConditionScan(startedAt)
            } catch (e: Exception) {
                JSONObject().apply {
                    put("error", e.message ?: e.javaClass.simpleName)
                    put("results", JSONObject())
                }
            }
            try {
                handleScanAlerts(payload, auto)
            } catch (_: Exception) {
            }
            lastScanDoneMs = System.currentTimeMillis()
            getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).edit().putLong("last_scan_done_at", lastScanDoneMs).apply()
            scanning.set(false)
            val quoted = JSONObject.quote(payload.toString())
            runOnUiThread {
                if (!isDestroyed && ::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "window.onScanData && window.onScanData($quoted);",
                        null
                    )
                }
            }
        }
        return true
    }

    // 오늘 처음 포착된 (formula:code)는 alerted_today_{yyyy-MM-dd} 셋에 기록해
    // 5분/1분마다 같은 종목이 다시 울리지 않게 한다. 새 포착은 auto 스캔(장중)에서만 알림 발송.
    private fun handleScanAlerts(scanJson: JSONObject, auto: Boolean) {
        if (scanJson.has("error")) return
        val results = scanJson.optJSONObject("results") ?: return
        val prefs = getSharedPreferences(SCAN_PREFS, MODE_PRIVATE)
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
            sendScanNotification(newHits)
        }
    }

    private fun sendScanNotification(hits: List<JSONObject>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = NotificationManagerCompat.from(this)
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

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, activeChannelId())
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

    private fun scanOneStock(
        cand: ScanCandidate,
        startCompact: String,
        endCompact: String,
        lastTraded: String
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
                )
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
            }
        }

        return matched
    }

    private fun buildConditionScan(startedAt: Long): JSONObject {
        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = kst }
        val cal = Calendar.getInstance(kst)
        val todayCompact = dayFmt.format(cal.time)
        val startCal = cal.clone() as Calendar
        startCal.add(Calendar.DAY_OF_YEAR, -520)
        val startCompact = dayFmt.format(startCal.time)

        postScanProgress(0, 0, startedAt, "collect")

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
        postScanProgress(0, total, startedAt, "scan")

        // 2) 후보 전 종목 일봉 병렬 스캔 (12스레드) + 16종목마다 진행률 전송
        val done = AtomicInteger(0)
        val futures = cands.map { c ->
            scanExecutor.submit(Callable {
                val hits = try {
                    scanOneStock(c, startCompact, todayCompact, lastTraded)
                } catch (_: Exception) {
                    emptyList<ScanHit>()
                }
                val d = done.incrementAndGet()
                if (d % 16 == 0 || d == total) postScanProgress(d, total, startedAt, "scan")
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
        val prefs = getSharedPreferences("scan_prefs", MODE_PRIVATE)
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

        // 4) 정배열_이격: 이력에 있으면 prevHit=true (앱에서는 전체를 보여 주고 '재포착' 뱃지로 강조)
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

        // 5) 결과 JSON — 섹션별 정렬(정배열_이격은 재포착 우선, 그다음 등락률·거래대금 순)
        val formulas = listOf("세력_돌파", "초강세업글_돌파", "정배열_이격")
        val resultsJson = JSONObject()
        for (formula in formulas) {
            val list = allHits.filter { it.formula == formula }.sortedWith(
                compareByDescending<ScanHit> { if (formula == "정배열_이격") it.prevHit else false }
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
        }
    }

    companion object {
        private const val SCAN_PREFS = "scan_prefs"
        private const val CHANNEL_ID = "condition_alerts"
        private const val CHANNEL_ID_SILENT = "condition_alerts_silent"
        private const val NOTIF_ID = 1401
        private const val REQ_POST_NOTIFICATIONS = 1402
        private const val TEST_NOTIF_ID = 1403
        private val KOREA_INVEST_PACKAGES = listOf(
            "com.truefriend.neosmartarenewal",
            "com.truefriend.smartnewa",
            "com.truefriend.neosmartareana",
            "com.truefriend.smart"
        )
        private const val AUTO_SCAN_TICK_MS = 15_000L
        private val SCAN_FORMULAS = listOf("세력_돌파", "초강세업글_돌파", "정배열_이격")
        private val SCAN_EXCLUDE_KEYWORDS = listOf(
            "스팩", "리츠", "KODEX", "TIGER", "ACE", "SOL", "RISE", "PLUS", "HANARO", "ETF", "ETN"
        )
        private val EXCLUDE_INDIVIDUAL_KEYWORDS = listOf(
            "ETF", "ETN", "KODEX", "TIGER", "RISE", "ACE", "SOL", "PLUS",
            "KBSTAR", "ARIRANG", "HANARO", "KIWOOM", "스팩", "레버리지", "인버스", "선물", "TR"
        )
        private val EXCLUDE_THEME_KEYWORDS = listOf(
            "신규상장", "상반기", "하반기", "스팩", "지주사", "우선주",
            "모더나", "화이자", "아스트라제네카", "얀센", "노바백스", "마리화나",
            "일자리", "출산", "결혼", "대선", "정치", "총선", "방역", "마스크"
        )
    }
}
