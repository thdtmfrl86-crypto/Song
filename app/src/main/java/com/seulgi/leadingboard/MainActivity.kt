package com.seulgi.leadingboard

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    @Volatile
    private var pageLoaded = false
    private val loading = AtomicBoolean(false)

    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        12, 12, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val kst: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

    private inner class Bridge {
        @JavascriptInterface
        fun requestLive() {
            startSnapshot()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
    }

    override fun onResume() {
        super.onResume()
        if (pageLoaded && ::webView.isInitialized) {
            startSnapshot()
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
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
        }

        val cal = Calendar.getInstance(kst)
        val dateStr = SimpleDateFormat("MM.dd", Locale.US).apply { timeZone = kst }.format(cal.time)
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kst }.format(cal.time)
        val weekdays = "월화수목금토일"
        val wdIdx = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7

        val themesJson = JSONArray()
        for (p in picked) {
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

    companion object {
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
