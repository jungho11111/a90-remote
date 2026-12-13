package com.jjanggyu.a90remote.host

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import com.jjanggyu.a90remote.Protocol
import kotlin.math.roundToInt

/**
 * 화면을 H.264(MediaCodec)로 부드럽게 흘려보내는 캡처 엔진.
 *
 * 1) 화면 회전을 따라간다.
 *    - 지금 방향의 실제 해상도를 읽어 720p/540p 기준 목표 크기를 16의 배수로 계산하고
 *      (예: 1080x2400 → 576x1280), 그 크기의 VirtualDisplay를 만든다.
 *    - 회전하면 인코더 + VirtualDisplay를 새 크기로 다시 만든다(250ms 감시 + 회전 콜백).
 * 2) GPU 표면에 바로 그린다.
 *    - MediaCodec 입력 Surface를 VirtualDisplay의 출력으로 물려서 비트맵 복사/JPEG 압축이 없다.
 *      → 60fps에서도 CPU를 거의 쓰지 않고 대역폭은 720p 약 2.2Mbps.
 * 3) 처음 접속한 폰도 바로 화면이 나온다.
 *    - SPS/PPS 설정 패킷을 캐시해 두고, 보는 폰이 붙을 때 서버가 그대로 보낸다.
 *      동시에 인코더에 키프레임을 요청해서 첫 프레임부터 풀린다.
 * 4) 보는 폰이 없으면 VirtualDisplay 표면을 떼어내 인코딩 자체를 멈춘다(20대 상시 대기용).
 */
