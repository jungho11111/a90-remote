package com.jjanggyu.a90remote.host

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jjanggyu.a90remote.MainActivity
import com.jjanggyu.a90remote.R

/**
 * 화면 캡처 + WebSocket 서버를 함께 돌리는 포그라운드 서비스.
 *
 * 안드로이드 14부터는 MediaProjection을 얻기 전에 mediaProjection 타입의
 * 포그라운드 서비스가 먼저 떠 있어야 하고, createVirtualDisplay 전에
 * MediaProjection.Callback 등록이 필수라서 순서를 그렇게 맞춰 두었다.
 */
class ScreenShareService : Service(), RemoteServer.Listener {

    companion object {
        private const val TAG = "A90Share"
        const val ACTION_START = "com.jjanggyu.a90remote.action.START"
        const val ACTION_STOP = "com.jjanggyu.a90remote.action.STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val CHANNEL_ID = "a90_remote_sharing"
        private const val NOTIFICATION_ID = 4101

        /** 썸네일 크기/화질(바둑판 보기) */
        private const val THUMB_LONG_SIDE = 480
        private const val THUMB_QUALITY = 50

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenShareService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w(TAG, "start failed", t)
                HostState.error = "화면 공유 서비스를 시작하지 못했어요"
                HostState.publish()
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, ScreenShareService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var projection: MediaProjection? = null

    @Volatile
    private var capture: ScreenCapture? = null

    @Volatile
    private var server: RemoteServer? = null

    private var notificationManager: NotificationManager? = null

    @Volatile
    private var destroying = false

    /** 화면이 꺼져 있으면 접속 순간 잠깐 켜서 화면이 실제로 흐르게 한다. */
    private var wakeLock: PowerManager.WakeLock? = null

    /** 송출 중 화면 자동 꺼짐 방지용 보조 WakeLock (S22 U 등 안드로이드 14+에서 화면 꺼짐 시 송출 중단 방지). */
    private var streamingWakeLock: PowerManager.WakeLock? = null

    /** 화면 유지의 보조: CPU가 잠들지 않게 */
    private var streamingCpuWakeLock: PowerManager.WakeLock? = null

    /**
     * 화면 자동 꺼짐 방지의 1차 수단.
     * 2×2 크기·alpha 0.05(실제 픽셀 argb(13,0,0,0))의 TYPE_APPLICATION_OVERLAY 창에 FLAG_KEEP_SCREEN_ON을
     * 달아 둔다. 완전 투명(alpha 0)이면 원UI 6+가 "안 보이는 창"으로 판단해 무시하므로 육안으론
     * 보이지 않을 정도의 픽셀만 그린다. 접근성 서비스가 살아 있으면 TYPE_ACCESSIBILITY_OVERLAY를 먼저 쓴다.
     */
    private var keepScreenOverlay: View? = null

    private val fpsTicker = object : Runnable {
        override fun run() {
            capture?.let { HostState.fps = it.fps }
            HostState.publish()
            guardTicks++
            // 밝기는 시스템이 이따금 되돌려 놓을 수 있어서 5초에 한 번 다시 맞춘다.
            // 화면 유지 오버레이도 같이 확인해, 권한을 나중에 켜거나 시스템이 떼어 가면 다시 붙인다.
            if (guardTicks % 5 == 0) {
                BrightnessGuard.apply(this@ScreenShareService)
                ensureKeepScreenOverlay()
            }
            if (!destroying) mainHandler.postDelayed(this, 1000L)
        }
    }

    /** 보호 기능(볼륨·밝기)을 몇 초마다 다시 적용할지 세는 카운터 */
    private var guardTicks = 0

    private val releaseWakeLock = object : Runnable {
        override fun run() {
            try {
                val lock = wakeLock
                wakeLock = null
                if (lock != null && lock.isHeld) lock.release()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode != Activity.RESULT_OK || data == null) {
                    HostState.error = "화면 공유 권한을 받지 못했어요"
                    HostState.publish()
                    stopSelf()
                    return START_NOT_STICKY
                }
                // 안드로이드 14+ : getMediaProjection 호출 전에 포그라운드 서비스가 먼저여야 한다.
                startForegroundCompat()
                // 두 번 눌러 중복 시작한 경우 이전 세션을 먼저 정리한다.
                teardownSession()
                startSession(resultCode, data)
            }

            ACTION_STOP -> stopSelf()

            else -> if (HostState.streaming) startForegroundCompat()
        }
        return START_NOT_STICKY
    }

