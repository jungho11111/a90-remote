package com.jjanggyu.a90remote.viewer

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.jjanggyu.a90remote.Protocol
import com.jjanggyu.a90remote.R
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * 공기계 화면을 H.264로 전체 화면 재생하고, 터치/스와이프를 그대로 보낸다.
 *
 * - 디코더가 SurfaceView에 직접 그린다(비트맵 할당 없음) → 60fps.
 * - 설정 패킷(0x01)이 오면 크기·방향을 갱신하고 디코더를 (다시) 만든다.
 * - ◀ / ▶ 로 저장한 기기 사이를 바로 오가며 바꾼다.
 * - 동기화 ON: 나머지 기기에는 제어 명령만 보내 20대를 한 번에 조작한다.
 */
class RemoteViewActivity : AppCompatActivity(), VideoSurfaceView.GestureListener {

    companion object {
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_PIN = "extra_pin"
        private const val MAX_RETRY = 15
    }

    /** 화면에 걸린 H.264 스트림 설정 */
    private data class StreamConfig(val width: Int, val height: Int, val csd: ByteArray)

    private lateinit var videoView: VideoSurfaceView
    private lateinit var txtStatus: TextView
    private lateinit var btnQuality: TextView
    private lateinit var btnSync: TextView
    private lateinit var remoteToolbar: View
    private lateinit var btnMenuToggle: TextView
    private var menuExpanded = false

    private val ui = Handler(Looper.getMainLooper())
    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null

    @Volatile
    private var decoder: H264Decoder? = null
    private var decoderConfig: StreamConfig? = null

    @Volatile
    private var config: StreamConfig? = null

    private var client: RemoteClient? = null

    private var devices: List<Device> = emptyList()
    private var deviceIndex = -1
    private var deviceName = "공기계"
    private var host = ""
    private var port = 8765
    private var pin = ""

    private val syncClients = ArrayList<RemoteClient>()
    private var syncEnabled = false
    private var syncConnected = 0

    /** 동기화 대상으로 골라둔 기기 id(다음에 열 때 그대로 체크해 둔다) */
    private val syncTargetIds = LinkedHashSet<String>()

    /** 기기 선택창에서 사용자가 만진 체크 상태(전체 선택/해제 시 다시 그리기 위해 보관) */
    private var syncCheckedPreset: BooleanArray? = null

    private var quality = "720p"
    private var connected = false
    private var connecting = false
    private var retryCount = 0
    private var finished = false

    private var streamLandscape = false
    private var pendingLandscape = false
    private var pendingSince = 0L

    private val framesInWindow = AtomicInteger(0)
    private var fps = 0

