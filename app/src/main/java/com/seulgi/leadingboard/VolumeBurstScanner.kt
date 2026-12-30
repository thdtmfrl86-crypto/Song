package com.seulgi.leadingboard

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * v2.0.9 — ⚡ 실시간 거래량 폭발 (5분봉 기준).
 *
 * "오전에 터지고 오후에 조용한 종목"이 누적 거래량 순위에 남지 않도록, 당일 누적 거래량이 아니라
 * **지금 막 터진 최근 5분봉**을 본다.
 *
 *  1) 후보 풀: KOSPI·KOSDAQ 시총 상위(marketValue 1~2페이지) + 상승률 상위(up 1페이지) — 앱이 이미 쓰는 네이버 공개 API.
 *     ETF/ETN/스팩/리츠/우선주/거래정지/관리종목(거래 불가 상태)은 제외하고, 당일 누적 거래대금 ≥ 100억만 남긴다.
 *  2) 시장별 거래대금 상위 30종목(최대 60종목)만 분봉 API(api.stock.naver.com/chart/domestic/item/{code}/minute — 앱 차트와 같은 엔드포인트)를
 *     12스레드로 병렬 조회한다. 응답은 당일 1분봉(09:00~)이라 JS의 bucketMinuteBars와 같은 규칙(floor(분/5)*5)으로 5분봉을 묶는다.
 *  3) 최근 5분봉 24개(직전 2봉 + 평균용 20봉 + 여유)만 JSON으로 내려보내고, 최종 필터(≥2.5x)·정렬·렌더링은 JS가 한다
 *     (JS: computeVolumeBurst — 최근 2개 5분봉 중 큰 봉 / 그 직전 20개 5분봉 평균 ≥ 2.5x, 실시간 중에는 15분 넘은 묵은 급증 제외).
 *
 * 개인 키·계좌·보유 종목 없이 네이버 공개 시세만 사용한다. 100% 조회 전용.
 */
object VolumeBurstScanner {

    const val MIN_TV_EOK = 100L        // 당일 누적 거래대금 하한 (억)
    const val MIN_SPIKE_X = 2.5       // 최근 5분봉 / 직전 20봉 평균 배수 하한
    const val MAX_PER_MARKET = 30      // 시장별 분봉 조회 상위 종목 수 (최대 60종목)
    const val BARS5_KEEP = 24          // JS로 내려보내는 최근 5분봉 개수
    private const val POOL_PAGES = 2   // marketValue 페이지 수 (50종목/페이지)

