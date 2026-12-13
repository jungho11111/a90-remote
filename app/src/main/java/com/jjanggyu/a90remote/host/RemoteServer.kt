package com.jjanggyu.a90remote.host

import android.util.Log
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
 * - JPEG 프레임(바이너리)을 접속한 보는 폰으로 계속 보낸다.
 * - 보는 폰이 보내는 JSON(tap/swipe/action/quality/ping)을 받아 넘긴다.
 */
class RemoteServer(
    private val port: Int,
    private val pinProvider: () -> String,
    private val listener: Listener
) {

    interface Listener {
        fun onClientCountChanged(count: Int)
        fun onTap(x: Double, y: Double)
        fun onSwipe(x1: Double, y1: Double, x2: Double, y2: Double, durationMs: Long)
        fun onTouchDown(x: Double, y: Double)
        fun onTouchMove(x: Double, y: Double)
        fun onTouchUp(x: Double, y: Double)
        fun onAction(name: String)
        fun onQualityRequest(longSide: Int)
        fun onServerError(message: String)
    }

    companion object {
        private const val TAG = "A90Server"
        const val CLOSE_BAD_PIN = 4001
    }

    private val authorized: MutableSet<WebSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())
    private val waiting: MutableSet<WebSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())

    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "a90-auth").apply { isDaemon = true }
    }

    @Volatile
    private var server: WebSocketServer? = null

    val clientCount: Int
        get() = authorized.size

    fun start() {
        val socketServer = object : WebSocketServer(InetSocketAddress(port)) {
            override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
                if (pinProvider().isEmpty()) {
                    authorized.add(conn)
                    notifyCount()
                } else {
                    waiting.add(conn)
                    scheduler.schedule({
                        if (!authorized.contains(conn)) {
                            try {
                                conn.close(CLOSE_BAD_PIN, "pin required")
                            } catch (_: Throwable) {
                            }
                            waiting.remove(conn)
                        }
                    }, 10, TimeUnit.SECONDS)
                }
                try {
                    conn.send("""{"type":"hello","port":$port}""")
                } catch (_: Throwable) {
                }
            }

            override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
                authorized.remove(conn)
                waiting.remove(conn)
                notifyCount()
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
        waiting.clear()
        notifyCount()
        scheduler.shutdownNow()
    }

    fun sendFrame(jpeg: ByteArray) {
        if (authorized.isEmpty()) return
        for (conn in authorized) {
            if (!conn.isOpen) continue
            // 느린 기기(밀린 큐)에는 프레임을 버려서 메모리와 지연이 쌓이지 않게 한다.
            if (conn.hasBufferedData()) continue
            try {
                conn.send(ByteBuffer.wrap(jpeg))
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyCount() {
        listener.onClientCountChanged(authorized.size)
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
                    notifyCount()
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

            "ping" -> {
                try {
                    conn.send("""{"type":"pong"}""")
                } catch (_: Throwable) {
                }
            }
        }
    }
}
