package com.jjanggyu.a90remote.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.jjanggyu.a90remote.Protocol
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 저장한 기기들의 상태 확인.
 *
 * 1) 온라인 표시: host:port로 400ms짜리 TCP 접속만 해보고 바로 닫는다(아주 가볍다).
 * 2) 바둑판 썸네일: 썸네일 전용으로 붙어서({"type":"mode","value":"thumb"})
 *    {"type":"snapshot"} 한 번만 요청하고 끊는다.
 *    → H.264 송출/디코더 한도를 건드리지 않아 20대를 한 화면에 띄워도 안전하다.
 */
object DeviceProbe {

    private const val TAG = "A90Probe"
    private const val CONNECT_TIMEOUT_MS = 1500L
    private const val SNAPSHOT_TIMEOUT_MS = 2500L

    /** 온라인 확인은 짧고 잦으므로 썸네일과 스레드를 나눈다(서로 밀리지 않게). */
    private val probePool = Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "a90-probe").apply { isDaemon = true }
    }

    private val thumbPool = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "a90-thumb").apply { isDaemon = true }
    }

    private val thumbsInFlight = AtomicInteger(0)

    /** 처리 중인 썸네일 요청 수(너무 많이 쌓이지 않게 화면에서 확인한다) */
    val thumbnailPending: Int
        get() = thumbsInFlight.get()

    fun probe(host: String, port: Int, timeoutMs: Int = 2000, callback: (Boolean) -> Unit) {
        probePool.execute {
            var socket: Socket? = null
            val online = try {
                socket = Socket()
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            } catch (_: Throwable) {
                false
            } finally {
                try {
                    socket?.close()
                } catch (_: Throwable) {
                }
            }
            try {
                callback(online)
            } catch (_: Throwable) {
            }
        }
    }

    fun fetchThumbnail(host: String, port: Int, pin: String, callback: (Bitmap?) -> Unit) {
        thumbsInFlight.incrementAndGet()
        thumbPool.execute {
            var client: WebSocketClient? = null
            var bitmap: Bitmap? = null
            try {
                val latch = CountDownLatch(1)
                val jpeg = AtomicReference<ByteArray?>(null)
                val uri = URI("ws://$host:$port")
                val socket = object : WebSocketClient(uri) {
                    override fun onOpen(handshakedata: ServerHandshake?) {
                        try {
                            setTcpNoDelay(true)
                        } catch (_: Throwable) {
                        }
                        if (pin.isNotEmpty()) send("""{"type":"auth","pin":"$pin"}""")
                        send("""{"type":"mode","value":"thumb"}""")
                        send("""{"type":"snapshot"}""")
                    }

                    override fun onMessage(message: String?) {
                        if (message != null && message.contains("\"ok\":false")) latch.countDown()
                    }

                    override fun onMessage(bytes: ByteBuffer?) {
                        if (bytes == null) return
                        val data = ByteArray(bytes.remaining())
                        bytes.get(data)
                        if (data.isEmpty()) return
                        if ((data[0].toInt() and 0xFF) == Protocol.TAG_THUMB) {
                            jpeg.set(data.copyOfRange(1, data.size))
                            latch.countDown()
                        }
                    }

                    override fun onClose(code: Int, reason: String?, remote: Boolean) {
                        latch.countDown()
                    }

                    override fun onError(ex: Exception?) {
                        latch.countDown()
                    }
                }
                client = socket
                if (socket.connectBlocking(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    latch.await(SNAPSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    val bytes = jpeg.get()
                    if (bytes != null && bytes.isNotEmpty()) {
                        bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                }
            } catch (t: Throwable) {
                Log.i(TAG, "thumbnail failed: ${t.javaClass.simpleName}")
            } finally {
                thumbsInFlight.decrementAndGet()
                try {
                    client?.close()
                } catch (_: Throwable) {
                }
            }
            try {
                callback(bitmap)
            } catch (_: Throwable) {
            }
        }
    }
}
