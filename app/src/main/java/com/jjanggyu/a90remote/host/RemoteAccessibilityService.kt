package com.jjanggyu.a90remote.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 다른 폰에서 온 정규화 좌표(0..1)를 실제 화면 좌표로 바꿔 제스처를 주입한다.
 * 화면 내용은 읽지 않는다(canRetrieveWindowContent=false).
 */
class RemoteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, RemoteAccessibilityService::class.java)
            val stored = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(stored)
            for (entry in splitter) {
                val cn = ComponentName.unflattenFromString(entry) ?: continue
                if (cn.packageName == expected.packageName && cn.className == expected.className) {
                    return true
                }
            }
            return false
        }

        private const val TAG = "A90A11y"
        private const val THUMBNAIL_INTERVAL_MS = 400L

        fun openSettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (_: Throwable) {
            }
        }

        /**
         * 접근성 서비스가 연결돼 있으면 TYPE_ACCESSIBILITY_OVERLAY 창으로 화면 유지 창을 붙인다.
         * 접근성 토큰으로 붙는 신뢰 창이라 SYSTEM_ALERT_WINDOW 권한 없이도 되고,
         * 원UI 6+에서도 "보이는 창"으로 인정돼 FLAG_KEEP_SCREEN_ON이 무시되지 않는다.
         */
        fun attachKeepScreenOverlayViaAccessibility(): Boolean {
            val service = instance ?: return false
            return service.attachKeepScreenOverlay()
        }

        fun detachKeepScreenOverlayViaAccessibility() {
            instance?.removeKeepScreenOverlay()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        HostState.publish()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        removeKeepScreenOverlay()
        if (instance === this) instance = null
        HostState.publish()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        removeKeepScreenOverlay()
        if (instance === this) instance = null
        HostState.publish()
        super.onDestroy()
    }

    /** TYPE_ACCESSIBILITY_OVERLAY 화면 유지 창(2×2, alpha 0.05). 접근성 서비스가 살아 있을 때만 붙는다. */
    private var keepScreenView: View? = null

    private fun attachKeepScreenOverlay(): Boolean {
        val existing = keepScreenView
        if (existing != null && existing.isAttachedToWindow) return true
        if (existing != null) keepScreenView = null
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(this)
            // 완전 투명(alpha=0)이면 시스템이 "안 보이는 창"으로 보고 KEEP_SCREEN_ON을 무시하므로
            // 육안으론 안 보이는 정도의 실제 픽셀을 그린다.
            view.setBackgroundColor(android.graphics.Color.argb(13, 0, 0, 0))
            view.keepScreenOn = true
            val params = WindowManager.LayoutParams(
                2,
                2,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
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
            keepScreenView = view
            true
        } catch (t: Throwable) {
            Log.w(TAG, "a11y keep-screen overlay add failed", t)
            keepScreenView = null
            false
        }
    }

    private fun removeKeepScreenOverlay() {
        val view = keepScreenView
        keepScreenView = null
        if (view == null) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        } catch (t: Throwable) {
            Log.w(TAG, "a11y keep-screen overlay remove failed", t)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 화면 내용은 보지 않는다.
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastStrokeX = 0f
    private var lastStrokeY = 0f

    /** 썸네일은 안드로이드가 1초에 3장 정도로 제한한다(takeScreenshot). 그 안쪽으로 맞춘다. */
    private var lastThumbnailAt = 0L
    private var pendingThumbnail: (() -> Unit)? = null

    override fun onInterrupt() {
    }

    fun touchDown(nx: Double, ny: Double) {
        mainHandler.post {
            val (width, height) = screenSize()
            if (width <= 0 || height <= 0) return@post
            val x = (nx.coerceIn(0.0, 1.0) * (width - 1)).toFloat()
            val y = (ny.coerceIn(0.0, 1.0) * (height - 1)).toFloat()
            activeStroke?.let { prev ->
                try {
                    val endPath = Path().apply {
                        moveTo(lastStrokeX, lastStrokeY)
                        lineTo(lastStrokeX, lastStrokeY)
                    }
                    dispatchSafely(
                        GestureDescription.Builder()
                            .addStroke(prev.continueStroke(endPath, 0L, 10L, false))
                            .build()
                    )
                } catch (_: Throwable) {
                }
                activeStroke = null
            }
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 16L, true)
            activeStroke = stroke
            lastStrokeX = x
            lastStrokeY = y
            dispatchSafely(GestureDescription.Builder().addStroke(stroke).build())
        }
    }

    fun touchMove(nx: Double, ny: Double) {
        mainHandler.post {
            val prev = activeStroke ?: return@post
            val (width, height) = screenSize()
            if (width <= 0 || height <= 0) return@post
            val x = (nx.coerceIn(0.0, 1.0) * (width - 1)).toFloat()
            val y = (ny.coerceIn(0.0, 1.0) * (height - 1)).toFloat()
            val path = Path().apply {
                moveTo(lastStrokeX, lastStrokeY)
                lineTo(x, y)
            }
            try {
                // 20ms 간격의 touch_move가 겹치지 않도록 스트로크 길이를 짧게 잡는다.
                val next = prev.continueStroke(path, 0L, 18L, true)
                activeStroke = next
                lastStrokeX = x
                lastStrokeY = y
                dispatchSafely(GestureDescription.Builder().addStroke(next).build())
            } catch (_: Throwable) {
                activeStroke = null
            }
        }
    }

    fun touchUp(nx: Double, ny: Double) {
        mainHandler.post {
            val prev = activeStroke ?: return@post
            activeStroke = null
            val (width, height) = screenSize()
            if (width <= 0 || height <= 0) return@post
            val x = (nx.coerceIn(0.0, 1.0) * (width - 1)).toFloat()
            val y = (ny.coerceIn(0.0, 1.0) * (height - 1)).toFloat()
            val path = Path().apply {
                moveTo(lastStrokeX, lastStrokeY)
                lineTo(x, y)
            }
            try {
                val end = prev.continueStroke(path, 0L, 20L, false)
                dispatchSafely(GestureDescription.Builder().addStroke(end).build())
            } catch (_: Throwable) {
            }
        }
    }

    fun tap(nx: Double, ny: Double) {
        val (width, height) = screenSize()
        if (width <= 0 || height <= 0) return
        val x = (nx.coerceIn(0.0, 1.0) * (width - 1)).toFloat()
        val y = (ny.coerceIn(0.0, 1.0) * (height - 1)).toFloat()
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        dispatchSafely(
            GestureDescription.Builder()
                .addStroke(stroke)
                .build()
        )
    }

    fun swipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long) {
        val (width, height) = screenSize()
        if (width <= 0 || height <= 0) return
        val sx = (x1.coerceIn(0.0, 1.0) * (width - 1)).toFloat()
        val sy = (y1.coerceIn(0.0, 1.0) * (height - 1)).toFloat()
        val ex = (x2.coerceIn(0.0, 1.0) * (width - 1)).toFloat()
        val ey = (y2.coerceIn(0.0, 1.0) * (height - 1)).toFloat()
        val duration = durationMs.coerceIn(60L, 2000L)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        dispatchSafely(
            GestureDescription.Builder()
                .addStroke(stroke)
                .build()
        )
    }

    /**
     * 바둑판 보기용 썸네일 한 장.
     *
     * MediaProjection/VirtualDisplay는 건드리지 않고 AccessibilityService.takeScreenshot
     * (Android 11 / API 30+, A90 해당)으로 잡아 긴 변 [maxLongSide]px JPEG으로 줄인다.
     * → H.264 송출 중이어도 화면이 끊기지 않고, 480px JPEG 한 장은 약 10KB다.
     */
    fun captureThumbnail(
        maxLongSide: Int = 480,
        quality: Int = 50,
        callback: (ByteArray?) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null)
            return
        }
        // takeScreenshot 은 메인 스레드에서 부르는 게 가장 안전하다.
        mainHandler.post {
            val wait = THUMBNAIL_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastThumbnailAt)
            if (wait > 0L) {
                // 너무 잦으면 OS가 거부하므로 잠깐 미뤘다가 한 장만 처리한다.
                if (pendingThumbnail != null) {
                    callback(null)
                    return@post
                }
                val task = {
                    pendingThumbnail = null
                    takeThumbnailNow(maxLongSide, quality, callback)
                }
                pendingThumbnail = task
                mainHandler.postDelayed(task, wait)
                return@post
            }
            takeThumbnailNow(maxLongSide, quality, callback)
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun takeThumbnailNow(
        maxLongSide: Int,
        quality: Int,
        callback: (ByteArray?) -> Unit
    ) {
        lastThumbnailAt = SystemClock.elapsedRealtime()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        Thread {
                            val jpeg = try {
                                encodeScreenshot(screenshot, maxLongSide, quality)
                            } catch (t: Throwable) {
                                Log.w(TAG, "thumbnail encode failed", t)
                                null
                            }
                            callback(jpeg)
                        }.start()
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.i(TAG, "takeScreenshot failed: $errorCode")
                        callback(null)
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot error", t)
            callback(null)
        }
    }

    /**
     * 글자 인식(OCR)용 화면 한 장.
     *
     * 썸네일과 같은 takeScreenshot 통로를 쓰되(안드로이드가 초당 호출 수를 제한한다)
     * JPEG로 줄이지 않고 원본 크기 ARGB 비트맵을 준다. 받은 쪽이 다 쓰고 recycle 해야 한다.
     */
    fun captureBitmapForOcr(callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null)
            return
        }
        mainHandler.post {
            val wait = THUMBNAIL_INTERVAL_MS - (SystemClock.elapsedRealtime() - lastThumbnailAt)
            if (wait > 0L) {
                mainHandler.postDelayed({ takeBitmapNow(callback) }, wait + 30L)
                return@post
            }
            takeBitmapNow(callback)
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun takeBitmapNow(callback: (Bitmap?) -> Unit) {
        lastThumbnailAt = SystemClock.elapsedRealtime()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var result: Bitmap? = null
                        var hardware: Bitmap? = null
                        try {
                            val buffer = screenshot.hardwareBuffer
                            hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hardware != null) {
                                // 하드웨어 비트맵은 ML Kit이 읽지 못해서 소프트웨어로 한 번 복사한다.
                                result = hardware.copy(Bitmap.Config.ARGB_8888, false)
                            }
                            try {
                                buffer.close()
                            } catch (_: Throwable) {
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "ocr bitmap failed", t)
                        } finally {
                            try {
                                if (hardware != null && !hardware.isRecycled) hardware.recycle()
                            } catch (_: Throwable) {
                            }
                        }
                        callback(result)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.i(TAG, "takeScreenshot(ocr) failed: $errorCode")
                        callback(null)
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot(ocr) error", t)
            callback(null)
        }
    }

    @TargetApi(Build.VERSION_CODES.R)
    private fun encodeScreenshot(
        screenshot: ScreenshotResult,
        maxLongSide: Int,
        quality: Int
    ): ByteArray? {
        val hardware = screenshot.hardwareBuffer
        var bitmap: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            bitmap = Bitmap.wrapHardwareBuffer(hardware, screenshot.colorSpace) ?: return null
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0) return null
            val longSide = max(width, height)
            val scale = if (longSide <= maxLongSide) 1f else maxLongSide.toFloat() / longSide
            val targetWidth = max(1, (width * scale).roundToInt())
            val targetHeight = max(1, (height * scale).roundToInt())

            // 하드웨어 비트맵은 Canvas로 바로 줄일 수 없어 소프트웨어로 한 번 복사한다.
            val soft = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            scaled = Bitmap.createScaledBitmap(soft, targetWidth, targetHeight, true)
            if (scaled !== soft) soft.recycle()

            val out = ByteArrayOutputStream(16 * 1024)
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            return out.toByteArray()
        } finally {
            try {
                hardware.close()
            } catch (_: Throwable) {
            }
            try {
                if (scaled != null && !scaled.isRecycled) scaled.recycle()
            } catch (_: Throwable) {
            }
            try {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    fun globalAction(action: Int) {
        try {
            performGlobalAction(action)
        } catch (_: Throwable) {
        }
    }

    private fun dispatchSafely(gesture: GestureDescription) {
        try {
            dispatchGesture(gesture, null, null)
        } catch (_: Throwable) {
        }
    }

    /**
     * 지금 화면(회전 반영)의 실제 픽셀 크기.
     */
    private fun screenSize(): Pair<Int, Int> {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            }
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return metrics.widthPixels to metrics.heightPixels
            }
        } catch (_: Throwable) {
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }
}
