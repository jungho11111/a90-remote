package com.jjanggyu.a90remote.viewer

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.jjanggyu.a90remote.R
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 공기계 화면을 전체 화면으로 보여주고, 터치/스와이프를 그대로 보낸다.
 */
class RemoteViewActivity : AppCompatActivity(), FrameView.GestureListener {

    companion object {
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PIN = "extra_pin"
        private const val MAX_RETRY = 15
    }

    private lateinit var frameView: FrameView
    private lateinit var txtStatus: TextView
    private lateinit var btnQuality: TextView
    private lateinit var remoteToolbar: View
    private lateinit var btnMenuToggle: TextView
    private var menuExpanded = false

    private val ui = Handler(Looper.getMainLooper())
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    private val decoding = AtomicBoolean(false)

    private var client: RemoteClient? = null
    private var deviceName = "공기계"
    private var host = ""
    private var port = 8765
    private var pin = ""

    private var quality = "720p"
    private var connected = false
    private var connecting = false
    private var retryCount = 0
    private var finished = false

    private var streamLandscape = false
    private var pendingLandscape = false
    private var pendingSince = 0L

    private var framesInWindow = 0
    private var fps = 0

    private val fpsTicker = object : Runnable {
        override fun run() {
            fps = framesInWindow
            framesInWindow = 0
            updateStatus()
            if (!finished) ui.postDelayed(this, 1000L)
        }
    }

