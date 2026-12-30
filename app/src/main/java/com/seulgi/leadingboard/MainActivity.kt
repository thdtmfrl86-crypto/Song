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
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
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
import java.net.URLEncoder
import java.security.KeyStore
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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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

    // ----- v1.7 상태 -----
    @Volatile
    private var lastScanDurMs = 0L
    @Volatile
    private var lastTopThemeCodes: Set<String> = emptySet()
    private val riskCache = ConcurrentHashMap<String, RiskInfo>()
    private val investorCache = ConcurrentHashMap<String, Pair<Long, Long?>>()

    // ----- v1.7.1 종목 상세 뉴스(최대 8건) · 공시(최대 5건) 실시간 조회 캐시 -----
    private val stockInfoCache = ConcurrentHashMap<String, StockInfo>()
    private val stockInfoInFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ----- v1.8 자체 캔들 차트(매매 존) 데이터 캐시 — 일·주봉 5분 / 분봉 30초 -----
    private class CandleCache(val ts: Long, val json: JSONObject)
    private val candleCache = ConcurrentHashMap<String, CandleCache>()
    private val candleInFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ----- v1.9 뉴스·일정(증시 캘린더) 캐시 -----
    @Volatile
    private var marketCalendarCache: Pair<Long, JSONObject>? = null

    // ----- v2.0 한국투자증권 OpenAPI(KIS Developers) 실전 잔고 조회 전용 상태 -----
    // 100% 조회 전용(Read-Only) — 주문 API·메서드는 구현하지 않는다.
    // 자격증명·토큰은 Android Keystore AES-256-GCM 암호문으로만 비공개 SharedPreferences(kis_prefs)에 저장한다.
    private val kisSyncInFlight = AtomicBoolean(false)

    private var testPlayer: MediaPlayer? = null
    private var fallbackRingtone: Ringtone? = null

    // v2.0.7 뒤로 가기: WebView가 오버레이/탭을 먼저 처리하고, '주도주' 루트에서만 2초 내 두 번 누르면 종료
    private var lastBackPressMs = 0L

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
        fun setScanInterval(seconds: Int) {
            val s = if (seconds in SCAN_INTERVAL_SECS) seconds else 60
            getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).edit().putInt("scan_interval_sec", s).apply()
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

        // v1.7.1 종목 상세: 뉴스 최대 8건 · 공시 최대 5건을 비동기 조회해 window.onStockInfo(json)로 돌려준다.
        // 캐시(60초)가 있으면 즉시 반환. JS에서 팝업을 열 때마다 호출된다.
        @JavascriptInterface
        fun fetchStockInfo(code: String) {
            val c = code.trim()
            if (c.isEmpty() || !c.matches(Regex("^[0-9A-Za-z]{6}$"))) {
                postStockInfo(JSONObject().apply {
                    put("code", c)
                    put("error", "invalid code")
                    put("news", JSONArray())
                    put("disclosures", JSONArray())
                })
                return
            }
            val cached = stockInfoCache[c]
            if (cached != null && cached.error.isEmpty() && System.currentTimeMillis() - cached.ts < STOCK_INFO_CACHE_MS) {
                postStockInfo(buildStockInfoJson(c, cached))
                return
            }
            // 같은 종목을 연달아 눌러도 중복 요청은 1번만 (진행 중인 요청 결과가 콜백으로 간다)
            if (!stockInfoInFlight.add(c)) return
            executor.execute {
                try {
                    val info = loadStockInfo(c)
                    if (info.error.isEmpty()) stockInfoCache[c] = info
                    postStockInfo(buildStockInfoJson(c, info))
                } catch (e: Exception) {
                    postStockInfo(JSONObject().apply {
                        put("code", c)
                        put("error", e.message ?: e.javaClass.simpleName)
                        put("news", JSONArray())
                        put("disclosures", JSONArray())
                    })
                } finally {
                    stockInfoInFlight.remove(c)
                }
            }
        }

        // v1.8 자체 캔들 차트 + '매매 존' 원시 캔들 데이터 브리지.
        // tf: "day"(일봉) | "week"(주봉) | "min"(분봉). 캐시(일·주 5분 / 분 30초) 히트 시 즉시,
        // 아니면 백그라운드 스레드에서 네이버 공개 차트 API 를 조회해 window.onCandles(json) 로 돌려준다.
        @JavascriptInterface
        fun fetchCandles(code: String, tf: String) {
            fetchCandlesInternal(code, tf, false)
        }

        // v2.0.6 차트 '↻' 새로고침 · '실시간' 5초 갱신: 캐시 TTL 을 건너뛰고 네이버에서 다시 받아 window.onCandles 로 돌려준다.
        @JavascriptInterface
        fun fetchCandlesFresh(code: String, tf: String) {
            fetchCandlesInternal(code, tf, true)
        }

        private fun fetchCandlesInternal(code: String, tf: String, force: Boolean) {
            val c = code.trim()
            val t = when (tf.trim().lowercase(Locale.ROOT)) {
                "week", "w" -> "week"
                "min", "minute", "m" -> "min"
                // v2.0.7 분봉 3·5·10분: 당일 전체 1분봉(minfull)을 내려 JS가 벽시계 버킷으로 묶는다
                "minfull", "min3", "min5", "min10" -> "minfull"
                else -> "day"
            }
            if (c.isEmpty() || !c.matches(Regex("^[0-9A-Za-z]{6}$"))) {
                postCandles(JSONObject().apply {
                    put("code", c); put("tf", t); put("error", "invalid code"); put("bars", JSONArray())
                })
                return
            }
            val key = "$c|$t"
            val now = System.currentTimeMillis()
            val ttl = if (t == "min" || t == "minfull") CANDLE_MIN_CACHE_MS else CANDLE_DAY_CACHE_MS
            val cached = candleCache[key]
            if (!force && cached != null && now - cached.ts < ttl) {
                postCandles(cached.json)
                return
            }
            // 같은 종목·주기 요청이 이미 진행 중이면 그 결과 콜백으로 충분하다
            if (!candleInFlight.add(key)) return
            executor.execute {
                try {
                    val bars = if (t == "min") loadMinuteCandles(c, false) else if (t == "minfull") loadMinuteCandles(c, true) else loadFchartCandles(c, t)
                    val obj = JSONObject().apply {
                        put("code", c)
                        put("tf", t)
                        put("ts", System.currentTimeMillis())
                        put("bars", bars)
                        // v1.8.2: 분봉은 당일 누적 VWAP(마지막 봉 기준)를 응답 루트에도 함께 내려준다
                        if (t == "min" && bars.length() > 0) {
                            val lastBar = bars.optJSONObject(bars.length() - 1)
                            if (lastBar != null && lastBar.has("vw")) put("vwap", lastBar.optDouble("vw", 0.0))
                        }
                        // v2.0.7: minfull(당일 전체 1분봉)도 같은 당일 누적 VWAP 루트 값을 내려준다
                        if (t == "minfull" && bars.length() > 0) {
                            val lastBar = bars.optJSONObject(bars.length() - 1)
                            if (lastBar != null && lastBar.has("vw")) put("vwap", lastBar.optDouble("vw", 0.0))
                        }
                        if (bars.length() == 0) put("error", "empty")
                    }
                    if (bars.length() > 0) candleCache[key] = CandleCache(System.currentTimeMillis(), obj)
                    postCandles(obj)
                } catch (e: Exception) {
                    postCandles(JSONObject().apply {
                        put("code", c); put("tf", t)
                        put("error", e.message ?: e.javaClass.simpleName)
                        put("bars", JSONArray())
                    })
                } finally {
                    candleInFlight.remove(key)
                }
            }
        }

        // v2.0.6 차트 시트 '↻' 새로고침 · '실시간' 5초 갱신 전용 단일 종목 실시간 시세(현재가·등락률·시/고/저·전일종가·거래대금·세션).
        // window.onSheetQuote(json) 로 돌려준다.
        @JavascriptInterface
        fun fetchSheetQuote(code: String) {
            val c = code.trim()
            if (c.isEmpty() || !c.matches(Regex("^[0-9A-Za-z]{6}$"))) {
                postToJs("onSheetQuote", JSONObject().apply { put("code", c); put("error", "invalid code") })
                return
            }
            executor.execute {
                try {
                    val rt = fetchJson("https://polling.finance.naver.com/api/realtime/domestic/stock/$c", 6000)
                    val datas = rt.optJSONArray("datas") ?: JSONArray()
                    val item = if (datas.length() > 0) datas.optJSONObject(0) else null
                    var cp = if (item != null) parseLong(item.opt("closePrice"), 0L) else 0L
                    if (item == null || cp <= 0L) {
                        postToJs("onSheetQuote", JSONObject().apply { put("code", c); put("error", "empty") })
                        return@execute
                    }
                    val op = parseLong(item.opt("openPrice"), cp)
                    var hi = parseLong(item.opt("highPrice"), cp)
                    var lo = parseLong(item.opt("lowPrice"), cp)
                    var rate = parseDouble(item.opt("fluctuationsRatio"), 0.0)
                    val diff = parseLong(item.opt("compareToPreviousClosePrice"), 0L)
                    val prev = if (cp - diff > 0) cp - diff else cp
                    val tvEok = parseTvEok(item.opt("accumulatedTradingValue"))
                    var session = "KRX"
                    val ov = item.optJSONObject("overMarketPriceInfo")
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
                    postToJs("onSheetQuote", JSONObject().apply {
                        put("code", c)
                        put("name", optStr(item, "stockName"))
                        put("cp", cp)
                        put("rate", round2(rate))
                        put("op", op)
                        put("hi", hi)
                        put("lo", lo)
                        put("prev", prev)
                        put("tv_eok", tvEok)
                        put("session", session)
                    })
                } catch (e: Exception) {
                    postToJs("onSheetQuote", JSONObject().apply {
                        put("code", c); put("error", e.message ?: e.javaClass.simpleName)
                    })
                }
            }
        }

        // v1.9 보유·관심: 저장된 종목코드 목록의 실시간 시세를 배치 조회해 window.onHoldingsPrices(json)로 돌려준다.
        @JavascriptInterface
        fun fetchHoldingsPrices(codesCsv: String) {
            val codes = parseCodeList(codesCsv)
            if (codes.isEmpty()) {
                postToJs("onHoldingsPrices", JSONObject().apply { put("datas", JSONObject()) })
                return
            }
            executor.execute {
                val out = JSONObject()
                try {
                    for (chunk in codes.chunked(50)) {
                        val rt = fetchJson(
                            "https://polling.finance.naver.com/api/realtime/domestic/stock/${chunk.joinToString(",")}",
                            6000
                        )
                        val datas = rt.optJSONArray("datas") ?: JSONArray()
                        for (i in 0 until datas.length()) {
                            val item = datas.optJSONObject(i) ?: continue
                            val code = optStr(item, "itemCode")
                            if (code.isEmpty()) continue
                            var cp = parseLong(item.opt("closePrice"), 0L)
                            if (cp <= 0L) continue
                            val op = parseLong(item.opt("openPrice"), cp)
                            var hi = parseLong(item.opt("highPrice"), cp)
                            var lo = parseLong(item.opt("lowPrice"), cp)
                            var rate = parseDouble(item.opt("fluctuationsRatio"), 0.0)
                            val diff = parseLong(item.opt("compareToPreviousClosePrice"), 0L)
                            val prev = if (cp - diff > 0) cp - diff else cp
                            val tvEok = parseTvEok(item.opt("accumulatedTradingValue"))
                            var session = "KRX"
                            val ov = item.optJSONObject("overMarketPriceInfo")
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
                            out.put(code, JSONObject().apply {
                                put("code", code)
                                put("name", optStr(item, "stockName"))
                                put("cp", cp)
                                put("rate", round2(rate))
                                put("op", op)
                                put("hi", hi)
                                put("lo", lo)
                                put("prev", prev)
                                put("tv_eok", tvEok)
                                put("session", session)
                            })
                        }
                    }
                } catch (_: Exception) {
                }
                postToJs("onHoldingsPrices", JSONObject().apply { put("datas", out) })
            }
        }

        // v1.9 종목 추가·수정 모달 검색: 코드 6자리는 m.stock basic, 아니면 ac.stock.naver.com 자동완성
        @JavascriptInterface
        fun searchStock(query: String) {
            val q = query.trim()
            if (q.isEmpty()) {
                postToJs("onStockSearch", JSONObject().apply { put("query", q); put("items", JSONArray()) })
                return
            }
            executor.execute {
                val items = JSONArray()
                var err = ""
                try {
                    if (q.matches(Regex("^[0-9A-Za-z]{6}$"))) {
                        val b = fetchJson("https://m.stock.naver.com/api/stock/$q/basic", 5000)
                        val nm = optStr(b, "stockName").trim()
                        if (nm.isNotEmpty()) {
                            items.put(JSONObject().apply {
                                put("code", optStr(b, "itemCode").ifEmpty { q })
                                put("name", nm)
                                put("market", optStr(b, "stockExchangeName"))
                            })
                        }
                    } else {
                        val enc = java.net.URLEncoder.encode(q, "UTF-8")
                        val res = fetchJson("https://ac.stock.naver.com/ac?q=$enc&target=stock", 5000)
                        val arr = res.optJSONArray("items") ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            if (items.length() >= 10) break
                            val it = arr.optJSONObject(i) ?: continue
                            if (optStr(it, "category") != "stock") continue
                            val code = optStr(it, "code")
                            val nm = optStr(it, "name").trim()
                            if (code.isEmpty() || nm.isEmpty() || !code.matches(Regex("^[0-9A-Za-z]{6}$"))) continue
                            items.put(JSONObject().apply {
                                put("code", code)
                                put("name", nm)
                                put("market", optStr(it, "typeName"))
                            })
                        }
                    }
                } catch (e: Exception) {
                    err = e.message ?: e.javaClass.simpleName
                }
                postToJs("onStockSearch", JSONObject().apply {
                    put("query", q)
                    put("items", items)
                    if (err.isNotEmpty()) put("error", err)
                })
            }
        }

        // v1.9 일괄 가져오기: 코드만 있는 줄의 종목명을 조회해 채운다.
        @JavascriptInterface
        fun resolveStockNames(codesCsv: String) {
            val codes = parseCodeList(codesCsv).take(30)
            if (codes.isEmpty()) {
                postToJs("onStockNames", JSONObject().apply { put("names", JSONObject()) })
                return
            }
            executor.execute {
                val names = JSONObject()
                for (c in codes) {
                    try {
                        val b = fetchJson("https://m.stock.naver.com/api/stock/$c/basic", 4000)
                        val nm = optStr(b, "stockName").trim()
                        if (nm.isNotEmpty()) names.put(c, nm)
                    } catch (_: Exception) {
                    }
                }
                postToJs("onStockNames", JSONObject().apply { put("names", names) })
            }
        }

        // v1.9 뉴스·일정: category = headline(속보+주요뉴스) | featured(특징주) | mystock(보유·관심 종목)
        // codesCsv 는 mystock 일 때만 "005930|삼성전자,000660|SK하이닉스" 형식으로 넘어온다.
        @JavascriptInterface
        fun fetchMarketNews(category: String, page: Int, codesCsv: String) {
            val cat = category.trim().lowercase(Locale.ROOT)
            val pg = if (page < 1) 1 else page
            val wants = parseStockPairs(codesCsv)
            if (cat == "mystock" && wants.isEmpty()) {
                postToJs("onMarketNews", JSONObject().apply {
                    put("category", cat); put("page", pg); put("items", JSONArray()); put("hasMore", false)
                })
                return
            }
            executor.execute {
                val res = try {
                    when (cat) {
                        "featured" -> fetchFeaturedNews(pg)
                        "mystock" -> fetchMyStockNews(wants, pg)
                        "flashnews" -> fetchNaverNewsList("flashnews", pg)
                        "mainnews" -> fetchNaverNewsList("mainnews", pg)
                        else -> fetchHeadlineNews(pg)
                    }
                } catch (e: Exception) {
                    JSONObject().apply {
                        put("error", e.message ?: e.javaClass.simpleName)
                        put("items", JSONArray())
                        put("hasMore", false)
                    }
                }
                res.put("category", cat)
                res.put("page", pg)
                postToJs("onMarketNews", res)
            }
        }

        // v1.9 뉴스·일정 하단 증시 일정 카드: 네이버 증시 캘린더(오늘의 일정) 조회
        @JavascriptInterface
        fun fetchMarketCalendar() {
            val now = System.currentTimeMillis()
            val cached = marketCalendarCache
            if (cached != null && now - cached.first < CALENDAR_CACHE_MS) {
                postToJs("onMarketCalendar", cached.second)
                return
            }
            executor.execute {
                val res = try {
                    val d = fetchJson("https://stock.naver.com/api/marketCalendars/v1/events/today", 6000)
                    val events = JSONArray()
                    val arr = d.optJSONArray("events") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val title = optStr(o, "title").trim()
                        if (title.isEmpty()) continue
                        val eu = o.optJSONObject("endUrl")
                        events.put(JSONObject().apply {
                            put("title", title)
                            put("category", optStr(o, "category"))
                            put("time", optStr(o, "releaseTime"))
                            put("itemName", optStr(o, "itemName"))
                            put("url", if (eu != null) optStr(eu, "mobile").ifEmpty { optStr(eu, "pc") } else "")
                        })
                    }
                    JSONObject().apply {
                        put("date", optStr(d, "date"))
                        put("events", events)
                        put("ts", now)
                    }.also { marketCalendarCache = Pair(now, it) }
                } catch (e: Exception) {
                    JSONObject().apply {
                        put("date", "")
                        put("events", JSONArray())
                        put("error", e.message ?: e.javaClass.simpleName)
                    }
                }
                postToJs("onMarketCalendar", res)
            }
        }

        // v1.9 일괄 내보내기 복사 버튼
        @JavascriptInterface
        fun copyText(text: String): Boolean {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("보유·관심", text))
                true
            } catch (_: Exception) {
                false
            }
        }

        // 뉴스·공시 원문 링크를 외부 브라우저로 연다 (http/https만 허용)
        @JavascriptInterface
        fun openExternal(url: String) {
            val u = url.trim()
            if (!u.startsWith("https://") && !u.startsWith("http://")) return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "링크를 열 수 없어", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // ===== v2.0 한국투자증권(KIS Developers) 실전 잔고 조회 전용(Read-Only) 연동 =====
        // 절대 원칙: App Key·App Secret·전체 계좌번호·access_token 평문을 JS/로그/에러에 내보내지 않는다.
        // 주문 관련 기능(주문·정정·취소)은 존재하지 않으며 잔고 조회(TTTC8434R)만 수행한다.
        @JavascriptInterface
        fun getKisConfigStatus(): String = kisConfigStatusJson().toString()

        // 자격증명 저장 — 계좌번호는 하이픈/공백 제거 후 숫자 10자리(8+2) 검증, 기존 토큰 초기화.
        // App Key/Secret은 모달에서 다시 입력하지 않았으면 기존 저장값을 유지한다.
        @JavascriptInterface
        fun saveKisConfig(appKey: String, appSecret: String, account: String): String {
            return try {
                val existing = loadKisConfig()
                val key = appKey.trim().ifEmpty { existing?.appKey ?: "" }
                val secret = appSecret.trim().ifEmpty { existing?.appSecret ?: "" }
                val acctRaw = kisNormalizeAccount(account)
                val acct = if (acctRaw.isEmpty() && existing != null) existing.cano + existing.prdtCd else acctRaw
                var err = ""
                if (key.isEmpty() || secret.isEmpty()) {
                    err = "App Key와 App Secret을 입력해 줘"
                } else if (!acct.matches(Regex("^[0-9]{10}$"))) {
                    err = "계좌번호는 숫자 10자리(8+2, 예 12345678-01)로 입력해 줘"
                }
                if (err.isNotEmpty()) {
                    kisResult(false, err)
                } else {
                    kisPutSecure(KIS_PREF_APP_KEY, key)
                    kisPutSecure(KIS_PREF_APP_SECRET, secret)
                    kisPutSecure(KIS_PREF_CANO, acct)
                    // 자격증명이 바뀌면 기존 토큰 캐시는 폐기한다
                    kisPrefs().edit()
                        .remove(KIS_PREF_TOKEN)
                        .remove(KIS_PREF_TOKEN_EXP)
                        .remove(KIS_PREF_TOKEN_ATTEMPT)
                        .apply()
                    kisResult(true, extra = JSONObject().apply { put("status", kisConfigStatusJson()) })
                }
            } catch (_: Exception) {
                kisResult(false, "한투 연동 설정을 저장하지 못했어")
            }
        }

        // 연동 해제 — 저장된 자격증명·토큰·암호화 키를 모두 삭제한다.
        @JavascriptInterface
        fun clearKisConfig(): String {
            return try {
                kisPrefs().edit().clear().apply()
                try { kisKeyStore()?.deleteEntry(KIS_KEY_ALIAS) } catch (_: Exception) {}
                kisResult(true, extra = JSONObject().apply { put("status", kisConfigStatusJson()) })
            } catch (_: Exception) {
                kisResult(false, "연동 해제에 실패했어")
            }
        }

        // 잔고 동기화 — 백그라운드에서 토큰 확인/발급 → 주식잔고조회(최대 5페이지 연속조회) → window.onKisBalance(json)
        @JavascriptInterface
        fun syncKisBalance() {
            val cfg = loadKisConfig()
            if (cfg == null) {
                postToJs("onKisBalance", JSONObject().apply {
                    put("ok", false)
                    put("needConfig", true)
                    put("error", "한투 연동 설정을 먼저 저장해 줘")
                })
                return
            }
            if (!kisSyncInFlight.compareAndSet(false, true)) return
            executor.execute {
                try {
                    postToJs("onKisBalance", fetchKisBalance(cfg))
                } catch (e: KisApiException) {
                    postToJs("onKisBalance", JSONObject().apply {
                        put("ok", false)
                        put("error", e.safeMessage)
                    })
                } catch (e: Exception) {
                    postToJs("onKisBalance", JSONObject().apply {
                        put("ok", false)
                        put("error", "잔고 동기화 중 오류가 났어 (" + e.javaClass.simpleName + ")")
                    })
                } finally {
                    kisSyncInFlight.set(false)
                }
            }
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

        // v2.0.7: 뒤로 가기 버튼·제스처를 바로 앱 종료 대신 WebView로 넘긴다.
        //   JS window.handleBackPress() → "handled"(오버레이 닫음 · 다른 탭이면 '주도주' 탭 이동) | "root"(두 번 누르면 종료)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dispatchBackToWeb()
            }
        })
    }

    // v2.0.7 뒤로 가기: JS window.handleBackPress() 결과가 "handled"면 앱을 유지하고, "root"면 2초 내 두 번 누를 때만 종료한다.
    private fun dispatchBackToWeb() {
        if (!pageLoaded || !::webView.isInitialized) {
            handleRootBack()
            return
        }
        try {
            webView.evaluateJavascript(
                "(function(){ try { return (window.handleBackPress && window.handleBackPress()) || 'root'; } catch (e) { return 'root'; } })()"
            ) { raw ->
                val res = (raw ?: "").trim().trim('"')
                if (res == "handled") {
                    lastBackPressMs = 0L
                } else {
                    handleRootBack()
                }
            }
        } catch (_: Exception) {
            handleRootBack()
        }
    }

    private fun handleRootBack() {
        val now = System.currentTimeMillis()
        if (lastBackPressMs > 0L && now - lastBackPressMs <= DOUBLE_BACK_EXIT_MS) {
            lastBackPressMs = 0L
            finish()
        } else {
            lastBackPressMs = now
            Toast.makeText(this, "뒤로 가기를 한 번 더 누르면 종료됩니다", Toast.LENGTH_SHORT).show()
        }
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

    // 오늘의 개별이슈: 코스피·코스닥 상승률 상위 100종목씩(200종목)에서 테마 밖 단독 급등 종목 4개 선정 (v2.0.7)
    //   거래대금 100억↑ 우선(4개 미만일 때만 50억↑ 폴백) · 거래대금 가중 정렬
    private fun fetchIndividualStocks(usedCodes: Set<String>): List<Stock> {
        val fKospi = executor.submit(Callable {
            try {
                fetchJson("https://m.stock.naver.com/api/stocks/up/KOSPI?page=1&pageSize=100", 6000)
            } catch (_: Exception) {
                null
            }
        })
        val fKosdaq = executor.submit(Callable {
            try {
                fetchJson("https://m.stock.naver.com/api/stocks/up/KOSDAQ?page=1&pageSize=100", 6000)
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

        // v2.0.7: 거래대금 가중치를 크게 올려 고거래대금 대장주가 얇은 급등주에 밀리지 않게 한다
        fun rank(minTv: Long): List<Stock> =
            cands.filter { it.tvEok >= minTv }
                .sortedWith(
                    compareByDescending<Stock> { min(it.tvEok, 10000L) / 60.0 + it.rate * 1.2 }
                        .thenByDescending { it.tvEok }
                        .thenByDescending { it.rate }
                )
                .take(4)

        // v2.0.7: 100억↑ 우선, 4종목이 안 되면 50억↑로 완화
        var top = rank(100)
        if (top.size < 4) top = rank(50)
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

    // v1.7 시장 바: 코스피·코스닥 외인/기관 순매수(억) 추이
    private fun fetchIndexTrend(symbol: String): JSONObject = try {
        val t = fetchJson("https://m.stock.naver.com/api/index/$symbol/trend", 4000)
        JSONObject().apply {
            put("foreign", optStr(t, "foreignValue", "-"))
            put("institution", optStr(t, "institutionalValue", "-"))
            put("bizdate", optStr(t, "bizdate", ""))
        }
    } catch (_: Exception) {
        JSONObject().apply {
            put("foreign", "-")
            put("institution", "-")
            put("bizdate", "")
        }
    }

    // v1.7 시장 바: 원/달러 환율 (m.stock.naver.com 경로는 404 → api.stock.naver.com 사용)
    private fun fetchFx(): JSONObject = try {
        val d = fetchJson("https://api.stock.naver.com/marketindex/exchange/FX_USDKRW", 4000)
        val ei = d.optJSONObject("exchangeInfo") ?: JSONObject()
        JSONObject().apply {
            put("price", parseDouble(ei.opt("closePrice")))
            put("rate", parseDouble(ei.opt("fluctuationsRatio")))
            put("status", optStr(ei, "marketStatus"))
        }
    } catch (_: Exception) {
        JSONObject().apply {
            put("price", 0.0)
            put("rate", 0.0)
            put("status", "")
        }
    }

    private fun fetchThemeDetail(group: JSONObject): ThemeDetail? {
        val no = optStr(group, "no")
        if (no.isEmpty()) return null
        return try {
            // v2.0.7: 테마 종목을 40개까지 받아 거래대금 큰 종목이 12위 밖에 있어도 놓치지 않는다
            val d = fetchJson("https://m.stock.naver.com/api/stocks/theme/$no?page=1&pageSize=40", 4000)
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
        // 1. Indices + top 100 rising themes in parallel (v2.0.7: pageSize 50 → 100)
        val fKospi = executor.submit(Callable { fetchIndexBasic("KOSPI") })
        val fKosdaq = executor.submit(Callable { fetchIndexBasic("KOSDAQ") })
        val fKospiTrend = executor.submit(Callable { fetchIndexTrend("KOSPI") })
        val fKosdaqTrend = executor.submit(Callable { fetchIndexTrend("KOSDAQ") })
        val fFx = executor.submit(Callable { fetchFx() })
        val fThemes = executor.submit(
            Callable {
                fetchJson("https://m.stock.naver.com/api/stocks/theme?page=1&pageSize=100", 6000)
            }
        )

        val kospi = fKospi.get(10, TimeUnit.SECONDS)
        val kosdaq = fKosdaq.get(10, TimeUnit.SECONDS)
        val kospiTrend = try { fKospiTrend.get(10, TimeUnit.SECONDS) } catch (_: Exception) { JSONObject() }
        val kosdaqTrend = try { fKosdaqTrend.get(10, TimeUnit.SECONDS) } catch (_: Exception) { JSONObject() }
        val fx = try { fFx.get(10, TimeUnit.SECONDS) } catch (_: Exception) { JSONObject() }
        val themesRaw = fThemes.get(10, TimeUnit.SECONDS)

        val groups = ArrayList<JSONObject>()
        val groupsArr = themesRaw.optJSONArray("groups") ?: JSONArray()
        for (i in 0 until groupsArr.length()) {
            val g = groupsArr.optJSONObject(i) ?: continue
            if (isExcludedTheme(optStr(g, "name"))) continue
            groups.add(g)
            if (groups.size >= 60) break
        }

        // 2. Fetch details of up to 60 candidate themes in parallel (v2.0.7: 36 → 60, 전체 10초 안에 수집)
        val detailFutures = groups.map { g ->
            executor.submit(Callable { fetchThemeDetail(g) })
        }
        val details = ArrayList<ThemeDetail>()
        val detailDeadline = System.currentTimeMillis() + 10000L
        for (f in detailFutures) {
            val remain = detailDeadline - System.currentTimeMillis()
            if (remain <= 0L) {
                f.cancel(true)
                continue
            }
            try {
                val res = f.get(min(remain, 4000L), TimeUnit.MILLISECONDS)
                if (res != null) details.add(res)
            } catch (_: Exception) {
                f.cancel(true)
            }
        }

        // Pre-score themes: favor real liquid leaders + strong change rate
        //   v2.0.7: 100억↑ & 상승 우선 → 50억↑ & 상승 → 30억↑(2종목 미만일 때만) → 전체
        //   정렬도 거래대금 가중을 크게 올려 1,000억+ 대장주가 +12% / 20억 얇은 종목에 묻히지 않게 한다
        for (th in details) {
            val valid = th.validStocks
            var strong = valid.filter { it.tvEok >= 100 && it.rate > 0 }
            if (strong.size < 2) strong = valid.filter { it.tvEok >= 50 && it.rate > 0 }
            if (strong.size < 2) strong = valid.filter { it.tvEok >= 30 }
            if (strong.size < 2) strong = valid
            val sorted = strong.sortedWith(
                compareByDescending<Stock> { min(it.tvEok, 6000L) + it.rate * 40.0 }
                    .thenByDescending { it.tvEok }
                    .thenByDescending { it.rate }
            )
            val top4 = sorted.take(4)
            th.top4 = top4
            th.totalTv = top4.sumOf { it.tvEok }
            th.maxTv = top4.maxOfOrNull { it.tvEok } ?: 0L
            // v2.0.7: maxTv · totalTv 가중치를 대폭 키워 자금이 몰리는 섹터가 상위 8개를 차지하도록
            th.score = min(th.maxTv, 10000L) / 200.0 +
                min(th.totalTv, 30000L) / 500.0 +
                min(th.changeRate, 15.0) * 1.0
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
            // v2.0.7: 단일 대장주 500억↑ · 테마 합계 1,000억↑ 이상만 통과
            if (th.maxTv < 500 || th.totalTv < 1000) continue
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

        // Fallback if strict filter returned fewer than 8 (v2.0.7: 완화 기준 300/600 먼저, 그래도 부족하면 제한 없이)
        if (picked.size < 8) {
            val existingNos = picked.map { it.no }.toMutableSet()
            fun fallbackAdd(requireRelaxed: Boolean) {
                for (th in details) {
                    if (picked.size >= 8) break
                    if (th.no in existingNos) continue
                    val top4 = th.top4
                    if (top4.isEmpty()) continue
                    if (requireRelaxed && (th.maxTv < 300 || th.totalTv < 600)) continue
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
                    existingNos.add(th.no)
                }
            }
            fallbackAdd(true)
            if (picked.size < 8) fallbackAdd(false)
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

        // v1.7 신호등 겹침 점수용 — 오늘 상위 8테마(주도주)에 포함된 종목코드
        val topThemeCodes = HashSet<String>()
        for (p in orderedPicked) {
            if (p.isIndividual) continue
            for (s in p.stocks) topThemeCodes.add(s.code)
        }
        lastTopThemeCodes = topThemeCodes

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

        val marketJson = JSONObject().apply {
            put("kospi", JSONObject().apply {
                put("rate", kospi.optDouble("rate", 0.0))
                put("price", kospi.optString("price", "-"))
                put("foreign", kospiTrend.optString("foreign", "-"))
                put("institution", kospiTrend.optString("institution", "-"))
            })
            put("kosdaq", JSONObject().apply {
                put("rate", kosdaq.optDouble("rate", 0.0))
                put("price", kosdaq.optString("price", "-"))
                put("foreign", kosdaqTrend.optString("foreign", "-"))
                put("institution", kosdaqTrend.optString("institution", "-"))
            })
            put("fx", fx)
        }

        return JSONObject().apply {
            put("date", dateStr)
            put("weekday", weekdays[wdIdx].toString())
            put("time", timeStr)
            put("kospi", kospi)
            put("kosdaq", kosdaq)
            put("market", marketJson)
            put("themes", themesJson)
        }
    }

    // =====================================================================
    // v1.3 조건검색 스캔 — scheduled-actions/🔎-장중-통합-조건검색기-5분-체크/check.sh
    // 의 후보 풀·3개 조건식(세력_돌파 · 정배열_이격 · 초강세업글_돌파)을 그대로 이식.
    // 기준일은 오늘이 아니라 '가장 최근 거래일'(삼성전자 005930 마지막 일봉)을 쓴다.
    // =====================================================================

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
    // v1.7: 기본 알림음 대신 전용 '2번 상승 3음 차임'(res/raw/scan_alert.wav)으로 교체한 새 채널(v2).
    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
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
            val soundUri = Uri.parse("android.resource://$packageName/raw/scan_alert")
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

    // v1.7 전용 차임(res/raw/scan_alert.wav) 직접 재생 — 테스트 버튼용. MediaPlayer 실패 시 Ringtone fallback.
    // (테스트 알림은 무음 채널로 발행하므로 알림 채널 소리와 겹쳐 두 번 울리지 않는다)
    private fun playScanAlert() {
        try {
            testPlayer?.let {
                try { it.stop() } catch (_: Exception) {
                }
                try { it.release() } catch (_: Exception) {
                }
            }
            testPlayer = null
            val mp = MediaPlayer()
            resources.openRawResourceFd(R.raw.scan_alert).use { afd ->
                mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp.setOnCompletionListener { p ->
                try { p.release() } catch (_: Exception) {
                }
                if (testPlayer === p) testPlayer = null
            }
            mp.prepare()
            mp.start()
            testPlayer = mp
        } catch (_: Exception) {
            try {
                val uri = Uri.parse("android.resource://$packageName/raw/scan_alert")
                val r = RingtoneManager.getRingtone(this, uri)
                if (r != null) {
                    r.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .build()
                    fallbackRingtone = r
                    r.play()
                }
            } catch (_: Exception) {
            }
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
            val body = "세력_돌파: 테스트 종목 (+7.5%) — 2번 상승 차임 테스트!"
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                this, 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // 알림은 무음 채널로 발행하고, 소리는 playScanAlert()가 딱 한 번 재생(중복 재생 방지)
            val notif = NotificationCompat.Builder(this, CHANNEL_ID_SILENT)
                .setSmallIcon(R.drawable.ic_stat_scan)
                .setContentTitle("조건검색 알림 테스트")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setSilent(true)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            try {
                nm.notify(TEST_NOTIF_ID, notif)
            } catch (_: SecurityException) {
            }
            if (soundEnabled) playScanAlert()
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

    // v1.7 주기 옵션: 10초(휴식) · 30초 · 1분(기본) · 3분 · 5분 — 모두 '스캔 완료 시점' 기준으로 다음 스캔을 예약
    private fun scanIntervalSeconds(): Int {
        val s = getSharedPreferences(SCAN_PREFS, MODE_PRIVATE).getInt("scan_interval_sec", 60)
        return if (s in SCAN_INTERVAL_SECS) s else 60
    }

    private fun autoScanWaitMs(): Long {
        return when (val s = scanIntervalSeconds()) {
            10 -> 10_000L // 직전 스캔 완료 후 10초 대기(실제 간격 ≈ 스캔시간 + 10초 ≈ 22초)
            30 -> max(15_000L, 30_000L - lastScanDurMs) // 완료 후 최소 15초 대기, 목표 주기 30초
            else -> s * 1000L
        }
    }

    private fun startConditionScan(auto: Boolean, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (auto && !force) {
            if (!autoScanEnabled) return false
            if (!isAutoScanWindow()) return false
            // 다음 주기는 '직전 스캔 완료 시점' 기준 — 완료 후 대기 시간이 지나야 시작해 중복·중첩을 막는다
            val waitMs = autoScanWaitMs()
            if (lastScanDoneMs > 0 && now - lastScanDoneMs < waitMs - 400L) return false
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
            lastScanDurMs = System.currentTimeMillis() - startedAt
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
            }
        }

        return matched
    }

    // =====================================================================
    // v1.7: 체크 신호등 · 위험 공시/뉴스 · 일별 포착 기록
    // =====================================================================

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

    // ----- v1.7.1 종목 상세 뉴스·공시 (팝업 실시간 채우기) -----
    private class StockInfo(
        val news: JSONArray,
        val disclosures: JSONArray,
        val ts: Long,
        val error: String = ""
    )

    // 공시: m.stock.naver.com/api/stock/{code}/disclosure (JSONArray, disclosureId 있음)
    //   → 원문 상세 https://m.stock.naver.com/domestic/stock/{code}/notice/{disclosureId} (실제 200 확인)
    // 뉴스: m.stock.naver.com/api/news/stock/{code}?page=1&pageSize=12 (그룹{items}, mobileNewsUrl 있음)
    private fun loadStockInfo(code: String): StockInfo {
        var discOk = false
        var newsOk = false
        val discList = ArrayList<JSONObject>()
        val newsList = ArrayList<JSONObject>()
        val noticeFallback = "https://m.stock.naver.com/domestic/stock/$code/notice"
        try {
            val arr = fetchJsonArray("https://m.stock.naver.com/api/stock/$code/disclosure", 6000)
            discOk = true
            val limit = min(arr.length(), 20)
            for (i in 0 until limit) {
                if (discList.size >= 5) break
                val o = arr.optJSONObject(i) ?: continue
                val t = htmlUnescape(optStr(o, "title")).trim()
                if (t.isEmpty()) continue
                val ms = parseDateTimeMs(optStr(o, "datetime"))
                val did = optStr(o, "disclosureId")
                discList.add(JSONObject().apply {
                    put("type", "공시")
                    put("title", t)
                    put("when", formatWhen(ms))
                    put("ms", ms)
                    put("url", if (did.isNotEmpty()) "https://m.stock.naver.com/domestic/stock/$code/notice/$did" else noticeFallback)
                    put("risk", isRiskTitle(t))
                })
            }
            discList.sortByDescending { it.optLong("ms", 0L) }
        } catch (_: Exception) {
        }
        try {
            val groups = fetchJsonArray("https://m.stock.naver.com/api/news/stock/$code?page=1&pageSize=12", 6000)
            newsOk = true
            val seen = HashSet<String>()
            val newsFallback = "https://m.stock.naver.com/domestic/stock/$code/news"
            for (i in 0 until groups.length()) {
                if (newsList.size >= 8) break
                val g = groups.optJSONObject(i) ?: continue
                val items = g.optJSONArray("items") ?: continue
                for (j in 0 until items.length()) {
                    if (newsList.size >= 8) break
                    val o = items.optJSONObject(j) ?: continue
                    val t = htmlUnescape(optStr(o, "title")).trim()
                    if (t.isEmpty()) continue
                    val key = optStr(o, "id").ifEmpty { t }
                    if (!seen.add(key)) continue
                    val ms = parseDateTimeMs(optStr(o, "datetime"))
                    newsList.add(JSONObject().apply {
                        put("type", "뉴스")
                        put("title", t)
                        put("when", formatWhen(ms))
                        put("ms", ms)
                        put("url", optStr(o, "mobileNewsUrl").ifEmpty { newsFallback })
                        put("risk", isRiskTitle(t))
                        put("office", optStr(o, "officeName"))
                    })
                }
            }
            newsList.sortByDescending { it.optLong("ms", 0L) }
        } catch (_: Exception) {
        }
        val newsJson = JSONArray()
        for (n in newsList) newsJson.put(n)
        val discJson = JSONArray()
        for (d in discList) discJson.put(d)
        val err = if (!discOk && !newsOk) "network" else ""
        return StockInfo(newsJson, discJson, System.currentTimeMillis(), err)
    }

    private fun buildStockInfoJson(code: String, info: StockInfo): JSONObject =
        JSONObject().apply {
            put("code", code)
            put("ts", info.ts)
            put("news", info.news)
            put("disclosures", info.disclosures)
            if (info.error.isNotEmpty()) put("error", info.error)
        }

    private fun postStockInfo(obj: JSONObject) {
        val quoted = JSONObject.quote(obj.toString())
        runOnUiThread {
            if (!isDestroyed && ::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.onStockInfo && window.onStockInfo($quoted);",
                    null
                )
            }
        }
    }

    // ----- v1.8 자체 캔들 차트 + '매매 존' 원시 캔들 데이터 -----
    // 일봉·주봉: 네이버 공식 공개 fchart XML — "<item data=\"YYYYMMDD|O|H|L|C|V\" />"
    //   · MA120(120봉)까지 그리려고 200봉을 조회한다(화면에는 최근 80봉만 표시).
    //   · 응답 헤더는 EUC-KR 이지만 item data 는 ASCII 숫자뿐이라 UTF-8 로 읽어도 파싱에 문제 없다.
    // 분봉: api.stock.naver.com/chart/domestic/item/{code}/minute (JSON, 당일 1분봉 전체) → 최신 120봉
    private val fchartItemRegex = Regex("<item\\s+data=\"([^\"]+)\"")

    private fun parseFchartItemBars(xml: String): JSONArray {
        val bars = JSONArray()
        for (m in fchartItemRegex.findAll(xml)) {
            val p = m.groupValues[1].split("|")
            if (p.size < 6) continue
            val d = p[0].trim()
            if (d.length != 8) continue
            val o = p[1].toLongOrNull() ?: continue
            val h = p[2].toLongOrNull() ?: continue
            val l = p[3].toLongOrNull() ?: continue
            val c = p[4].toLongOrNull() ?: continue
            val v = p[5].toLongOrNull() ?: 0L
            if (c <= 0L || h <= 0L || l <= 0L || h < l) continue
            bars.put(JSONObject().apply {
                put("d", d); put("o", o); put("h", h); put("l", l); put("c", c); put("v", max(0L, v))
            })
        }
        return bars
    }

    private fun loadFchartCandles(code: String, tf: String): JSONArray {
        val url = "https://fchart.stock.naver.com/sise.nhn?symbol=$code&timeframe=$tf&count=$CANDLE_DAY_COUNT&requestType=0"
        val xml = fetchText(url, 8000, 512 * 1024)
        return parseFchartItemBars(xml)
    }

    // v1.8.2: 분봉 응답을 당일 09:00~최신 전체 순회하며 당일 누적 VWAP 을 계산해 최신 120봉의 각 봉에 `vw` 로 담는다.
    //   tp = (h + l + c) / 3, cumPV += tp * dv, cumV += dv, vwap = cumV > 0 ? cumPV / cumV : c
    //   ※ 이 API 의 accumulatedTradingVolume 은 '그 분 1분간 거래량' 이다(당일 합 == 일봉 거래량, 09:00 837,506 → 09:01 240,742 로 감소).
    //     그래서 기본은 dv = vol_i 그대로. 같은 날짜 안에서 한 번도 줄지 않는(단조 증가) 응답일 때만 누적 거래량으로 보고
    //     dv = max(0, vol_i - vol_{i-1}) 차분을 쓰며 날짜가 바뀌면 초기화한다.
    private fun loadMinuteCandles(code: String, fullDay: Boolean = false): JSONArray {
        val arr = fetchJsonArray("https://api.stock.naver.com/chart/domestic/item/$code/minute", 8000)
        val n = arr.length()
        val all = JSONArray()
        val dates = ArrayList<String>()
        val vols = ArrayList<Long>()
        for (i in 0 until n) {
            val o = arr.optJSONObject(i) ?: continue
            val dt = optStr(o, "localDateTime") // "20261229090000" (YYYYMMDDHHmmss)
            if (dt.length < 12) continue
            val op = parseDouble(o.opt("openPrice"), 0.0)
            val hi = parseDouble(o.opt("highPrice"), 0.0)
            val lo = parseDouble(o.opt("lowPrice"), 0.0)
            val cp = parseDouble(o.opt("currentPrice"), 0.0)
            if (cp <= 0.0 || hi <= 0.0 || lo <= 0.0) continue
            val vol = max(0L, parseLong(o.opt("accumulatedTradingVolume"), 0L))
            all.put(JSONObject().apply {
                put("d", dt.substring(0, 12))
                put("o", round2(op)); put("h", round2(hi)); put("l", round2(lo)); put("c", round2(cp))
                put("v", vol)
            })
            dates.add(dt.substring(0, 8))
            vols.add(vol)
        }
        val m = all.length()
        // 응답 거래량이 누적인지 판별: 같은 날짜 안에서 한 번이라도 줄어들면 '분당 거래량' → 거래량 그대로 사용
        var sameDayPairs = 0
        var decreases = 0
        for (k in 1 until m) {
            if (dates[k] == dates[k - 1]) {
                sameDayPairs++
                if (vols[k] < vols[k - 1]) decreases++
            }
        }
        val cumulative = sameDayPairs > 0 && decreases == 0

        // 당일 전체(09:00 ~ 최신) 누적 VWAP
        var cumPV = 0.0
        var cumV = 0.0
        var prevDate = ""
        var prevVol = 0L
        for (k in 0 until m) {
            val b = all.getJSONObject(k)
            val v = vols[k]
            // 날짜가 바뀌면 그날의 누적 VWAP을 새로 시작한다(거래량 차분 기준선도 초기화)
            if (dates[k] != prevDate) {
                prevDate = dates[k]
                prevVol = 0L
                cumPV = 0.0
                cumV = 0.0
            }
            val dv: Long = if (cumulative) {
                val d = max(0L, v - prevVol)
                prevVol = v
                d
            } else {
                v
            }
            val tp = (b.optDouble("h", 0.0) + b.optDouble("l", 0.0) + b.optDouble("c", 0.0)) / 3.0
            cumPV += tp * dv.toDouble()
            cumV += dv.toDouble()
            val vw = if (cumV > 0.0) cumPV / cumV else b.optDouble("c", 0.0)
            b.put("vw", Math.round(vw * 10.0) / 10.0)
        }

        // 최신 120봉만 반환 (각 봉 vw = 그 시각까지의 당일 누적 VWAP)
        // v2.0.7: fullDay=true(minfull)면 당일 전체 1분봉을 그대로 반환해 JS가 3·5·10분 버킷으로 집계한다
        val from = max(0, m - CANDLE_MIN_BARS)
        val startIdx = if (fullDay) 0 else from
        val bars = JSONArray()
        for (k in startIdx until m) bars.put(all.getJSONObject(k))
        return bars
    }

    private fun postCandles(obj: JSONObject) {
        val quoted = JSONObject.quote(obj.toString())
        runOnUiThread {
            if (!isDestroyed && ::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.onCandles && window.onCandles($quoted);",
                    null
                )
            }
        }
    }

    // =====================================================================
    // v2.0 한국투자증권 OpenAPI(KIS Developers) 실전 잔고 조회 전용
    //   - 토큰: POST /oauth2/tokenP (약 24시간 캐시, 만료 5분 전 자동 재발급, 1분당 1회 제한 회피)
    //   - 잔고: GET /uapi/domestic-stock/v1/trading/inquire-balance (tr_id TTTC8434R, 최대 5페이지 연속조회)
    //   - 주문 엔드포인트는 구현하지 않는다.
    //   - 저장: Android Keystore AES-256-GCM 암호문 → 비공개 SharedPreferences(kis_prefs). 실패 시에만 MODE_PRIVATE fallback.
    // =====================================================================
    private class KisConfig(val appKey: String, val appSecret: String, val cano: String, val prdtCd: String)
    private class KisApiException(val safeMessage: String) : Exception(safeMessage)
    private class KisHttpResponse(val httpCode: Int, val body: JSONObject, val trCont: String)
    private class KisHolding(var code: String, var name: String) {
        var qty: Long = 0L
        var costSum: Double = 0.0
        var evluAmt: Long = 0L
        var pnlAmt: Long = 0L
        var price: Long = 0L
        var rate: Double = 0.0
        var pnlRtWeighted: Double = 0.0
        var pnlRtWeight: Double = 0.0
    }

    private fun kisResult(ok: Boolean, error: String = "", extra: JSONObject? = null): String {
        val o = JSONObject()
        o.put("ok", ok)
        if (!ok) o.put("error", error)
        if (extra != null) {
            val it = extra.keys()
            while (it.hasNext()) {
                val k = it.next()
                o.put(k, extra.get(k))
            }
        }
        return o.toString()
    }

    private fun kisPrefs(): SharedPreferences = getSharedPreferences(KIS_PREFS, MODE_PRIVATE)

    private fun kisKeyStore(): KeyStore? = try {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    } catch (_: Exception) {
        null
    }

    private fun kisSecretKey(create: Boolean): SecretKey? {
        return try {
            val ks = kisKeyStore() ?: return null
            val existing = ks.getEntry(KIS_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (existing != null) return existing.secretKey
            if (!create) return null
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    KIS_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            gen.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    // [1바이트 IV 길이][IV][암호문+인증태그] → Base64
    private fun kisEncrypt(plain: String): String? {
        if (plain.isEmpty()) return null
        return try {
            val key = kisSecretKey(true) ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val out = ByteArray(1 + iv.size + ct.size)
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
            Base64.encodeToString(out, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun kisDecrypt(enc: String?): String? {
        if (enc.isNullOrEmpty()) return null
        return try {
            val key = kisSecretKey(false) ?: return null
            val raw = Base64.decode(enc, Base64.NO_WRAP)
            if (raw.size < 2) return null
            val ivLen = raw[0].toInt() and 0xFF
            if (ivLen <= 0 || raw.size <= 1 + ivLen) return null
            val iv = raw.copyOfRange(1, 1 + ivLen)
            val ct = raw.copyOfRange(1 + ivLen, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    // Keystore 암호화 저장(가능하면 항상 AES-GCM). Keystore를 못 쓰는 기기에서만 MODE_PRIVATE SharedPreferences에 그대로 저장.
    private fun kisPutSecure(key: String, value: String) {
        val enc = kisEncrypt(value)
        val ed = kisPrefs().edit()
        if (enc != null) {
            ed.putString(key, enc)
            ed.putBoolean(key + KIS_PREF_ENC_SUFFIX, true)
        } else {
            ed.putString(key, value)
            ed.putBoolean(key + KIS_PREF_ENC_SUFFIX, false)
        }
        ed.apply()
    }

    private fun kisGetSecure(key: String): String? {
        val p = kisPrefs()
        val v = p.getString(key, null) ?: return null
        return if (p.getBoolean(key + KIS_PREF_ENC_SUFFIX, true)) kisDecrypt(v) else v
    }

    private fun kisNormalizeAccount(raw: String): String = raw.trim().replace("-", "").replace(" ", "")

    // 표시 전용 마스킹: 1234****-01 (전체 계좌번호는 JS로 내보내지 않는다)
    private fun kisMaskAccount(acct10: String): String =
        if (acct10.length == 10) acct10.substring(0, 4) + "****-" + acct10.substring(8, 10) else "****"

    private fun kisScrubSecrets(msg: String, secrets: List<String>): String {
        var out = msg
        for (s in secrets) {
            if (s.length >= 4) out = out.replace(s, "***")
        }
        return out
    }

    private fun loadKisConfig(): KisConfig? {
        return try {
            val k = kisGetSecure(KIS_PREF_APP_KEY)
            val s = kisGetSecure(KIS_PREF_APP_SECRET)
            val a = kisGetSecure(KIS_PREF_CANO)
            if (k.isNullOrEmpty() || s.isNullOrEmpty() || a == null || !a.matches(Regex("^[0-9]{10}$"))) {
                null
            } else {
                KisConfig(k, s, a.substring(0, 8), a.substring(8, 10))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun kisConfigStatusJson(): JSONObject {
        val cfg = loadKisConfig()
        val exp = kisPrefs().getLong(KIS_PREF_TOKEN_EXP, 0L)
        val tok = kisGetSecure(KIS_PREF_TOKEN)
        val hasToken = !tok.isNullOrEmpty() && exp > System.currentTimeMillis()
        return JSONObject().apply {
            put("configured", cfg != null)
            put("canoMasked", if (cfg != null) kisMaskAccount(cfg.cano + cfg.prdtCd) else "")
            put("hasToken", hasToken)
            put("tokenExp", if (hasToken) exp else 0L)
        }
    }

    private fun kisPostJson(url: String, payload: JSONObject, timeoutMs: Int): KisHttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val body = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            return KisHttpResponse(code, body, conn.getHeaderField("tr_cont") ?: "")
        } finally {
            conn.disconnect()
        }
    }

    private fun kisGetJson(url: String, headers: Map<String, String>, timeoutMs: Int): KisHttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json")
            for ((k, v) in headers) {
                if (v.isNotEmpty()) conn.setRequestProperty(k, v)
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val body = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            return KisHttpResponse(code, body, conn.getHeaderField("tr_cont") ?: "")
        } finally {
            conn.disconnect()
        }
    }

    private fun kisIssueToken(cfg: KisConfig): String {
        val payload = JSONObject().apply {
            put("grant_type", "client_credentials")
            put("appkey", cfg.appKey)
            put("appsecret", cfg.appSecret)
        }
        val res = kisPostJson(KIS_BASE + KIS_PATH_TOKEN, payload, 8000)
        val tok = res.body.optString("access_token")
        if (res.httpCode !in 200..299 || tok.isEmpty()) {
            val mc = res.body.optString("msg_cd")
            val msg1 = kisScrubSecrets(res.body.optString("msg1"), listOf(cfg.appKey, cfg.appSecret))
            val safe = when {
                mc == "EGW00133" -> "토큰 발급 요청이 잦아 (1분 1회 제한) — 잠시 후 다시 시도해 줘"
                msg1.isNotEmpty() -> msg1
                res.httpCode == 401 || res.httpCode == 403 -> "App Key/Secret 인증에 실패했어"
                else -> "토큰 발급에 실패했어 (HTTP ${res.httpCode})"
            }
            throw KisApiException(safe)
        }
        val expiresIn = res.body.optLong("expires_in", 86400L)
        val exp = System.currentTimeMillis() + expiresIn * 1000L
        kisPutSecure(KIS_PREF_TOKEN, tok)
        kisPrefs().edit().putLong(KIS_PREF_TOKEN_EXP, exp).apply()
        return tok
    }

    private fun ensureKisToken(cfg: KisConfig): String {
        val p = kisPrefs()
        val now = System.currentTimeMillis()
        val exp = p.getLong(KIS_PREF_TOKEN_EXP, 0L)
        val cached = kisGetSecure(KIS_PREF_TOKEN)
        // 만료 5분 전보다 여유가 있으면 캐시 토큰 사용
        if (!cached.isNullOrEmpty() && exp > now + KIS_TOKEN_REFRESH_MARGIN_MS) return cached
        // 유효기간은 남았는데 1분 이내 재시도라면 1분당 1회 발급 제한을 피해 기존 토큰을 그대로 쓴다
        val lastTry = p.getLong(KIS_PREF_TOKEN_ATTEMPT, 0L)
        if (!cached.isNullOrEmpty() && exp > now && now - lastTry < 65_000L) return cached
        p.edit().putLong(KIS_PREF_TOKEN_ATTEMPT, now).apply()
        return try {
            kisIssueToken(cfg)
        } catch (e: KisApiException) {
            if (!cached.isNullOrEmpty() && exp > now) cached else throw e
        }
    }

    // output1 한 페이지를 종목코드 기준으로 합산한다.
    // 같은 종목이 현금+융자 등으로 2줄 이상 와도 수량 합산 + 가중평균 평단으로 묶는다.
    private fun kisAccumulateHoldings(body: JSONObject, merged: MutableMap<String, KisHolding>) {
        val arr = body.optJSONArray("output1") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val code = optStr(o, "pdno").trim()
            if (!code.matches(Regex("^[0-9A-Za-z]{6}$"))) continue
            val qty = parseLong(o.opt("hldg_qty"), 0L)
            if (qty <= 0L) continue
            val avg = parseDouble(o.opt("pchs_avg_pric"), 0.0)
            val price = parseLong(o.opt("prpr"), 0L)
            val evluAmt = parseLong(o.opt("evlu_amt"), 0L)
            val pnlAmt = parseLong(o.opt("evlu_pfls_amt"), 0L)
            val pnlRt = parseDouble(o.opt("evlu_pfls_rt"), 0.0)
            val rate = parseDouble(o.opt("fltt_rt"), 0.0)
            val name = optStr(o, "prdt_name").trim()
            val h = merged[code] ?: KisHolding(code, name).also { merged[code] = it }
            if (name.isNotEmpty()) h.name = name
            h.qty += qty
            h.costSum += avg * qty.toDouble()
            h.evluAmt += evluAmt
            h.pnlAmt += pnlAmt
            // 평가손익율(evlu_pfls_rt)은 같은 종목이 여러 줄이면 매입금액 가중평균으로 묶는다
            val w = if (evluAmt - pnlAmt > 0L) (evluAmt - pnlAmt).toDouble() else avg * qty.toDouble()
            h.pnlRtWeighted += pnlRt * w
            h.pnlRtWeight += w
            if (price > 0L) h.price = price
            h.rate = rate
        }
    }

    private fun kisBuildHoldingsArray(merged: Map<String, KisHolding>): JSONArray {
        val arr = JSONArray()
        for (h in merged.values) {
            val avg = if (h.qty > 0L) h.costSum / h.qty.toDouble() else 0.0
            val rt = if (h.pnlRtWeight > 0.0) h.pnlRtWeighted / h.pnlRtWeight
                else if (h.costSum > 0.0) h.pnlAmt / h.costSum * 100.0 else 0.0
            arr.put(JSONObject().apply {
                put("code", h.code)
                put("name", h.name.ifEmpty { h.code })
                put("qty", h.qty)
                put("avg", Math.round(avg).toLong())
                put("avgRaw", round2(avg))
                put("price", h.price)
                put("evluAmt", h.evluAmt)
                put("pnlAmt", h.pnlAmt)
                put("pnlRt", round2(rt))
                put("rate", round2(h.rate))
            })
        }
        return arr
    }

    private fun kisParseSummary(body: JSONObject): JSONObject? {
        val arr = body.optJSONArray("output2") ?: return null
        if (arr.length() == 0) return null
        val o = arr.optJSONObject(0) ?: return null
        return JSONObject().apply {
            put("dncaTotAmt", parseLong(o.opt("dnca_tot_amt"), 0L))
            put("totEvluAmt", parseLong(o.opt("tot_evlu_amt"), 0L))
            put("pchsAmtSmtlAmt", parseLong(o.opt("pchs_amt_smtl_amt"), 0L))
            put("evluAmtSmtlAmt", parseLong(o.opt("evlu_amt_smtl_amt"), 0L))
            put("evluPflsSmtlAmt", parseLong(o.opt("evlu_pfls_smtl_amt"), 0L))
            // v2.0.1 금일제비용금액(수수료·세금, 참고 표시용) — 실제 제비용 계산은 앱의 요율 설정으로 한다
            put("thdtTlexAmt", parseLong(o.opt("thdt_tlex_amt"), 0L))
        }
    }

    // 연속조회: 응답 헤더 tr_cont가 F 또는 M일 때만 다음 페이지(ctx_area_fk100/nk100)로 이어 간다.
    private fun kisNextCursor(body: JSONObject, trCont: String): Pair<String, String>? {
        val t = trCont.trim().uppercase(Locale.ROOT)
        if (t != "F" && t != "M") return null
        val fk = optStr(body, "ctx_area_fk100").trim()
        val nk = optStr(body, "ctx_area_nk100").trim()
        if (fk.isEmpty() && nk.isEmpty()) return null
        return fk to nk
    }

    private fun fetchKisBalance(cfg: KisConfig): JSONObject {
        var token = ensureKisToken(cfg)
        val secrets = mutableListOf(cfg.appKey, cfg.appSecret, cfg.cano + cfg.prdtCd, cfg.cano, token)
        var fk = ""
        var nk = ""
        var trContReq = ""
        val merged = LinkedHashMap<String, KisHolding>()
        var summary: JSONObject? = null
        var pages = 0
        var tokenRetried = false
        while (pages < KIS_MAX_PAGES) {
            val url = KIS_BASE + KIS_PATH_BALANCE + "?" +
                "CANO=" + URLEncoder.encode(cfg.cano, "UTF-8") +
                "&ACNT_PRDT_CD=" + URLEncoder.encode(cfg.prdtCd, "UTF-8") +
                "&AFHR_FLPR_YN=N&OFL_YN=&INQR_DVSN=02&UNPR_DVSN=01" +
                "&FUND_STTL_ICLD_YN=N&FNCG_AMT_AUTO_RDPT_YN=N&PRCS_DVSN=00" +
                "&CTX_AREA_FK100=" + URLEncoder.encode(fk, "UTF-8") +
                "&CTX_AREA_NK100=" + URLEncoder.encode(nk, "UTF-8")
            val headers = LinkedHashMap<String, String>()
            headers["content-type"] = "application/json; charset=utf-8"
            headers["authorization"] = "Bearer $token"
            headers["appkey"] = cfg.appKey
            headers["appsecret"] = cfg.appSecret
            headers["tr_id"] = KIS_TR_ID_BALANCE
            headers["custtype"] = "P"
            if (trContReq.isNotEmpty()) headers["tr_cont"] = trContReq
            val res = kisGetJson(url, headers, 10000)
            val rt = res.body.optString("rt_cd")
            if (rt != "0") {
                val mc = res.body.optString("msg_cd")
                val rawMsg = res.body.optString("msg1")
                // 토큰 만료 응답이면 한 번만 재발급 후 같은 페이지 재시도
                if ((mc == "EGW00123" || rawMsg.contains("만료")) && !tokenRetried) {
                    tokenRetried = true
                    kisPrefs().edit().remove(KIS_PREF_TOKEN).remove(KIS_PREF_TOKEN_EXP).apply()
                    token = ensureKisToken(cfg)
                    secrets.add(token)
                    continue
                }
                val msg1 = kisScrubSecrets(rawMsg, secrets)
                val safe = when {
                    msg1.isNotEmpty() -> msg1
                    res.httpCode !in 200..299 -> "잔고 조회에 실패했어 (HTTP ${res.httpCode})"
                    mc.isNotEmpty() -> "잔고 조회에 실패했어 ($mc)"
                    else -> "잔고 조회에 실패했어"
                }
                throw KisApiException(safe)
            }
            pages++
            kisAccumulateHoldings(res.body, merged)
            val s = kisParseSummary(res.body)
            if (s != null) summary = s
            val cursor = kisNextCursor(res.body, res.trCont)
            if (cursor == null) break
            fk = cursor.first
            nk = cursor.second
            trContReq = "N"
        }
        return JSONObject().apply {
            put("ok", true)
            put("ts", System.currentTimeMillis())
            put("account", kisMaskAccount(cfg.cano + cfg.prdtCd))
            put("items", kisBuildHoldingsArray(merged))
            put("summary", summary ?: JSONObject())
            put("pages", pages)
        }
    }

    // =====================================================================
    // v1.9 뉴스·일정 · 보유·관심 보조
    // =====================================================================
    private fun postToJs(funcName: String, obj: JSONObject) {
        val quoted = JSONObject.quote(obj.toString())
        runOnUiThread {
            if (!isDestroyed && ::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.$funcName && window.$funcName($quoted);",
                    null
                )
            }
        }
    }

    private fun parseCodeList(codesCsv: String): List<String> =
        codesCsv.split(",")
            .map { it.trim().substringBefore("|").substringBefore(":").trim() }
            .filter { it.matches(Regex("^[0-9A-Za-z]{6}$")) }
            .distinct()

    private fun parseStockPairs(codesCsv: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        for (raw in codesCsv.split(",")) {
            val p = raw.trim().split("|", limit = 2)
            val code = p.getOrNull(0)?.trim() ?: ""
            if (!code.matches(Regex("^[0-9A-Za-z]{6}$"))) continue
            if (!seen.add(code)) continue
            out.add(code to (p.getOrNull(1)?.trim() ?: ""))
        }
        return out
    }

    private fun newsItemJson(
        id: String,
        title: String,
        office: String,
        stock: String,
        type: String,
        src: String,
        dt: String,
        ms: Long,
        url: String
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("office", office)
        put("stock", stock)
        put("type", type)
        put("src", src)
        put("dt", dt)
        put("ms", ms)
        put("when", formatWhen(ms))
        put("url", url)
        put("risk", isRiskTitle(title))
    }

    // 속보/주요뉴스: m.stock.naver.com/api/news/list?category={flashnews|mainnews}&page={n}&pageSize=20
    private fun fetchNaverNewsList(cat: String, pg: Int): JSONObject {
        val arr = fetchJsonArray(
            "https://m.stock.naver.com/api/news/list?category=$cat&page=$pg&pageSize=$NEWS_PAGE_SIZE",
            7000
        )
        val items = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = htmlUnescape(optStr(o, "tit")).trim()
            if (title.isEmpty()) continue
            val oid = optStr(o, "oid")
            val aid = optStr(o, "aid")
            val id = "$oid$aid".ifEmpty { title }
            if (!seen.add(id)) continue
            val dt = optStr(o, "dt")
            val ms = parseDateTimeMs(dt)
            val url = if (oid.isNotEmpty() && aid.isNotEmpty()) "https://n.news.naver.com/mnews/article/$oid/$aid" else ""
            items.put(
                newsItemJson(id, title, optStr(o, "ohnm"), "", "뉴스", if (cat == "flashnews") "속보" else "주요", dt, ms, url)
            )
        }
        return JSONObject().apply {
            put("items", items)
            put("hasMore", arr.length() >= NEWS_PAGE_SIZE)
        }
    }

    // 속보 + 주요뉴스를 합쳐 시간순 병합
    private fun fetchHeadlineNews(pg: Int): JSONObject {
        val items = ArrayList<JSONObject>()
        val seen = HashSet<String>()
        var hasMore = false
        for (cat in listOf("flashnews", "mainnews")) {
            try {
                val r = fetchNaverNewsList(cat, pg)
                if (r.optBoolean("hasMore", false)) hasMore = true
                val arr = r.optJSONArray("items") ?: continue
                for (i in 0 until arr.length()) {
                    val it = arr.optJSONObject(i) ?: continue
                    val k = it.optString("id").ifEmpty { it.optString("title") }
                    if (!seen.add(k)) continue
                    items.add(it)
                }
            } catch (_: Exception) {
            }
        }
        items.sortByDescending { it.optLong("ms", 0L) }
        val out = JSONArray()
        for (it in items) out.put(it)
        return JSONObject().apply {
            put("items", out)
            put("hasMore", hasMore)
        }
    }

    // 특징주: stock.naver.com/api/domestic/news/search?query=특징주&page={n}&pageSize=20
    private fun fetchFeaturedNews(pg: Int): JSONObject {
        val enc = java.net.URLEncoder.encode("특징주", "UTF-8")
        val res = fetchJson(
            "https://stock.naver.com/api/domestic/news/search?query=$enc&page=$pg&pageSize=$NEWS_PAGE_SIZE",
            7000
        )
        val arr = res.optJSONArray("items") ?: JSONArray()
        val total = parseLong(res.opt("total"), 0L)
        val items = JSONArray()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = htmlUnescape(optStr(o, "title")).trim()
            if (title.isEmpty()) continue
            val officeId = optStr(o, "officeId")
            val articleId = optStr(o, "articleId")
            val id = optStr(o, "id").ifEmpty { "$officeId$articleId".ifEmpty { title } }
            if (!seen.add(id)) continue
            val dt = optStr(o, "datetime")
            val ms = parseDateTimeMs(dt)
            val url = if (officeId.isNotEmpty() && articleId.isNotEmpty()) {
                "https://n.news.naver.com/mnews/article/$officeId/$articleId"
            } else ""
            items.put(newsItemJson(id, title, optStr(o, "officeName"), "", "뉴스", "특징주", dt, ms, url))
        }
        val more = arr.length() >= NEWS_PAGE_SIZE && (total <= 0L || pg.toLong() * NEWS_PAGE_SIZE < total)
        return JSONObject().apply {
            put("items", items)
            put("hasMore", more)
        }
    }

    // 내 종목: 보유·관심 종목들의 최신 뉴스 + 공시(1페이지)를 합쳐 시간순 병합
    private fun fetchMyStockNews(wants: List<Pair<String, String>>, pg: Int): JSONObject {
        val items = ArrayList<JSONObject>()
        val seen = HashSet<String>()
        var anyNews = false
        for ((code, name) in wants) {
            var newsCount = 0
            try {
                val groups = fetchJsonArray("https://m.stock.naver.com/api/news/stock/$code?page=$pg&pageSize=10", 6000)
                anyNews = true
                for (i in 0 until groups.length()) {
                    val g = groups.optJSONObject(i) ?: continue
                    val its = g.optJSONArray("items") ?: continue
                    for (j in 0 until its.length()) {
                        val o = its.optJSONObject(j) ?: continue
                        val title = htmlUnescape(optStr(o, "title")).trim()
                        if (title.isEmpty()) continue
                        val id = "N:" + optStr(o, "id").ifEmpty { "$code:$title" }
                        if (!seen.add(id)) continue
                        val dt = optStr(o, "datetime")
                        val ms = parseDateTimeMs(dt)
                        val url = optStr(o, "mobileNewsUrl").ifEmpty { "https://m.stock.naver.com/domestic/stock/$code/news" }
                        items.add(newsItemJson(id, title, optStr(o, "officeName"), name.ifEmpty { code }, "뉴스", "", dt, ms, url))
                        newsCount++
                        if (newsCount >= 12) break
                    }
                    if (newsCount >= 12) break
                }
            } catch (_: Exception) {
            }
            if (pg == 1) {
                try {
                    val arr = fetchJsonArray("https://m.stock.naver.com/api/stock/$code/disclosure", 6000)
                    val lim = min(arr.length(), 10)
                    for (i in 0 until lim) {
                        val o = arr.optJSONObject(i) ?: continue
                        val title = htmlUnescape(optStr(o, "title")).trim()
                        if (title.isEmpty()) continue
                        val did = optStr(o, "disclosureId")
                        val id = "D:" + did.ifEmpty { "$code:$title" }
                        if (!seen.add(id)) continue
                        val dt = optStr(o, "datetime")
                        val ms = parseDateTimeMs(dt)
                        val url = if (did.isNotEmpty()) "https://m.stock.naver.com/domestic/stock/$code/notice/$did"
                        else "https://m.stock.naver.com/domestic/stock/$code/notice"
                        items.add(newsItemJson(id, title, "", name.ifEmpty { code }, "공시", "", dt, ms, url))
                    }
                } catch (_: Exception) {
                }
            }
        }
        items.sortByDescending { it.optLong("ms", 0L) }
        val out = JSONArray()
        for (it in items) out.put(it)
        return JSONObject().apply {
            put("items", out)
            put("hasMore", anyNews && items.isNotEmpty())
        }
    }

    // 포착 종목만 소수 호출 + 15분 캐시. 공시: m.stock.naver.com/api/stock/{code}/disclosure (JSONArray)
    // 뉴스: api.stock.naver.com/news/stock/{code}?page=1&pageSize=10 (JSONArray of groups{items})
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
    private fun updateDailyRecords(allHits: List<ScanHit>): JSONObject {
        val prefs = getSharedPreferences(SCAN_PREFS, MODE_PRIVATE)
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

        // 4-2) v1.7 체크 신호등 — 겹침(상위 8테마)·최근 확정 외인+기관 순매수 조회 후 점수 계산
        val hitCodes = allHits.map { it.code }.distinct()
        val investorTargets = allHits.sortedByDescending { it.rate }.map { it.code }.distinct().take(40)
        val investorMap = fetchInvestorNet(investorTargets)
        for (h in allHits) {
            h.overlap = h.code in lastTopThemeCodes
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
        val recordsJson = updateDailyRecords(allHits)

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
            put("records", recordsJson)
        }
    }

    companion object {
        private const val SCAN_PREFS = "scan_prefs"
        private const val CHANNEL_ID = "condition_alerts_chime_v2"
        private const val CHANNEL_ID_SILENT = "condition_alerts_muted_v2"
        private const val NOTIF_ID = 1401
        private const val REQ_POST_NOTIFICATIONS = 1402
        private const val TEST_NOTIF_ID = 1403
        private val KOREA_INVEST_PACKAGES = listOf(
            "com.truefriend.neosmartarenewal",
            "com.truefriend.smartnewa",
            "com.truefriend.neosmartareana",
            "com.truefriend.smart"
        )
        private const val AUTO_SCAN_TICK_MS = 5_000L
        private const val DOUBLE_BACK_EXIT_MS = 2000L // v2.0.7 루트에서 두 번 누르면 종료하는 시간 창
        private val SCAN_INTERVAL_SECS = listOf(10, 30, 60, 180, 300)
        private const val RISK_CACHE_MS = 15L * 60 * 1000
        private const val INVESTOR_CACHE_MS = 5L * 60 * 1000
        private const val STOCK_INFO_CACHE_MS = 60L * 1000
        private const val CANDLE_DAY_CACHE_MS = 5L * 60 * 1000
        private const val CANDLE_MIN_CACHE_MS = 30L * 1000
        private const val CANDLE_DAY_COUNT = 200
        private const val CANDLE_MIN_BARS = 120
        private const val NEWS_PAGE_SIZE = 20
        private const val CALENDAR_CACHE_MS = 5L * 60 * 1000

        // ----- v2.0 한국투자증권 OpenAPI (실전 잔고 조회 전용) -----
        private const val KIS_PREFS = "kis_prefs"
        private const val KIS_KEY_ALIAS = "leadingboard_kis_master_v1"
        private const val KIS_BASE = "https://openapi.koreainvestment.com:9443"
        private const val KIS_PATH_TOKEN = "/oauth2/tokenP"
        private const val KIS_PATH_BALANCE = "/uapi/domestic-stock/v1/trading/inquire-balance"
        private const val KIS_TR_ID_BALANCE = "TTTC8434R"
        private const val KIS_MAX_PAGES = 5
        private const val KIS_TOKEN_REFRESH_MARGIN_MS = 5L * 60 * 1000
        private const val KIS_PREF_APP_KEY = "kis_app_key"
        private const val KIS_PREF_APP_SECRET = "kis_app_secret"
        private const val KIS_PREF_CANO = "kis_account"
        private const val KIS_PREF_TOKEN = "kis_token"
        private const val KIS_PREF_TOKEN_EXP = "kis_token_exp"
        private const val KIS_PREF_TOKEN_ATTEMPT = "kis_token_attempt_at"
        private const val KIS_PREF_ENC_SUFFIX = "_enc"
        private val RISK_KEYWORDS = listOf(
            "유상증자", "전환사채", "투자경고", "투자위험", "단기과열", "매매거래정지",
            "감자", "상장폐지", "불성실공시", "최대주주 변경", "최대주주변경"
        )
        private val RISK_LATIN_REGEX = Regex("(?<![A-Za-z])(CB|BW)(?![A-Za-z])")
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