class ScreenCapture(
    private val context: Context,
    private val projection: MediaProjection,
    private val onConfig: (ByteArray) -> Unit,
    private val onFrame: (ByteArray) -> Unit,
    private val onSizeChanged: (Int, Int) -> Unit,
    private val onError: (String) -> Unit
) : DisplayManager.DisplayListener {

    companion object {
        private const val TAG = "A90Capture"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val FRAME_RATE = 60
        private const val I_FRAME_INTERVAL = 2
        private const val BIT_RATE_720 = 2_200_000
        private const val BIT_RATE_540 = 1_200_000
        private const val MIN_LONG_SIDE = 320
        private const val WATCHDOG_MS = 250L
    }

    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private val thread = HandlerThread("a90-capture").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var stopped = false

    /** 보는 폰이 없을 때는 인코딩을 멈춘다(20대를 켜둬도 CPU/발열을 아낌) */
    @Volatile
    var paused: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            handler.post {
                if (value) pauseNow() else resumeNow()
            }
        }

    /** 보내는 쪽 긴 변 길이(1280 = 720p, 960 = 540p). 바꾸면 인코더를 새로 만든다. */
    @Volatile
    var qualityLongSide: Int = HostPrefs.LONG_SIDE_720
        set(value) {
            if (field == value) return
            field = value
            handler.post { rebuild(force = true) }
        }

    /** 1초 동안 실제로 보낸 프레임 수 */
    @Volatile
    var fps: Int = 0
        private set

    /** 마지막 설정 패킷(0x01 + width/height + SPS/PPS). 새로 붙은 폰에 그대로 보낸다. */
    @Volatile
    var latestConfig: ByteArray? = null
        private set

    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var encodedWidth = 0
    private var encodedHeight = 0
    private var generation = 0

    private var lastRotation = -1
    private var surfaceDetached = false
    private var lastFailureAt = 0L

    private var framesInWindow = 0
    private var windowStart = SystemClock.elapsedRealtime()

    private val watchdog = object : Runnable {
        override fun run() {
            if (stopped) return
            if (!paused) rebuild(force = false)
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    fun start() {
        try {
            displayManager.registerDisplayListener(this, handler)
        } catch (_: Throwable) {
        }
        handler.post {
            rebuild(force = true)
            handler.postDelayed(watchdog, WATCHDOG_MS)
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        try {
            handler.post {
                try {
                    displayManager.unregisterDisplayListener(this)
                } catch (_: Throwable) {
                }
                releaseSession()
                thread.quitSafely()
            }
        } catch (_: Throwable) {
        }
    }

    /** 새로 붙은 폰이 첫 화면을 바로 받도록 키프레임을 요청한다. */
    fun requestSyncFrame() {
        handler.post { requestSyncFrameNow() }
    }

    // DisplayManager.DisplayListener
    override fun onDisplayAdded(displayId: Int) {
    }

    override fun onDisplayRemoved(displayId: Int) {
    }

    override fun onDisplayChanged(displayId: Int) {
        if (displayId == Display.DEFAULT_DISPLAY) {
            handler.post { rebuild(force = false) }
        }
    }

    /**
     * 지금 방향의 실제 화면 크기 → 720p/540p 목표 크기(16의 배수)로 인코더를 (다시) 만든다.
     */
    private fun rebuild(force: Boolean) {
        if (stopped) return
        // 멈춰 있을 때는 만들지 않는다(보는 폰이 붙으면 그때 새로 만든다).
        if (paused) return

        val display = try {
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (_: Throwable) {
            null
        } ?: return

        val rotation = try {
            display.rotation
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }

        val metrics = DisplayMetrics()
        try {
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        } catch (_: Throwable) {
            return
        }
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        if (width <= 0 || height <= 0) return

        // 회전에 따라 기기마다 값이 뒤집혀 오는 경우가 있어 방향에 맞춰 정규화한다.
        val landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        if (landscape && width < height) {
            val swap = width
            width = height
            height = swap
        }
        if (!landscape && width > height) {
            val swap = width
            width = height
            height = swap
        }

        val (targetWidth, targetHeight) = targetSize(width, height)
        if (targetWidth <= 0 || targetHeight <= 0) return

        val same = !force && encoder != null && virtualDisplay != null &&
            targetWidth == encodedWidth && targetHeight == encodedHeight &&
            rotation == lastRotation
        if (same) return

        // 실패 직후 3초는 다시 시도하지 않는다(같은 오류로 계속 인코더를 만들지 않도록).
        if (lastFailureAt != 0L && SystemClock.elapsedRealtime() - lastFailureAt < 3000L) return

        lastRotation = rotation
        if (replaceSession(targetWidth, targetHeight, width, rotation)) {
            lastFailureAt = 0L
        } else {
            lastFailureAt = SystemClock.elapsedRealtime()
            lastRotation = -1
        }
    }

    /**
     * 실제 화면 비율을 유지한 채 긴 변을 qualityLongSide로 줄이고 16의 배수로 맞춘다.
     * (1080x2400 → 576x1280, 1280x576 / 540p는 432x960, 960x432)
     */
    private fun targetSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        if (sourceWidth <= 0 || sourceHeight <= 0) return 0 to 0
        val longSide = qualityLongSide.coerceIn(MIN_LONG_SIDE, 2400)
        val sourceLongSide = maxOf(sourceWidth, sourceHeight)
        val scale = if (sourceLongSide <= longSide) 1f else longSide.toFloat() / sourceLongSide
        val width = align16((sourceWidth * scale).roundToInt())
        val height = align16((sourceHeight * scale).roundToInt())
        return width to height
    }

    private fun align16(value: Int): Int {
        val rounded = ((value + 8) / 16) * 16
        return if (rounded < 16) 16 else rounded
    }

    private fun replaceSession(
        targetWidth: Int,
        targetHeight: Int,
        nativeWidth: Int,
        rotation: Int
    ): Boolean {
        releaseSession()

        val bitRate = if (qualityLongSide <= HostPrefs.LONG_SIDE_540) BIT_RATE_540 else BIT_RATE_720
        val newEncoder: MediaCodec
        val surface: Surface
        try {
            val format = MediaFormat.createVideoFormat(MIME, targetWidth, targetHeight)
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            // 화면이 멈춰 있어 표면에 새 프레임이 없어도 100ms마다 직전 프레임을 다시 내보낸다.
            // → 접속 직후 키프레임 요청이 바로 처리되어 "검은 화면에서 기다리는" 일이 없다.
            format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            newEncoder = MediaCodec.createEncoderByType(MIME)
            newEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = newEncoder.createInputSurface()
            newEncoder.start()
        } catch (t: Throwable) {
            Log.w(TAG, "encoder setup failed", t)
            onError("화면 인코더를 시작하지 못했어요: ${t.javaClass.simpleName}")
            return false
        }

        encoder = newEncoder
        inputSurface = surface
        encodedWidth = targetWidth
        encodedHeight = targetHeight
        surfaceDetached = false
        latestConfig = null
        generation++
        startOutputLoop(newEncoder, generation)

        // VirtualDisplay 크기 = 인코더 크기(16배수·원본 비율 유지) → 잘림/찌그러짐 없음.
        // 밀도는 원본 대비 비율로 낮춰 화면이 논리적으로 같은 크기로 보이게 한다.
        val nativeDpi = context.resources.displayMetrics.densityDpi
        val densityDpi = (nativeDpi.toFloat() * targetWidth / nativeWidth)
            .roundToInt()
            .coerceAtLeast(72)

        val display = try {
            projection.createVirtualDisplay(
                "A90Remote-${targetWidth}x$targetHeight",
                targetWidth,
                targetHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                handler
            )
        } catch (t: Throwable) {
            Log.w(TAG, "createVirtualDisplay failed", t)
            null
        }

        if (display == null) {
            onError("가상 디스플레이를 만들지 못했어요")
            releaseSession()
            return false
        }

        virtualDisplay = display
        Log.i(TAG, "encoder ${targetWidth}x$targetHeight rotation=$rotation bitrate=$bitRate")
        onSizeChanged(targetWidth, targetHeight)
        return true
    }

    /**
     * 인코더 출력을 계속 꺼내 보는 폰으로 보낸다.
     * dequeueOutputBuffer 는 인코더가 바뀌면(회전/화질) 예외로 빠져나온다.
     */
    private fun startOutputLoop(codec: MediaCodec, owner: Int) {
        val loop = Thread({
            val info = MediaCodec.BufferInfo()
            while (!stopped && owner == generation) {
                val index = try {
                    codec.dequeueOutputBuffer(info, 10_000L)
                } catch (_: Throwable) {
                    break
                }

                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    handleFormatChanged(codec)
                    continue
                }
                if (index < 0) {
                    tickFps()
                    continue
                }

                try {
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null) {
                            val data = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(data)
                            if (!paused) {
                                framesInWindow++
                                onFrame(Protocol.video(data, 0, data.size))
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (_: Throwable) {
                    break
                }
                tickFps()
            }
        }, "a90-enc-output-$owner")
        loop.isDaemon = true
        loop.start()
    }

    private fun handleFormatChanged(codec: MediaCodec) {
        val format = try {
            codec.outputFormat
        } catch (_: Throwable) {
            return
        }
        val csd = readCsd(format) ?: return
        val width = if (encodedWidth > 0) encodedWidth else format.getInteger(MediaFormat.KEY_WIDTH)
        val height =
            if (encodedHeight > 0) encodedHeight else format.getInteger(MediaFormat.KEY_HEIGHT)
        if (width <= 0 || height <= 0) return
        val packet = Protocol.config(width, height, csd)
        latestConfig = packet
        onConfig(packet)
    }

    /** csd-0(SPS) + csd-1(PPS)를 하나로 합친다. 없으면 null. */
    private fun readCsd(format: MediaFormat): ByteArray? {
        var combined = ByteArray(0)
        var found = false
        for (index in 0..1) {
            val key = "csd-$index"
            if (!format.containsKey(key)) continue
            val buffer = try {
                format.getByteBuffer(key)
            } catch (_: Throwable) {
                continue
            } ?: continue
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            combined += bytes
            found = true
        }
        return if (found && combined.isNotEmpty()) combined else null
    }

    private fun tickFps() {
        val now = SystemClock.elapsedRealtime()
        if (now - windowStart >= 1000L) {
            fps = framesInWindow
            framesInWindow = 0
            windowStart = now
        }
    }

    private fun pauseNow() {
        if (stopped) return
        if (surfaceDetached) return
        try {
            virtualDisplay?.surface = null
            surfaceDetached = true
            Log.i(TAG, "encoding paused (surface detached)")
        } catch (t: Throwable) {
            // 표면을 떼지 못하는 기기에서는 프레임을 버리는 방식으로 대신한다.
            Log.w(TAG, "detach surface failed", t)
        }
    }

    private fun resumeNow() {
        if (stopped) return
        if (encoder == null || virtualDisplay == null) {
            rebuild(force = true)
            return
        }
        // 멈춰 있는 동안 화면이 돌아갔을 수 있다. 먼저 확인하고 필요하면 새로 만든다.
        rebuild(force = false)
        val display = virtualDisplay ?: return
        val surface = inputSurface ?: return
        if (surfaceDetached) {
            try {
                display.surface = surface
                surfaceDetached = false
                Log.i(TAG, "encoding resumed")
            } catch (t: Throwable) {
                Log.w(TAG, "attach surface failed", t)
                rebuild(force = true)
                return
            }
        }
        requestSyncFrameNow()
    }

    private fun requestSyncFrameNow() {
        val codec = encoder ?: return
        try {
            codec.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            )
        } catch (_: Throwable) {
        }
    }

    private fun releaseSession() {
        generation++
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        surfaceDetached = false

        try {
            encoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            encoder?.release()
        } catch (_: Throwable) {
        }
        encoder = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        encodedWidth = 0
        encodedHeight = 0
        fps = 0
        framesInWindow = 0
        windowStart = SystemClock.elapsedRealtime()
    }
}
