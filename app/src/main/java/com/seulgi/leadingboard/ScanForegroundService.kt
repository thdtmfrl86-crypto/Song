package com.seulgi.leadingboard

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * v2.0.8 — 화면이 꺼지거나 압이 백그라운드에 있어도 조건검색을 계속 돌리는 포그라운드 서비스.
 *
 * - 상시 알림(채널 scan_service_status, IMPORTANCE_LOW · 무음): "오늘의 주도주 · 검색기 감시 중"
 *   본문: "주기 1분 · 최근 16:05 · 포착 시 알림" / 장외에는 "장외 대기 중 · 주기 1분 · 최근 16:05"
 *   알림의 [중지] 액션 → 자동검색 OFF 저장 + 서비스 종료 + 화면 토글 동기화
 * - 알림 터치 → MainActivity(SINGLE_TOP | CLEAR_TOP)
 * - 실제 스캔은 [ConditionScanner](MainActivity에서 추출한 Kotlin 엔진)를 그대로 호출한다. WebView JS 타이머 의존 없음.
 * - 주기는 '스캔 완료 후' 대기(10초 휴식 / 30초 / 1분 / 3분 / 5분) — 스캔이 겹치지 않는다.
 * - 평일 07:50~20:05 KST 밖(주말 포함)에는 네트워크 요청을 하지 않고 상태 문구만 "장외 대기 중"으로 갱신한다.
 */
class ScanForegroundService : Service() {

    @Volatile
    private var looping = false
    private var loopThread: Thread? = null

