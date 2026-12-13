package com.jjanggyu.a90remote.host

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 송출 상태를 화면(Activity)과 서비스가 나눠 보는 작은 브리지.
 * 값은 서비스 스레드에서 바뀌고, 화면 갱신은 메인 스레드로 모아서 보낸다.
 */
object HostState {

    @Volatile
    var streaming: Boolean = false

    @Volatile
    var clients: Int = 0

    @Volatile
    var captureWidth: Int = 0

    @Volatile
    var captureHeight: Int = 0

    @Volatile
    var fps: Int = 0

    @Volatile
    var error: String? = null

    /** 글자 인식(OCR) 자동 클릭이 돌고 있는지 / 지금까지 누른 횟수 */
    @Volatile
    var ocrEnabled: Boolean = false

    @Volatile
    var ocrHits: Int = 0

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun publish() {
        main.post {
            for (listener in listeners) {
                try {
                    listener()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun reset() {
        streaming = false
        clients = 0
        captureWidth = 0
        captureHeight = 0
        fps = 0
        error = null
        publish()
    }
}
