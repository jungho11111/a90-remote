package com.jjanggyu.a90remote.viewer

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * H.264 디코더. 화면 표면(SurfaceView의 Surface)에 바로 그린다(비트맵 없음).
 *
 * 큐가 밀리면 프레임을 과감히 버린다(dequeueInputBuffer(0) < 0 → drop).
 * 그래야 화면이 늦게 따라오는 대신 항상 "지금"을 보여준다.
 * 단일 디코더 스레드에서만 호출한다.
 */
class H264Decoder(
    private val surface: Surface,
    private val onError: (String) -> Unit
) {

    companion object {
        private const val TAG = "A90Decoder"
        private const val MIME = "video/avc"
    }

    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()

    var width: Int = 0
        private set

    var height: Int = 0
        private set

    val isRunning: Boolean
        get() = codec != null

    fun start(width: Int, height: Int, csd: ByteArray) {
        release()
        try {
            val format = MediaFormat.createVideoFormat(MIME, width, height)
            if (csd.isNotEmpty()) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }
            val created = MediaCodec.createDecoderByType(MIME)
            created.configure(format, surface, null, 0)
            try {
                created.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            } catch (_: Throwable) {
            }
            created.start()
            codec = created
            this.width = width
            this.height = height
        } catch (t: Throwable) {
            Log.w(TAG, "decoder start failed", t)
            onError("영상 디코더 오류: ${t.javaClass.simpleName}")
            release()
        }
    }

    /** 인코더가 보낸 NAL 한 덩어리를 디코더에 넣고, 나온 것을 즉시 화면에 넘긴다. */
    fun queue(data: ByteArray, offset: Int, length: Int) {
        val created = codec ?: return
        if (length <= 0) return

        val inputIndex = try {
            created.dequeueInputBuffer(0L)
        } catch (t: Throwable) {
            onError("영상 디코더 오류: ${t.javaClass.simpleName}")
            release()
            return
        }
        if (inputIndex < 0) {
            // 입력 버퍼가 없다 = 아직 안 비었다 → 이 프레임은 버린다(지연 누적 방지).
            drain(created)
            return
        }

        var queued = false
        try {
            val buffer = created.getInputBuffer(inputIndex)
            if (buffer != null) {
                buffer.clear()
                if (length > buffer.remaining()) {
                    buffer.put(data, offset, buffer.remaining())
                    created.queueInputBuffer(
                        inputIndex,
                        0,
                        buffer.remaining(),
                        System.nanoTime() / 1000L,
                        0
                    )
                } else {
                    buffer.put(data, offset, length)
                    created.queueInputBuffer(
                        inputIndex,
                        0,
                        length,
                        System.nanoTime() / 1000L,
                        0
                    )
                }
                queued = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "queue failed", t)
            release()
            return
        }
        if (!queued) {
            try {
                created.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
            } catch (_: Throwable) {
            }
        }
        drain(created)
    }

    private fun drain(created: MediaCodec) {
        while (true) {
            val outputIndex = try {
                created.dequeueOutputBuffer(info, 0L)
            } catch (t: Throwable) {
                onError("영상 디코더 오류: ${t.javaClass.simpleName}")
                release()
                return
            }
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (outputIndex < 0) return
            val render = info.size > 0
            try {
                created.releaseOutputBuffer(outputIndex, render)
            } catch (_: Throwable) {
                return
            }
            if (!render) continue
        }
    }

    fun release() {
        val created = codec
        codec = null
        width = 0
        height = 0
        if (created == null) return
        try {
            created.stop()
        } catch (_: Throwable) {
        }
        try {
            created.release()
        } catch (_: Throwable) {
        }
    }
}
