package com.jjanggyu.a90remote.viewer

import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/**
 * 보는 폰 쪽 WebSocket 클라이언트. 바이너리 = JPEG 프레임, 텍스트 = JSON 제어.
 */
class RemoteClient(
    host: String,
    port: Int,
    private val pin: String,
    private val listener: Listener
) {

    interface Listener {
        fun onConnecting()
        fun onConnected()
        fun onText(text: String)
        fun onFrame(bytes: ByteArray)
        fun onDisconnected(reason: String)
        fun onError(message: String)
    }

    private val uri: URI? = try {
        URI("ws://$host:$port")
    } catch (_: Throwable) {
        null
    }

    @Volatile
    private var socket: WebSocketClient? = null

    @Volatile
    private var closedByUser = false

    fun connect() {
        val target = uri
        if (target == null) {
            listener.onError("주소 형식이 올바르지 않아요")
            return
        }
        listener.onConnecting()
        val client = object : WebSocketClient(target) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                try {
                    setTcpNoDelay(true)
                } catch (_: Throwable) {
                }
                if (pin.isNotEmpty()) {
                    send("""{"type":"auth","pin":"$pin"}""")
                }
                listener.onConnected()
            }

            override fun onMessage(message: String?) {
                if (message != null) listener.onText(message)
            }

            override fun onMessage(bytes: ByteBuffer?) {
                if (bytes == null) return
                val data = ByteArray(bytes.remaining())
                bytes.get(data)
                listener.onFrame(data)
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                listener.onDisconnected(reason?.takeIf { it.isNotEmpty() } ?: "code $code")
            }

            override fun onError(ex: Exception?) {
                if (!closedByUser) {
                    listener.onError(ex?.message ?: "연결 오류")
                }
            }
        }

        try {
            client.setConnectionLostTimeout(20)
        } catch (_: Throwable) {
        }

        socket = client
        Thread {
            try {
                client.connectBlocking(6, TimeUnit.SECONDS)
            } catch (t: Throwable) {
                if (!closedByUser) listener.onError(t.message ?: "연결 실패")
            }
        }.start()
    }

    fun send(text: String) {
        try {
            socket?.send(text)
        } catch (_: Throwable) {
        }
    }

    fun close() {
        closedByUser = true
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
    }
}