    private val fpsTicker = object : Runnable {
        override fun run() {
            fps = framesInWindow.getAndSet(0)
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

        devices = try {
            DeviceStore(this).load().toList()
        } catch (_: Throwable) {
            emptyList()
        }
        deviceIndex = devices.indexOfFirst { it.host == host && it.port == port }

        videoView = findViewById(R.id.videoView)
        txtStatus = findViewById(R.id.txtStatus)
        btnQuality = findViewById(R.id.btnQuality)
        btnSync = findViewById(R.id.btnSync)
        remoteToolbar = findViewById(R.id.remoteToolbar)
        btnMenuToggle = findViewById(R.id.btnMenuToggle)
        setupMenuToggle()

        videoView.gestureListener = this
        txtStatus.setOnClickListener { reconnect() }

        findViewById<View>(R.id.btnPrevDevice).setOnClickListener { switchDevice(-1) }
        findViewById<View>(R.id.btnNextDevice).setOnClickListener { switchDevice(1) }
        findViewById<View>(R.id.btnBack).setOnClickListener { sendAction("back") }
        findViewById<View>(R.id.btnHome).setOnClickListener { sendAction("home") }
        findViewById<View>(R.id.btnRecents).setOnClickListener { sendAction("recents") }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { finish() }
        btnQuality.setOnClickListener { toggleQuality() }
        btnSync.setOnClickListener { toggleSync() }

        videoView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                ensureDecoder()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                ensureDecoder()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                releaseDecoder()
            }
        })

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

    // ---------------------------------------------------------------- 연결

    private fun connect() {
        if (finished) return
        if (host.isEmpty()) {
            Toast.makeText(this, R.string.toast_invalid_host, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        client?.close()
        val newClient = RemoteClient(host, port, pin, RemoteClient.MODE_VIDEO, object : RemoteClient.Listener {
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
                    applyRequestedQuality()
                    ui.removeCallbacks(heartbeatTicker)
                    ui.postDelayed(heartbeatTicker, 4000L)
                }
            }

            override fun onText(text: String) {
                handleText(text)
            }

            override fun onBinary(bytes: ByteArray) {
                handlePacket(bytes)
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

    private fun applyRequestedQuality() {
        client?.send("""{"type":"quality","value":"$quality"}""")
        client?.send("""{"type":"mode","value":"video"}""")
    }

    private fun handleText(text: String) {
        try {
            val json = JSONObject(text)
            if (json.optString("type") != "auth") return
            if (!json.optBoolean("ok", true)) {
                ui.post {
                    Toast.makeText(this, R.string.remote_pin_wrong, Toast.LENGTH_LONG).show()
                    txtStatus.text = getString(R.string.remote_pin_wrong)
                    finished = true
                    ui.postDelayed({ finish() }, 1200L)
                }
            } else {
                // 인증 뒤에 화질 설정을 다시 보낸다(공기계 기본값을 덮어씀)
                applyRequestedQuality()
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 영상

    private fun handlePacket(bytes: ByteArray) {
        if (finished || bytes.isEmpty()) return
        when (bytes[0].toInt() and 0xFF) {
            Protocol.TAG_CONFIG -> handleConfig(bytes)
            Protocol.TAG_VIDEO -> {
                framesInWindow.incrementAndGet()
                val handler = decodeHandler ?: return
                handler.post {
                    val active = decoder ?: return@post
                    active.queue(bytes, 1, bytes.size - 1)
                }
            }

            Protocol.TAG_THUMB -> {
            }
        }
    }

    private fun handleConfig(bytes: ByteArray) {
        if (bytes.size < 5) return
        val width = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
        val height = ((bytes[3].toInt() and 0xFF) shl 8) or (bytes[4].toInt() and 0xFF)
        if (width <= 0 || height <= 0) return
        val csd = bytes.copyOfRange(5, bytes.size)

        val current = config
        val same = current != null && current.width == width && current.height == height &&
            current.csd.contentEquals(csd)
        if (same) return
        val updated = StreamConfig(width, height, csd)
        config = updated

        ui.post {
            if (finished) return@post
            videoView.setVideoSize(width, height)
            ensureDecoder()
            applyOrientation(width > height)
            if (!connected) {
                connected = true
                connecting = false
                updateStatus()
            }
        }
    }

    /** Surface가 살아 있고 설정이 있으면 디코더를 (다시) 만든다. */
    private fun ensureDecoder() {
        val cfg = config ?: return
        val handler = decodeHandler ?: return
        handler.post {
            if (finished) return@post
            val surface = videoView.holder.surface
            if (surface == null || !surface.isValid) return@post
            val active = decoder
            if (active != null && active.isRunning && decoderConfig === cfg) return@post
            active?.release()
            decoder = null
            val created = H264Decoder(surface) { message ->
                ui.post {
                    if (!finished) {
                        txtStatus.visibility = View.VISIBLE
                        txtStatus.text = message
                    }
                }
            }
            created.start(cfg.width, cfg.height, cfg.csd)
            decoder = created
            decoderConfig = cfg
        }
    }

    private fun releaseDecoder() {
        decoderConfig = null
        val handler = decodeHandler ?: return
        handler.post {
            decoder?.release()
            decoder = null
        }
    }

    /** 80ms 정도 같은 방향이 유지되면 화면을 그 방향으로 돌린다(떨림 방지). */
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
        if (now - pendingSince < 80L) return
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

    // ---------------------------------------------------------------- 기기 전환

    private fun switchDevice(delta: Int) {
        if (devices.isEmpty()) {
            Toast.makeText(this, R.string.remote_no_devices, Toast.LENGTH_SHORT).show()
            return
        }
        if (deviceIndex < 0) {
            deviceIndex = 0
        } else {
            deviceIndex = ((deviceIndex + delta) % devices.size + devices.size) % devices.size
        }
        val device = devices[deviceIndex]
        stopSync()
        deviceName = device.name
        host = device.host
        port = device.port
        pin = device.pin

        config = null
        videoView.clearVideo()
        releaseDecoder()
        retryCount = 0
        connected = false
        connecting = false
        updateStatus()
        connect()
    }

    // ---------------------------------------------------------------- 동기화

    /**
     * 동기화 버튼: 켜져 있으면 끄고, 꺼져 있으면 어떤 기기를 함께 조작할지 체크해서 시작한다.
     * (20대를 한 번에 조작하되, 원하지 않는 기기는 빼고 고를 수 있게)
     */
    private fun toggleSync() {
        if (syncEnabled) {
            stopSync()
            updateStatus()
            return
        }
        if (devices.size <= 1) {
            Toast.makeText(this, R.string.remote_sync_need_devices, Toast.LENGTH_SHORT).show()
            return
        }
        showSyncPicker(syncCheckedPreset)
    }

    private fun showSyncPicker(preset: BooleanArray?) {
        val candidates = devices.filter { !(it.host == host && it.port == port) }
        if (candidates.isEmpty()) {
            Toast.makeText(this, R.string.remote_sync_need_devices, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = candidates.map { "${it.name}  (${it.addressLabel})" }.toTypedArray()
        val checked = BooleanArray(candidates.size) { index ->
            when {
                preset != null && preset.size == candidates.size -> preset[index]
                syncTargetIds.isEmpty() -> true
                else -> syncTargetIds.contains(candidates[index].id)
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.remote_sync_title))
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.remote_sync_start, null)
            .setNeutralButton(R.string.remote_sync_all, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val targets = candidates.filterIndexed { index, _ -> checked[index] }
                if (targets.isEmpty()) {
                    Toast.makeText(
                        this,
                        R.string.remote_sync_pick_one,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                syncCheckedPreset = checked.copyOf()
                syncTargetIds.clear()
                for (target in targets) syncTargetIds.add(target.id)
                dialog.dismiss()
                startSync(targets)
            }
            // 전체 선택/전체 해제: 체크 상태를 뒤집어 창을 다시 그린다.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val allChecked = checked.all { it }
                val flipped = BooleanArray(checked.size) { !allChecked }
                syncCheckedPreset = flipped.copyOf()
                dialog.dismiss()
                showSyncPicker(flipped)
            }
        }
        dialog.show()
    }

    private fun startSync(targets: List<Device>) {
        syncEnabled = true
        syncConnected = 0
        updateStatus()
        for (device in targets) {
            if (device.host == host && device.port == port) continue
            val syncClient = RemoteClient(
                device.host,
                device.port,
                device.pin,
                RemoteClient.MODE_THUMB,
                object : RemoteClient.Listener {
                    override fun onConnecting() {
                    }

                    override fun onConnected() {
                        ui.post {
                            if (!syncEnabled) return@post
                            syncConnected++
                            updateStatus()
                        }
                    }

                    override fun onText(text: String) {
                    }

                    override fun onBinary(bytes: ByteArray) {
                    }

                    override fun onDisconnected(reason: String) {
                        ui.post {
                            if (syncConnected > 0) syncConnected--
                            updateStatus()
                        }
                    }

                    override fun onError(message: String) {
                    }
                }
            )
            syncClients.add(syncClient)
            syncClient.connect()
        }
    }

    private fun stopSync() {
        syncEnabled = false
        syncConnected = 0
        for (syncClient in syncClients) {
            try {
                syncClient.close()
            } catch (_: Throwable) {
            }
        }
        syncClients.clear()
    }

    /** 같은 명령을 보는 화면 + 동기화된 모든 기기에 동시에 보낸다. */
    private fun broadcast(json: String) {
        client?.send(json)
        if (!syncEnabled) return
        for (syncClient in syncClients) {
            if (!syncClient.isOpen) continue
            syncClient.send(json)
        }
    }

    private fun sendAction(name: String) {
        broadcast("""{"type":"action","name":"$name"}""")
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
        btnSync.text = if (syncEnabled) {
            getString(R.string.remote_sync_count, syncConnected)
        } else {
            getString(R.string.remote_sync_off)
        }
        val state = when {
            connected -> getString(R.string.remote_connected)
            connecting -> getString(R.string.remote_connecting)
            else -> getString(R.string.remote_disconnected)
        }
        val builder = StringBuilder()
        builder.append(deviceName).append(" · ").append(state).append(" · ").append(quality)
        if (deviceIndex >= 0 && devices.isNotEmpty()) {
            builder.append(" (").append(deviceIndex + 1).append("/").append(devices.size).append(")")
        }
        if (fps > 0) builder.append(" · ").append(fps).append("fps")
        if (syncEnabled) builder.append(" · 동기화 ").append(syncConnected).append("대")
        txtStatus.text = builder.toString()
    }

    // VideoSurfaceView.GestureListener
    override fun onTap(nx: Float, ny: Float) {
        broadcast("""{"type":"tap","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        broadcast(
            """{"type":"swipe","x1":${x1.toDouble()},"y1":${y1.toDouble()},""" +
                """"x2":${x2.toDouble()},"y2":${y2.toDouble()},"ms":$durationMs}"""
        )
    }

    override fun onTouchDown(nx: Float, ny: Float) {
        broadcast("""{"type":"touch_down","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onTouchMove(nx: Float, ny: Float) {
        broadcast("""{"type":"touch_move","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onTouchUp(nx: Float, ny: Float) {
        broadcast("""{"type":"touch_up","x":${nx.toDouble()},"y":${ny.toDouble()}}""")
    }

    override fun onPause() {
        // 화면이 뒤로 가면 들어온 터치가 남아 있지 않도록 손을 뗀다.
        broadcast("""{"type":"touch_up","x":0.5,"y":0.5}""")
        super.onPause()
    }

    override fun onDestroy() {
        finished = true
        ui.removeCallbacksAndMessages(null)
        stopSync()
        client?.close()
        client = null
        videoView.clearVideo()
        releaseDecoder()
        decodeThread?.quitSafely()
        decodeThread = null
        decodeHandler = null
        super.onDestroy()
    }
}