    @Volatile
    private var lastPostedStatus: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ConditionScanner.ensureAlertChannels(this)
        ConditionScanner.ensureStatusChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            stopByUser()
            return START_NOT_STICKY
        }
        val autoOn = getSharedPreferences(ConditionScanner.SCAN_PREFS, MODE_PRIVATE)
            .getBoolean("scan_auto", true)
        if (!autoOn) {
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        val text = statusText()
        lastStatusText = text
        lastPostedStatus = text
        try {
            startForeground(ConditionScanner.SCAN_STATUS_NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        ScanEvents.emitAutoScanState(true, true, text)
        ensureLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        looping = false
        isRunning = false
        try {
            loopThread?.interrupt()
        } catch (_: Exception) {
        }
        loopThread = null
        super.onDestroy()
    }

    // ----- 백그라운드 스캔 루프 -----

    private fun ensureLoop() {
        if (looping) return
        looping = true
        loopThread = Thread {
            try {
                while (looping) {
                    val prefs = getSharedPreferences(ConditionScanner.SCAN_PREFS, MODE_PRIVATE)
                    if (!prefs.getBoolean("scan_auto", true)) {
                        // 화면 밖에서 자동검색 OFF로 바뀐 경우 → 조용히 종료하고 UI에 알린다
                        stopByUser(alreadyOff = true)
                        break
                    }
                    setStatus(statusText())
                    if (!ConditionScanner.isAutoScanWindow()) {
                        sleepQuietly(10_000L)
                        continue
                    }
                    val waitMs = ConditionScanner.autoScanWaitMs(this)
                    val doneAt = ConditionScanner.lastScanDoneAt(this)
                    val remain = if (doneAt > 0L) waitMs - (System.currentTimeMillis() - doneAt) else 0L
                    if (remain > 400L) {
                        // 남은 대기 시간 동안 2초 단위로 쉬며 주기 변경·중지 요청을 빠르게 반영
                        sleepQuietly(min(remain, 2_000L))
                        continue
                    }
                    val latch = CountDownLatch(1)
                    val started = ConditionScanner.startScan(
                        this,
                        auto = true,
                        force = false,
                        onProgress = { obj -> ScanEvents.emitProgress(obj.toString()) },
                        onResult = { obj ->
                            ScanEvents.emitResult(obj.toString())
                            latch.countDown()
                        }
                    )
                    if (started) {
                        setStatus("주기 ${label()} · 검사 중 · 포착 시 알림")
                        latch.await(240, TimeUnit.SECONDS)
                        setStatus(statusText())
                    } else {
                        sleepQuietly(1_000L)
                    }
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            } finally {
                looping = false
            }
        }.apply {
            name = "ScanServiceLoop"
            isDaemon = true
            start()
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(maxOf(1L, ms))
        } catch (_: InterruptedException) {
        }
    }

    private fun label(): String =
        ConditionScanner.intervalLabel(ConditionScanner.scanIntervalSeconds(this))

    // "주기 1분 · 최근 16:05 · 포착 시 알림" / 장외 "장외 대기 중 · 주기 1분 · 최근 16:05"
    private fun statusText(): String {
        val label = label()
        val lastHm = ConditionScanner.lastScanTimeLabel(this)
        return if (ConditionScanner.isAutoScanWindow()) {
            "주기 $label · 최근 $lastHm · 포착 시 알림"
        } else {
            "장외 대기 중 · 주기 $label · 최근 $lastHm"
        }
    }

    private fun setStatus(text: String) {
        lastStatusText = text
        if (text == lastPostedStatus) return
        lastPostedStatus = text
        try {
            NotificationManagerCompat.from(this)
                .notify(ConditionScanner.SCAN_STATUS_NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
        ScanEvents.emitServiceStatus(text)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 10, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ScanForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this, 11, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, ConditionScanner.SCAN_STATUS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_scan)
            .setContentTitle(TITLE)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(contentPi)
            .addAction(R.drawable.ic_stat_scan, "중지", stopPi)
            .build()
    }

    // 알림 [중지] 버튼 또는 외부 OFF 감지 → 자동검색 OFF 저장 + 서비스 종료 + 화면 토글 동기화
    private fun stopByUser(alreadyOff: Boolean = false) {
        if (!alreadyOff) {
            getSharedPreferences(ConditionScanner.SCAN_PREFS, MODE_PRIVATE)
                .edit().putBoolean("scan_auto", false).apply()
        }
        looping = false
        lastStatusText = "자동검색 OFF"
        ScanEvents.emitAutoScanState(false, false, "자동검색 OFF")
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    companion object {
        const val ACTION_START = "com.seulgi.leadingboard.action.SCAN_SERVICE_START"
        const val ACTION_STOP = "com.seulgi.leadingboard.action.SCAN_SERVICE_STOP"
        const val TITLE = "오늘의 주도주 · 검색기 감시 중"

        // 프로세스 안에서 서비스가 살아 있는지 즉시 확인하는 플래그 (같은 프로세스의 서비스·액티비티 공유)
        @Volatile
        var isRunning: Boolean = false
            private set

        // 마지막 상태 문구 (UI 메타 줄 표시용)
        @Volatile
        var lastStatusText: String = ""

        // 반환값: 시작 요청을 보냈으면 true. Android 13+ 알림 권한이 없으면 false(권한은 MainActivity가 요청).
        fun start(context: Context): Boolean {
            val app = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            return try {
                val i = Intent(app, ScanForegroundService::class.java).apply { action = ACTION_START }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(i) else app.startService(i)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.applicationContext.stopService(Intent(context.applicationContext, ScanForegroundService::class.java))
            } catch (_: Exception) {
            }
            isRunning = false
        }
    }
}

/**
 * v2.0.8 — 백그라운드 검색기(서비스)와 화면(MainActivity) 사이의 같은 프로세스 이벤트 버스.
 * 서비스가 스캔 결과·진행률·자동검색 상태를 올리면 MainActivity가 window.onScanData / onScanProgress /
 * onAutoScanState 로 WebView JS에 전달한다. (같은 프로세스라 BroadcastReceiver 없이 바로 전달)
 */
interface ScanEventsListener {
    fun onScanProgress(json: String)
    fun onScanResult(json: String)
    fun onAutoScanState(on: Boolean, serviceActive: Boolean, statusText: String)
    fun onServiceStatus(text: String)
}

object ScanEvents {
    @Volatile
    var listener: ScanEventsListener? = null

    @Volatile
    var lastResultJson: String = ""

    @Volatile
    var lastProgressJson: String = ""

    @Volatile
    var lastResultAt: Long = 0L

    fun emitProgress(json: String) {
        lastProgressJson = json
        try {
            listener?.onScanProgress(json)
        } catch (_: Exception) {
        }
    }

    fun emitResult(json: String) {
        lastResultJson = json
        lastResultAt = System.currentTimeMillis()
        try {
            listener?.onScanResult(json)
        } catch (_: Exception) {
        }
    }

    fun emitAutoScanState(on: Boolean, serviceActive: Boolean, statusText: String = "") {
        try {
            listener?.onAutoScanState(on, serviceActive, statusText)
        } catch (_: Exception) {
        }
    }

    fun emitServiceStatus(text: String) {
        try {
            listener?.onServiceStatus(text)
        } catch (_: Exception) {
        }
    }
}
