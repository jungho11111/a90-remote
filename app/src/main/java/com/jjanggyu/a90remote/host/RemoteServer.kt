package com.jjanggyu.a90remote.host

import android.util.Log
import com.jjanggyu.a90remote.Protocol
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 공기계에서 도는 WebSocket 서버.
 *
 * - "보는" 접속(영상 모드): H.264 설정/프레임 패킷을 계속 보낸다.
 * - "바둑판" 접속(썸네일 모드): 인코더에 포함되지 않고, 요청할 때만 0x03 썸네일 한 장을 받는다.
 *   → 20대를 한 화면에 띄워도 H.264 디코더 한도(6~8개)와 대역폭을 먹지 않는다.
 * - 보는 폰이 보내는 JSON(tap/swipe/touch/action/quality/mode/snapshot/ping)을 받아 넘긴다.
 */
class RemoteServer(
    private val port: Int,
    private val pinProvider: () -> String,
    private val listener: Listener
) {

    interface Listener {
        fun onViewerCountChanged(count: Int)

        /** 새 보는 폰이 영상 모드로 붙었다(첫 화면을 위해 키프레임 필요) */
        fun onViewerStarted()

        /** 바둑판용 썸네일 요청. JPEG을 넘기면(없으면 null) 그 접속으로만 보낸다. */
        fun onSnapshotRequest(respond: (ByteArray?) -> Unit)

        fun onTap(x: Double, y: Double)
        fun onSwipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long)
        fun onTouchDown(x: Double, y: Double)
        fun onTouchMove(x: Double, y: Double)
        fun onTouchUp(x: Double, y: Double)
        fun onAction(name: String)
        fun onQualityRequest(longSide: Int)

        /** 리모컨의 도구 메뉴에서 온 글자 인식(OCR) 설정. null이면 그대로 두라는 뜻. */
        fun onOcrRequest(enabled: Boolean?, keywords: String?)

        fun onServerError(message: String)
    }

    companion object {
        private const val TAG = "A90Server"
        const val CLOSE_BAD_PIN = 4001
        private const val MODE_VIDEO = "video"
        private const val MODE_THUMB = "thumb"
    }

    /** 인증은 됐지만 영상은 안 받는 접속(썸네일 전용) */
    private val authorized: MutableSet<WebSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())

    /** 그중 영상(H.264)을 받는 접속 */
    private val viewers: MutableSet<WebSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())

    private val waiting: MutableSet<WebSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "a90-auth").apply { isDaemon = true }
    }

    @Volatile
    private var server: WebSocketServer? = null

    /** 마지막 설정 패킷. 새로 붙는 폰에 바로 보내 첫 화면 지연을 없앤다. */
    @Volatile
    private var latestConfig: ByteArray? = null

    /** 모드를 말하지 않는 접속(구버전 뷰어)을 영상으로 올리기까지의 유예 시간 */
    private val defaultViewerDelayMs = 200L

    val clientCount: Int
        get() = viewers.size

    fun start() {
        val socketServer = object : WebSocketServer(InetSocketAddress(port)) {
            override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
                if (pinProvider().isEmpty()) {
                    authorized.add(conn)
                    // 썸네일 전용 접속(바둑판·동기화)이 곧 모드를 알려 준다.
                    // 모드를 안 알리는 구버전 뷰어는 잠깐 뒤 영상으로 올린다.
                    scheduleDefaultViewer(conn)
                } else {
                    waiting.add(conn)
                    try {
                        scheduler.schedule({
                            if (!authorized.contains(conn)) {
                                try {
                                    conn.close(CLOSE_BAD_PIN, "pin required")
                                } catch (_: Throwable) {
                                }
                                waiting.remove(conn)
                            }
                        }, 10, TimeUnit.SECONDS)
                    } catch (_: Throwable) {
                    }
                }
                try {
                    conn.send("""{"type":"hello","port":$port}""")
                } catch (_: Throwable) {
                }
            }

            override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
                authorized.remove(conn)
                waiting.remove(conn)
                if (viewers.remove(conn)) notifyCount()
            }

            override fun onMessage(conn: WebSocket, message: String) {
                handleText(conn, message)
            }

            override fun onMessage(conn: WebSocket, message: ByteBuffer) {
                // 보는 폰은 바이너리를 보내지 않는다.
            }

            override fun onError(conn: WebSocket?, ex: Exception) {
                Log.w(TAG, "socket error", ex)
                listener.onServerError(ex.message ?: ex.javaClass.simpleName)
            }

            override fun onStart() {
                try {
                    setConnectionLostTimeout(30)
                } catch (_: Throwable) {
                }
            }
        }

        socketServer.isReuseAddr = true
        socketServer.start()
        server = socketServer
    }

    fun stop() {
        try {
            server?.stop(1000)
        } catch (_: Throwable) {
        }
        server = null
        authorized.clear()
        viewers.clear()
        waiting.clear()
        latestConfig = null
        notifyCount()
        scheduler.shutdownNow()
    }

    /** 인코더가 새 설정을 만들었을 때: 캐시하고 보는 폰 모두에게 보낸다. */
    fun sendConfig(config: ByteArray) {
        latestConfig = config
        for (conn in viewers) sendBinary(conn, config)
    }

    /** 화면 크기가 바뀌어 이전 설정이 무효가 되었을 때(새 설정이 곧 도착한다). */
    fun clearConfig() {
        latestConfig = null
    }

    /** H.264 프레임 한 개. 느린 기기(밀린 큐)에는 버려서 지연이 쌓이지 않게 한다. */
    fun sendVideo(frame: ByteArray) {
        if (viewers.isEmpty()) return
        for (conn in viewers) {
            if (!conn.isOpen) continue
            if (conn.hasBufferedData()) continue
            sendBinary(conn, frame)
        }
    }

    private fun sendBinary(conn: WebSocket, bytes: ByteArray) {
        try {
            conn.send(ByteBuffer.wrap(bytes))
        } catch (_: Throwable) {
        }
    }

    /** 모든 접속(영상·썸네일 전용 포함)에 짧은 JSON 상태를 알린다. */
    fun sendTextToAll(text: String) {
        for (conn in authorized) {
            if (!conn.isOpen) continue
            try {
                conn.send(text)
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyCount() {
        listener.onViewerCountChanged(viewers.size)
    }

    /** 영상 모드로 올린다(설정 패킷 선전송 + 키프레임 요청). */
    private fun becomeViewer(conn: WebSocket) {
        if (!authorized.contains(conn)) return
        conn.setAttachment(MODE_VIDEO)
        if (!viewers.add(conn)) return
        latestConfig?.let { sendBinary(conn, it) }
        notifyCount()
        listener.onViewerStarted()
    }

    /** 모드를 안 밝힌 접속은 조금 기다렸다가 기본값(영상)으로 본다. */
    private fun scheduleDefaultViewer(conn: WebSocket) {
        try {
            scheduler.schedule({
                val declared = conn.getAttachment<String>()
                if (declared == null && authorized.contains(conn)) becomeViewer(conn)
            }, defaultViewerDelayMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    private fun dropViewer(conn: WebSocket) {
        conn.setAttachment(MODE_THUMB)
        if (viewers.remove(conn)) notifyCount()
    }

    private fun handleText(conn: WebSocket, text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return
        }

        when (json.optString("type")) {
            "auth" -> {
                val expected = pinProvider()
                val given = json.optString("pin")
                if (expected.isEmpty() || given == expected) {
                    waiting.remove(conn)
                    authorized.add(conn)
                    try {
                        conn.send("""{"type":"auth","ok":true}""")
                    } catch (_: Throwable) {
                    }
                    when (json.optString("mode")) {
                        MODE_THUMB -> dropViewer(conn)
                        MODE_VIDEO -> becomeViewer(conn)
                        else -> scheduleDefaultViewer(conn)
                    }
                } else {
                    try {
                        conn.send("""{"type":"auth","ok":false}""")
                    } catch (_: Throwable) {
                    }
                    try {
                        conn.close(CLOSE_BAD_PIN, "wrong pin")
                    } catch (_: Throwable) {
                    }
                    waiting.remove(conn)
                }
            }

            "mode" -> {
                if (!authorized.contains(conn)) return
                if (json.optString("value") == MODE_THUMB) dropViewer(conn) else becomeViewer(conn)
            }

            "snapshot" -> {
                if (!authorized.contains(conn)) return
                listener.onSnapshotRequest { jpeg ->
                    if (jpeg != null && conn.isOpen) {
                        sendBinary(conn, Protocol.thumbnail(jpeg))
                    }
                }
            }

            "tap" -> {
                if (!authorized.contains(conn)) return
                listener.onTap(
                    json.optDouble("x", 0.5),
                    json.optDouble("y", 0.5)
                )
            }

            "swipe" -> {
                if (!authorized.contains(conn)) return
                listener.onSwipe(
                    json.optDouble("x1", 0.5),
                    json.optDouble("y1", 0.8),
                    json.optDouble("x2", 0.5),
                    json.optDouble("y2", 0.2),
                    json.optLong("ms", 300L)
                )
            }

            "touch_down" -> {
                if (!authorized.contains(conn)) return
                listener.onTouchDown(json.optDouble("x", 0.5), json.optDouble("y", 0.5))
            }

            "touch_move" -> {
                if (!authorized.contains(conn)) return
                listener.onTouchMove(json.optDouble("x", 0.5), json.optDouble("y", 0.5))
            }

            "touch_up" -> {
                if (!authorized.contains(conn)) return
                listener.onTouchUp(json.optDouble("x", 0.5), json.optDouble("y", 0.5))
            }

            "action" -> {
                if (!authorized.contains(conn)) return
                listener.onAction(json.optString("name"))
            }

            "quality" -> {
                if (!authorized.contains(conn)) return
                val value = json.optString("value", "720p")
                listener.onQualityRequest(
                    if (value == "540p") HostPrefs.LONG_SIDE_540 else HostPrefs.LONG_SIDE_720
                )
            }

            "ocr" -> {
                if (!authorized.contains(conn)) return
                val enabled = if (json.has("enabled")) json.optBoolean("enabled") else null
                val keywords = json.optString("keywords", "")
                listener.onOcrRequest(enabled, keywords.ifBlank { null })
            }

            "ping" -> {
                try {
                    conn.send("""{"type":"pong"}""")
                } catch (_: Throwable) {
                }
            }
        }
    }
}