    private fun startSession(resultCode: Int, data: Intent) {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.w(TAG, "getMediaProjection failed", t)
            null
        }
        if (mediaProjection == null) {
            HostState.error = "화면 공유를 시작하지 못했어요"
            HostState.publish()
            stopSelf()
            return
        }

        projection = mediaProjection
        try {
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // 이미 새 세션으로 바뀐 뒤라면 무시한다.
                    if (projection !== mediaProjection) return
                    if (!destroying) mainHandler.post { stopSelf() }
                }
            }, mainHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "registerCallback failed", t)
        }

        HostState.streaming = true
        HostState.clients = 0
        HostState.captureWidth = 0
        HostState.captureHeight = 0
        HostState.fps = 0
        HostState.error = null
        HostState.publish()
        acquireStreamingWakeLock()

        val newCapture = ScreenCapture(
            context = this,
            projection = mediaProjection,
            onConfig = { config -> server?.sendConfig(config) },
            onFrame = { frame -> server?.sendVideo(frame) },
            onSizeChanged = { width, height ->
                if (HostState.captureWidth != width || HostState.captureHeight != height) {
                    // 이전 설정 패킷은 더 이상 맞지 않는다. 새 설정은 곧 onConfig로 온다.
                    server?.clearConfig()
                }
                HostState.captureWidth = width
                HostState.captureHeight = height
                HostState.publish()
            },
            onError = { message ->
                HostState.error = message
                HostState.publish()
            }
        )
        newCapture.qualityLongSide = HostPrefs.longSide(this)
        newCapture.paused = true
        capture = newCapture
        newCapture.start()

        mainHandler.removeCallbacks(fpsTicker)
        mainHandler.postDelayed(fpsTicker, 1000L)

        // 송출 중 공기계 보호: 볼륨 0 고정 · 화면 최저 밝기
        guardTicks = 0
        if (HostPrefs.isVolumeLockEnabled(this)) {
            MediaVolumeGuard.start(this)
        }
        BrightnessGuard.apply(this)

        // 지난번에 켜 둔 글자 인식(OCR) 자동 클릭이 있으면 같이 살린다.
        if (HostPrefs.isOcrEnabled(this)) {
            OcrAutoRunner.start(this, HostPrefs.ocrKeywords(this))
        }

        val newServer = RemoteServer(
            port = HostPrefs.port(this),
            pinProvider = { HostPrefs.requiredPin(this) },
            listener = this
        )
        server = newServer
        try {
            newServer.start()
        } catch (t: Throwable) {
            Log.w(TAG, "server start failed", t)
            HostState.error = "서버 시작 실패(포트 ${HostPrefs.port(this)}): ${t.message}"
            HostState.publish()
        }
    }

    // RemoteServer.Listener
    override fun onViewerCountChanged(count: Int) {
        HostState.clients = count
        capture?.paused = count == 0
        if (count > 0) wakeScreenBriefly() else releaseScreenWake()
        HostState.publish()
        updateNotification()
    }

    override fun onViewerStarted() {
        // 설정 패킷을 한 번 더 확실히 보내고, 인코더에 키프레임을 요청해 첫 화면부터 풀리게 한다.
        capture?.latestConfig?.let { server?.sendConfig(it) }
        capture?.requestSyncFrame()
    }

    override fun onSnapshotRequest(respond: (ByteArray?) -> Unit) {
        val service = RemoteAccessibilityService.instance
        if (service == null) {
            respond(null)
            return
        }
        service.captureThumbnail(THUMB_LONG_SIDE, THUMB_QUALITY) { jpeg -> respond(jpeg) }
    }

    override fun onTap(x: Double, y: Double) {
        val service = RemoteAccessibilityService.instance
        if (service == null) {
            reportAccessibilityOff()
            return
        }
        service.tap(x, y)
    }

    override fun onSwipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long) {
        val service = RemoteAccessibilityService.instance
        if (service == null) {
            reportAccessibilityOff()
            return
        }
        service.swipe(x1, y1, x2, y2, durationMs)
    }

    override fun onTouchDown(x: Double, y: Double) {
        val service = RemoteAccessibilityService.instance
        if (service == null) {
            reportAccessibilityOff()
            return
        }
        service.touchDown(x, y)
    }

    override fun onTouchMove(x: Double, y: Double) {
        val service = RemoteAccessibilityService.instance ?: return
        service.touchMove(x, y)
    }

    override fun onTouchUp(x: Double, y: Double) {
        val service = RemoteAccessibilityService.instance ?: return
        service.touchUp(x, y)
    }

    override fun onAction(name: String) {
        val service = RemoteAccessibilityService.instance
        if (service == null) {
            reportAccessibilityOff()
            return
        }
        when (name) {
            "back" -> service.globalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> service.globalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "recents" -> service.globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        }
    }

    override fun onQualityRequest(longSide: Int) {
        HostPrefs.setLongSide(this, longSide)
        capture?.qualityLongSide = longSide
    }

    override fun onOcrRequest(enabled: Boolean?, keywords: String?) {
        if (keywords != null) {
            HostPrefs.setOcrKeywords(this, keywords)
            OcrAutoRunner.updateKeywords(keywords)
        }
        if (enabled != null) {
            HostPrefs.setOcrEnabled(this, enabled)
            if (enabled) {
                if (RemoteAccessibilityService.instance == null) {
                    HostPrefs.setOcrEnabled(this, false)
                    HostState.error = "공기계에서 접근성(A90 Remote Control)이 꺼져 있어요"
                    HostState.publish()
                    server?.sendTextToAll("""{"type":"ocr","enabled":false,"error":"accessibility"}""")
                    return
                }
                OcrAutoRunner.start(this, HostPrefs.ocrKeywords(this))
            } else {
                OcrAutoRunner.stop()
            }
        }
        val state = HostPrefs.isOcrEnabled(this)
        val json = """{"type":"ocr","enabled":$state,"hits":${OcrAutoRunner.hits}}"""
        server?.sendTextToAll(json)
        HostState.publish()
    }

    override fun onServerError(message: String) {
        HostState.error = message
        HostState.publish()
    }

    private fun reportAccessibilityOff() {
        HostState.error = "공기계에서 접근성(A90 Remote Control)이 꺼져 있어요"
        HostState.publish()
    }

    /**
     * 접속한 순간 화면이 꺼져 있으면 3초만 강제로 켠다.
     * (화면이 꺼진 채로는 캡처가 검게 나와서 "연결됐는데 화면이 안 보인다"가 되기 때문)
     */
    private fun wakeScreenBriefly() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (power.isInteractive) return
            releaseScreenWake()
            @Suppress("DEPRECATION")
            val lock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "A90Remote:wake"
            )
            lock.setReferenceCounted(false)
            lock.acquire(3000L)
            wakeLock = lock
            mainHandler.removeCallbacks(releaseWakeLock)
            mainHandler.postDelayed(releaseWakeLock, 3200L)
        } catch (t: Throwable) {
            Log.w(TAG, "wake lock failed", t)
        }
    }

    private fun releaseScreenWake() {
        mainHandler.removeCallbacks(releaseWakeLock)
        try {
            val lock = wakeLock
            wakeLock = null
            if (lock != null && lock.isHeld) lock.release()
        } catch (_: Throwable) {
        }
    }

    private fun acquireStreamingWakeLock() {
        // 1차: 투명 오버레이 창(FLAG_KEEP_SCREEN_ON) — 오버레이 권한이 있을 때만 붙는다.
        ensureKeepScreenOverlay()
        // 2차 백업: 예전 방식 WakeLock. 오버레이 권한이 없는 기기(A90 등)에서도 기존처럼 동작한다.
        try {
            releaseStreamingWakeLock()
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val lock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "A90Remote:streaming"
            )
            lock.setReferenceCounted(false)
            lock.acquire()
            streamingWakeLock = lock
        } catch (t: Throwable) {
            Log.w(TAG, "streaming wake lock failed", t)
        }
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            val cpuLock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "A90Remote:streaming-cpu"
            )
            cpuLock.setReferenceCounted(false)
            cpuLock.acquire()
            streamingCpuWakeLock = cpuLock
        } catch (t: Throwable) {
            Log.w(TAG, "streaming cpu wake lock failed", t)
        }
    }

    private fun releaseStreamingWakeLock() {
        try {
            val lock = streamingWakeLock
            streamingWakeLock = null
            if (lock != null && lock.isHeld) lock.release()
        } catch (_: Throwable) {
        }
        try {
            val lock = streamingCpuWakeLock
            streamingCpuWakeLock = null
            if (lock != null && lock.isHeld) lock.release()
        } catch (_: Throwable) {
        }
    }

    private fun canDrawOverlays(): Boolean = try {
        Settings.canDrawOverlays(this)
    } catch (_: Throwable) {
        false
    }

    /** 오버레이 권한 상태에 맞춰 화면 유지 창을 붙이거나 뗀다. 여러 번 불러도 안전하다. */
    private fun ensureKeepScreenOverlay() {
        if (destroying) {
            removeKeepScreenOverlay()
            return
        }
        // 시스템이 창을 떼어 간 경우(권한 회수 등) 레퍼런스를 버리고 다시 시도한다.
        if (keepScreenOverlay != null && !keepScreenOverlay!!.isAttachedToWindow) {
            keepScreenOverlay = null
        }
        // 1순위: 접근성 서비스가 연결돼 있으면 TYPE_ACCESSIBILITY_OVERLAY (SYSTEM_ALERT_WINDOW 없이도 붙는 신뢰 창).
        if (RemoteAccessibilityService.instance != null &&
            RemoteAccessibilityService.attachKeepScreenOverlayViaAccessibility()
        ) {
            removeAppKeepScreenOverlay()
            return
        }
        // 2순위(접근성 서비스가 없거나 실패): TYPE_APPLICATION_OVERLAY — 오버레이 권한이 있을 때만 붙는다.
        if (!canDrawOverlays()) {
            removeAppKeepScreenOverlay()
            return
        }
        if (keepScreenOverlay == null) attachKeepScreenOverlay()
    }

    private fun attachKeepScreenOverlay() {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(this)
            // 완전 투명이면 WindowManager가 "안 보이는 창"으로 보고 FLAG_KEEP_SCREEN_ON을 무시하므로
            // 육안으론 안 보이는 정도의 픽셀(argb(13,0,0,0))을 실제로 그린다.
            view.setBackgroundColor(android.graphics.Color.argb(13, 0, 0, 0))
            view.keepScreenOn = true
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                2,
                2,
                type,
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0.05f
            }
            wm.addView(view, params)
            keepScreenOverlay = view
        } catch (t: Throwable) {
            // 에러 UI(HostState.error)는 건드리지 않는다. 5초 주기로 ensureKeepScreenOverlay가 다시 시도한다.
            Log.w(TAG, "keep-screen overlay add failed", t)
            keepScreenOverlay = null
        }
    }

    private fun removeAppKeepScreenOverlay() {
        val view = keepScreenOverlay
        keepScreenOverlay = null
        if (view == null) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        } catch (t: Throwable) {
            Log.w(TAG, "keep-screen overlay remove failed", t)
        }
    }

    private fun removeKeepScreenOverlay() {
        removeAppKeepScreenOverlay()
        try {
            RemoteAccessibilityService.detachKeepScreenOverlayViaAccessibility()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        destroying = true
        mainHandler.removeCallbacks(fpsTicker)
        releaseScreenWake()

        // 보호 기능을 원래 값으로 되돌린다(볼륨·밝기).
        try {
            MediaVolumeGuard.stop(this)
        } catch (_: Throwable) {
        }
        try {
            BrightnessGuard.restore(this)
        } catch (_: Throwable) {
        }
        try {
            OcrAutoRunner.stop()
        } catch (_: Throwable) {
        }

        teardownSession()

        HostState.streaming = false
        HostState.clients = 0
        HostState.captureWidth = 0
        HostState.captureHeight = 0
        HostState.fps = 0
        HostState.publish()

        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    /**
     * 캡처·서버·MediaProjection을 모두 내린다. 필드에서 먼저 떼어내야
     * MediaProjection.onStop 콜백이 서비스를 스스로 종료하지 않는다.
     */
    private fun teardownSession() {
        releaseStreamingWakeLock()
        removeKeepScreenOverlay()
        val screenCapture = capture
        capture = null
        screenCapture?.stop()

        val remoteServer = server
        server = null
        remoteServer?.stop()

        val mediaProjection = projection
        projection = null
        try {
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun createChannel() {
        try {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "화면 공유",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "다른 폰으로 화면을 보내는 동안 표시돼요"
                setShowBadge(false)
            }
            notificationManager?.createNotificationChannel(channel)
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_share)
            .setContentTitle("화면 공유 중 (H.264)")
            .setContentText("연결 ${HostState.clients}대 · 포트 ${HostPrefs.port(this)}")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, "중지", stopPending)
            .build()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground with type failed, retrying plain", t)
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {
            }
        }
    }

    private fun updateNotification() {
        if (!HostState.streaming) return
        try {
            notificationManager?.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }
}