    private val kst: TimeZone = TimeZone.getTimeZone("Asia/Seoul")
    private val running = AtomicBoolean(false)
    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        12, 12, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }
    private val EXCLUDE_KEYWORDS = listOf(
        "스팩", "리츠", "KODEX", "TIGER", "ACE", "SOL", "RISE", "PLUS", "HANARO", "ETF", "ETN"
    )
    private val PREFERRED_SUFFIX = Regex("우[A-Z]?$")

    private data class PoolStock(
        val code: String,
        val name: String,
        val market: String,
        val price: Long,
        val rate: Double,
        val tvEok: Long,
        val vol: Long
    )

    private data class MinBar(
        val d: String,      // YYYYMMDDHHMM
        val hh: Int,
        val mm: Int,
        val o: Double,
        val h: Double,
        val l: Double,
        val c: Double,
        val v: Long,        // 그 분 거래량 (누적 응답이면 차분)
        val vw: Double      // 그 분까지의 당일 누적 VWAP
    )

    fun isRunning(): Boolean = running.get()

    fun startScan(onResult: (JSONObject) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return false
        executor.execute {
            try {
                onResult(buildVolumeBurst())
            } catch (e: Exception) {
                onResult(JSONObject().apply {
                    put("ok", false)
                    put("error", e.message ?: "거래량 폭발 조회에 실패했어")
                })
            } finally {
                running.set(false)
            }
        }
        return true
    }

    private fun buildVolumeBurst(): JSONObject {
        val now = System.currentTimeMillis()

        // 1) 후보 풀: 시총 상위(marketValue) + 상승률 상위(up) — 앱이 이미 쓰는 네이버 공개 API
        val poolSpecs = ArrayList<Pair<String, String>>() // url to market
        for (market in listOf("KOSPI", "KOSDAQ")) {
            for (page in 1..POOL_PAGES) {
                poolSpecs.add(("https://m.stock.naver.com/api/stocks/marketValue/$market?page=$page&pageSize=50") to market)
            }
            poolSpecs.add(("https://m.stock.naver.com/api/stocks/up/$market?page=1&pageSize=100") to market)
        }
        val poolFutures = poolSpecs.map { (url, _) ->
            executor.submit(Callable {
                try {
                    fetchJson(url, 8000)
                } catch (_: Exception) {
                    null
                }
            })
        }
        val pool = LinkedHashMap<String, PoolStock>()
        var okPools = 0
        for (i in poolSpecs.indices) {
            val data = try {
                poolFutures[i].get(20, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            } ?: continue
            okPools++
            val market = poolSpecs[i].second
            val arr = data.optJSONArray("stocks") ?: continue
            for (j in 0 until arr.length()) {
                val s = arr.optJSONObject(j) ?: continue
                val code = optStr(s, "itemCode")
                if (code.isEmpty() || !code.matches(Regex("^[0-9A-Za-z]{6}$")) || pool.containsKey(code)) continue
                val name = optStr(s, "stockName").trim()
                if (name.isEmpty() || isExcludedName(name)) continue
                val endType = optStr(s, "stockEndType")
                if (endType.isNotEmpty() && endType != "stock") continue // ETF/ETN/리츠 등 파생·집합 상품 제외
                val stopCode = optStr(s.optJSONObject("tradeStopType"), "code", "1")
                if (stopCode.isNotEmpty() && stopCode != "1") continue // 거래정지·단기과열 등 제외
                val tradable = optStr(s, "tradableStatusCode")
                if (tradable.isNotEmpty() && tradable != "ok") continue // 관리·불가 종목 제외
                val price = parseLong(s.opt("closePrice"))
                if (price <= 0L) continue
                val tvEok = parseTvEok(s.opt("accumulatedTradingValue"))
                if (tvEok < MIN_TV_EOK) continue
                val vol = parseLong(s.opt("accumulatedTradingVolume"))
                val rate = parseDouble(s.opt("fluctuationsRatio"))
                pool[code] = PoolStock(code, name, market, price, rate, tvEok, vol)
            }
        }
        if (okPools == 0) throw IOException("후보 종목 목록을 불러오지 못했어")

        // 2) 시장별 거래대금 상위 30종목만 분봉 조회 (최대 60종목 · 12스레드 병렬)
        val targets = ArrayList<PoolStock>()
        for (market in listOf("KOSPI", "KOSDAQ")) {
            pool.values
                .filter { it.market == market }
                .sortedWith(compareByDescending<PoolStock> { it.tvEok }.thenByDescending { it.rate })
                .take(MAX_PER_MARKET)
                .forEach { targets.add(it) }
        }
        val barFutures = targets.map { t ->
            executor.submit(Callable {
                val bars = try {
                    fetchBars5(t.code)
                } catch (_: Exception) {
                    null
                }
                Pair(t, bars)
            })
        }
        val cands = JSONArray()
        for (f in barFutures) {
            val pair = try {
                f.get(30, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            } ?: continue
            val t = pair.first
            val bars = pair.second
            cands.put(JSONObject().apply {
                put("code", t.code)
                put("name", t.name)
                put("market", t.market)
                put("price", t.price)
                put("rate", round2(t.rate))
                put("tvEok", t.tvEok)
                put("vol", t.vol)
                put("bars5", bars ?: JSONArray())
            })
        }

        return JSONObject().apply {
            put("ok", true)
            put("at", now)
            put("time", SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = kst }.format(Date(now)))
            put("minTvEok", MIN_TV_EOK)
            put("minSpike", MIN_SPIKE_X)
            put("poolCount", pool.size)
            put("scanned", targets.size)
            put("candidates", cands)
        }
    }

    private fun isExcludedName(name: String): Boolean {
        val upper = name.uppercase(Locale.ROOT)
        for (k in EXCLUDE_KEYWORDS) {
            if (k.uppercase(Locale.ROOT) in upper) return true
        }
        if (PREFERRED_SUFFIX.containsMatchIn(name)) return true // 우선주(우/우B)
        if (name.contains("관리종목")) return true
        return false
    }

    // 당일 1분봉 → 5분봉(벽시계 버킷 floor(분/5)*5) 최근 BARS5_KEEP개.
    //  · 1분봉 거래량 해석은 loadMinuteCandles와 같은 규칙: 같은 날짜 안에서 줄어들면 '분당 거래량', 한 번도 안 줄면 누적 → 차분.
    //  · 각 5분봉의 vw = 그 버킷 마지막 1분봉의 당일 누적 VWAP (JS의 bucketMinuteBars와 동일).
    private fun fetchBars5(code: String): JSONArray? {
        val arr = fetchJsonArray("https://api.stock.naver.com/chart/domestic/item/$code/minute", 8000)
        val raw = ArrayList<MinBar>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dt = optStr(o, "localDateTime")
            if (dt.length < 12) continue
            val op = parseDouble(o.opt("openPrice"), 0.0)
            val hi = parseDouble(o.opt("highPrice"), 0.0)
            val lo = parseDouble(o.opt("lowPrice"), 0.0)
            val cp = parseDouble(o.opt("currentPrice"), 0.0)
            if (cp <= 0.0 || hi <= 0.0 || lo <= 0.0) continue
            val hh = dt.substring(8, 10).toIntOrNull() ?: continue
            val mm = dt.substring(10, 12).toIntOrNull() ?: continue
            val v = max(0L, parseLong(o.opt("accumulatedTradingVolume"), 0L))
            raw.add(MinBar(dt.substring(0, 12), hh, mm, op, hi, lo, cp, v, 0.0))
        }
        if (raw.isEmpty()) return null

        var sameDayPairs = 0
        var decreases = 0
        for (k in 1 until raw.size) {
            if (raw[k].d.substring(0, 8) == raw[k - 1].d.substring(0, 8)) {
                sameDayPairs++
                if (raw[k].v < raw[k - 1].v) decreases++
            }
        }
        val cumulative = sameDayPairs > 0 && decreases == 0

        val mins = ArrayList<MinBar>()
        var cumPV = 0.0
        var cumV = 0.0
        var prevDate = ""
        var prevVol = 0L
        for (b in raw) {
            val d8 = b.d.substring(0, 8)
            if (d8 != prevDate) {
                prevDate = d8
                prevVol = 0L
                cumPV = 0.0
                cumV = 0.0
            }
            val dv: Long = if (cumulative) {
                val x = max(0L, b.v - prevVol)
                prevVol = b.v
                x
            } else {
                b.v
            }
            val tp = (b.h + b.l + b.c) / 3.0
            cumPV += tp * dv
            cumV += dv
            val vw = if (cumV > 0.0) cumPV / cumV else b.c
            mins.add(b.copy(v = dv, vw = vw))
        }

        val out = ArrayList<JSONObject>()
        var cur: JSONObject? = null
        var curKey = ""
        for (b in mins) {
            val mod = (b.hh * 60 + b.mm) / 5 * 5
            val key = b.d.substring(0, 8) + String.format(Locale.US, "%02d%02d", mod / 60, mod % 60)
            if (cur == null || key != curKey) {
                val obj = JSONObject().apply {
                    put("d", key)
                    put("o", round2(b.o))
                    put("h", round2(b.h))
                    put("l", round2(b.l))
                    put("c", round2(b.c))
                    put("v", b.v)
                    put("vw", Math.round(b.vw * 10.0) / 10.0)
                }
                out.add(obj)
                cur = obj
                curKey = key
            } else {
                val c0 = cur!!
                c0.put("h", round2(max(c0.optDouble("h", b.h), b.h)))
                c0.put("l", round2(min(c0.optDouble("l", b.l), b.l)))
                c0.put("c", round2(b.c))
                c0.put("v", c0.optLong("v", 0L) + b.v)
                c0.put("vw", Math.round(b.vw * 10.0) / 10.0)
            }
        }
        val bars = JSONArray()
        val from = max(0, out.size - BARS5_KEEP)
        for (i in from until out.size) bars.put(out[i])
        return bars
    }

    // ---------------------------------------------------------------------
    // 네이버 공개 API 헬퍼 (ConditionScanner·MainActivity와 같은 방식)
    // ---------------------------------------------------------------------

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

    // accumulatedTradingValue 는 백만원 단위 문자열(예: "1,912,877" = 1조 9,128억 → 19,128억)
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
}