    private val heartbeatTicker = object : Runnable {
        override fun run() {
            if (finished) return
            client?.send("""{"type":"ping"}""")
            ui.postDelayed(this, 4000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote_view)

        deviceName = intent.getStringExtra(EXTRA_NAME) ?: "공기계"
        host = intent.getStringExtra(EXTRA_HOST) ?: ""
        port = intent.getIntExtra(EXTRA_PORT, 8765)
        pin = intent.getStringExtra(EXTRA_PIN) ?: ""

        frameView = findViewById(R.id.frameView)
        txtStatus = findViewById(R.id.txtStatus)
        btnQuality = findViewById(R.id.btnQuality)
        remoteToolbar = findViewById(R.id.remoteToolbar)
        btnMenuToggle = findViewById(R.id.btnMenuToggle)
        setupMenuToggle()

        frameView.gestureListener = this
        txtStatus.setOnClickListener { reconnect() }

        findViewById<View>(R.id.btnBack).setOnClickListener { sendAction("back") }
        findViewById<View>(R.id.btnHome).setOnClickListener { sendAction("home") }
        findViewById<View>(R.id.btnRecents).setOnClickListener { sendAction("recents") }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { finish() }
        btnQuality.setOnClickListener { toggleQuality() }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        decodeThread = HandlerThread("viewer-decode").also { it.start() }
        decodeHandler = Handler(decodeThread!!.looper)

        updateStatus()
        connect()
        ui.postDelayed(fpsTicker, 1000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun connect() {
        if (finished) return
        if (host.isEmpty()) {
            Toast.makeText(this, R.string.toast_invalid_host, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        client?.close()
        val newClient = RemoteClient(host, port, pin, object : RemoteClient.Listener {
            override fun onConnecting() {
                connecting = true
                connected = false
                ui.post { updateStatus() }
            }

            override fun onConnected() {
                connecting = false
                connected = true
                retryCount = 0
                ui.post {
                    updateStatus()
                    client?.send("""{"type":"quality","value":"$quality"}""")
                    ui.removeCallbacks(heartbeatTicker)
                    ui.postDelayed(heartbeatTicker, 4000L)
                }
            }

            override fun onText(text: String) {
                handleText(text)
            }

            override fun onFrame(bytes: ByteArray) {
                decodeFrame(bytes)
            }

            override fun onDisconnected(reason: String) {
                connecting = false
                connected = false
                ui.post {
                    if (reason.contains("pin", ignoreCase = true)) {
                        // PIN이 틀렸거나 공기계가 PIN을 요구하는데 비워둔 경우
                        txtStatus.visibility = View.VISIBLE
                        txtStatus.text = getString(R.string.remote_pin_wrong)
                        Toast.makeText(
                            this@RemoteViewActivity,
                            R.string.remote_pin_wrong,
                            Toast.LENGTH_LONG
                        ).show()
                        retryCount = MAX_RETRY
                        return@post
                    }
                    updateStatus()
                    scheduleReconnect()
                }
            }

            override fun onError(message: String) {
                ui.post {
                    if (!connected) {
                        connecting = false
                        updateStatus()
                        scheduleReconnect()
                    }
                }
            }
        })
        client = newClient
        newClient.connect()
    }

    private fun reconnect() {
        if (finished) return
        retryCount = 0
        connect()
    }

    private fun scheduleReconnect() {
        if (finished) return
        if (retryCount >= MAX_RETRY) return
        retryCount++
        ui.postDelayed({
            if (!finished && !connected && !connecting) connect()
        }, 2000L)
    }

    private fun handleText(text: String) {
        try {
            val json = JSONObject(text)
            when (json.optString("type")) {
                "auth" -> {
                    if (!json.optBoolean("ok", true)) {
                        ui.post {
                            Toast.makeText(this, R.string.remote_pin_wrong, Toast.LENGTH_LONG).show()
                            txtStatus.text = getString(R.string.remote_pin_wrong)
                            finished = true
                            ui.postDelayed({ finish() }, 1200L)
                        }
                    } else {
                        // 인증 뒤에 화질 설정을 다시 보낸다(공기계 기본값을 덮어씀)
                        client?.send("""{"type":"quality","value":"$quality"}""")
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun decodeFrame(bytes: ByteArray) {
        if (finished) return
        if (!decoding.compareAndSet(false, true)) return
        val handler = decodeHandler
        if (handler == null) {
            decoding.set(false)
            return
        }
        handler.post {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded: Bitmap? = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            } catch (_: Throwable) {
                null
            }
            decoding.set(false)
            if (decoded != null) {
                ui.post { onFrameDecoded(decoded) }
            }
        }
    }

    private fun onFrameDecoded(frame: Bitmap) {
        if (finished) {
            if (!frame.isRecycled) frame.recycle()
            return
        }
        framesInWindow++
        applyOrientation(frame.width > frame.height)
        frameView.setFrame(frame)
        if (!connected) {
            connected = true
            connecting = false
            updateStatus()
        }
    }

    private fun applyOrientation(landscape: Boolean) {
        if (landscape == streamLandscape) {
            pendingLandscape = landscape
            pendingSince = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (pendingLandscape != landscape || pendingSince == 0L) {
            pendingLandscape = landscape
            pendingSince = now
            return
        }
        if (now - pendingSince < 400L) return
        streamLandscape = landscape
        pendingSince = 0L
        try {
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        } catch (_: Throwable) {
        }
    }

    private fun sendAction(name: String) {
        client?.send("""{"type":"action","name":"$name"}""")
    }

    private fun toggleQuality() {
        quality = if (quality == "720p") "540p" else "720p"
        btnQuality.text = if (quality == "720p") {
            getString(R.string.remote_btn_quality_720)
        } else {
            getString(R.string.remote_btn_quality_540)
        }
        client?.send("""{"type":"quality","value":"$quality"}""")
        updateStatus()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMenuToggle() {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        btnMenuToggle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = v.x
                    startY = v.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (dx * dx + dy * dy > 144f) moved = true
                    if (moved) {
                        val parent = v.parent as? View
                        val maxX = ((parent?.width ?: v.width) - v.width).toFloat().coerceAtLeast(0f)
                        val maxY = ((parent?.height ?: v.height) - v.height).toFloat().coerceAtLeast(0f)
                        v.x = (startX + dx).coerceIn(0f, maxX)
                        v.y = (startY + dy).coerceIn(0f, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        menuExpanded = !menuExpanded
                        updateStatus()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateStatus() {
        remoteToolbar.visibility = if (menuExpanded) View.VISIBLE else View.GONE
        txtStatus.visibility = if (!connected || menuExpanded) View.VISIBLE else View.GONE
        btnMenuToggle.text = if (menuExpanded) "−" else "☰"
        val state = when {
            connected -> getString(R.string.remote_connected)
            connecting -> getString(R.string.remote_connecting)
            else -> getString(R.string.remote_disconnected)
        }
        val suffix = StringBuilder()
        suffix.append(deviceName).append(" · ").append(state).append(" · ").append(quality)
        if (fps > 0) suffix.append(" · ").append(fps).append("fps")
        txtStatus.text = suffix.toString()
    }

    // FrameView.GestureListener
    override fun onTap(nx: Float, ny: Float) {
        client?.send("""{"type":"tap","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        client?.send(
            """{"type":"swipe","x1":${x1.toDouble()},"y1":${y1.toDouble()},""" +
                """"x2":${x2.toDouble()},"y2":${y2.toDouble()},"ms":$durationMs}"""
        )
    }

    override fun onTouchDown(nx: Float, ny: Float) {
        client?.send("""{"type":"touch_down","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onTouchMove(nx: Float, ny: Float) {
        client?.send("""{"type":"touch_move","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onTouchUp(nx: Float, ny: Float) {
        client?.send("""{"type":"touch_up","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onDestroy() {
        finished = true
        ui.removeCallbacksAndMessages(null)
        client?.close()
        client = null
        frameView.clearFrame()
        decodeThread?.quitSafely()
        decodeThread = null
        decodeHandler = null
        super.onDestroy()
    }
}
