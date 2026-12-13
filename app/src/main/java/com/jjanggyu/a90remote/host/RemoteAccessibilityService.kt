package com.jjanggyu.a90remote.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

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

        fun openSettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        HostState.publish()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        HostState.publish()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        HostState.publish()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 화면 내용은 보지 않는다.
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastStrokeX = 0f
    private var lastStrokeY = 0f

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
            val stroke = GestureDescription.StrokeDescription(path, 0L, 40L, true)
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
                val next = prev.continueStroke(path, 0L, 35L, true)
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
