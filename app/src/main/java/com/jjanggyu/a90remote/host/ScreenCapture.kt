package com.jjanggyu.a90remote.host

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * 회전을 따라가는 화면 캡처.
 *
 * 1) 캡처(VirtualDisplay)는 **지금 화면의 실제 해상도 그대로** 만든다.
 *    → 안드로이드 11/12는 작은 가상 디스플레이로 미러링할 때 확대/축소를 보장하지 않아
 *      화면 일부만 잘려 나올 수 있기 때문. 네이티브 크기면 항상 1:1로 정확히 잡힌다.
 * 2) 화면이 돌아가면(가로 게임 실행 등) 새 방향의 실제 크기로 VirtualDisplay/ImageReader를
 *    다시 만든다. 그래서 가로 게임도 세로 홈 화면도 늘리거나 잘리지 않는다.
 * 3) 보내기 직전에 720p(긴 변 1280) / 540p(960)로 줄여 JPEG로 압축한다.
 *    화질 전환은 캡처를 다시 만들지 않고 이 단계에서만 바뀐다.
 */
class ScreenCapture(
    private val context: Context,
    private val projection: MediaProjection,
    private val onFrame: (ByteArray) -> Unit,
    private val onSizeChanged: (Int, Int) -> Unit,
    private val onError: (String) -> Unit
) : DisplayManager.DisplayListener {

    companion object {
        private const val TAG = "A90Capture"
        private const val JPEG_QUALITY = 75
        private const val TARGET_FPS = 15
        private const val MIN_LONG_SIDE = 320
    }

    private val displayManager =
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

    private val thread = HandlerThread("a90-capture").apply { start() }
    private val handler = Handler(thread.looper)

    /** 보내는 쪽 긴 변 길이(1280 = 720p, 960 = 540p) */
    @Volatile
    var qualityLongSide: Int = HostPrefs.LONG_SIDE_720

    /** 보는 폰이 없을 때는 인코딩을 건너뛴다(20대를 켜둬도 CPU/배터리를 아낌) */
    @Volatile
    var paused: Boolean = true

    /** 1초 동안 실제로 보낸 프레임 수 */
    @Volatile
    var fps: Int = 0
        private set

    @Volatile
    private var stopped = false

    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private var lastCaptureWidth = 0
    private var lastCaptureHeight = 0
    private var lastRotation = -1
    private var lastSentWidth = 0
    private var lastSentHeight = 0
    private var lastFrameAt = 0L
    private var framesInWindow = 0
    private var windowStart = SystemClock.elapsedRealtime()

    // 프레임마다 비트맵을 새로 만들지 않고 재사용한다(20대 동시 송출 시 GC 부담 감소)
    private var paddedBitmap: Bitmap? = null
    private var scaledBitmap: Bitmap? = null
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val scaleSource = Rect()
    private val scaleTarget = Rect()

    private val watchdog = object : Runnable {
        override fun run() {
            if (stopped) return
            rebuild(force = false)
            handler.postDelayed(this, 700L)
        }
    }

    fun start() {
        try {
            displayManager.registerDisplayListener(this, handler)
        } catch (_: Throwable) {
        }
        handler.post {
            rebuild(force = true)
            handler.postDelayed(watchdog, 700L)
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
                releaseDisplay()
                try {
                    paddedBitmap?.recycle()
                    scaledBitmap?.recycle()
                } catch (_: Throwable) {
                }
                paddedBitmap = null
                scaledBitmap = null
                thread.quitSafely()
            }
        } catch (_: Throwable) {
        }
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
     * 지금 방향의 실제 화면 크기(가로면 가로로)로 캡처를 (다시) 만든다.
     */
    private fun rebuild(force: Boolean) {
        if (stopped) return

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

        val same = width == lastCaptureWidth && height == lastCaptureHeight &&
            rotation == lastRotation && virtualDisplay != null
        if (same) {
            if (force) publishSentSize(width, height)
            return
        }

        val densityDpi = context.resources.displayMetrics.densityDpi

        // 1) 이미 만든 가상 디스플레이의 크기만 바꾸는 경로 (안드로이드 14+는 재생성이 막힘)
        if (!force && virtualDisplay != null && tryResize(width, height, densityDpi)) {
            lastCaptureWidth = width
            lastCaptureHeight = height
            lastRotation = rotation
            publishSentSize(width, height)
            return
        }

        // 2) 새로 만드는 경로 (안드로이드 11/12 A90이 쓰는 경로)
        releaseDisplay()
        try {
            val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
            val newDisplay = projection.createVirtualDisplay(
                "A90Remote-${width}x$height",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface,
                null,
                handler
            )
            if (newDisplay == null) {
                closeReader(newReader)
                onError("가상 디스플레이를 만들지 못했어요")
                return
            }
            reader = newReader
            virtualDisplay = newDisplay
            Log.i(TAG, "capture ${width}x$height rotation=$rotation")
        } catch (t: Throwable) {
            Log.w(TAG, "createVirtualDisplay failed", t)
            onError("화면 캡처 실패: ${t.javaClass.simpleName}")
            return
        }

        lastCaptureWidth = width
        lastCaptureHeight = height
        lastRotation = rotation
        lastSentWidth = 0
        lastSentHeight = 0
        publishSentSize(width, height)
    }

    /**
     * 같은 VirtualDisplay에 새 크기/새 Surface를 붙인다. 재생성이 막히는 OS용 경로.
     */
    private fun tryResize(width: Int, height: Int, densityDpi: Int): Boolean {
        val display = virtualDisplay ?: return false
        return try {
            display.resize(width, height, densityDpi)
            val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            newReader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
            val old = reader
            display.surface = newReader.surface
            reader = newReader
            old?.let { closeReader(it) }
            Log.i(TAG, "capture resized ${width}x$height")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "resize failed", t)
            false
        }
    }

    private fun publishSentSize(captureWidth: Int, captureHeight: Int) {
        val (sentWidth, sentHeight) = targetSize(captureWidth, captureHeight)
        if (sentWidth != lastSentWidth || sentHeight != lastSentHeight) {
            lastSentWidth = sentWidth
            lastSentHeight = sentHeight
        }
        onSizeChanged(sentWidth, sentHeight)
    }

    /** 실제 화면 비율을 유지한 채 긴 변을 qualityLongSide로 줄인 크기 */
    private fun targetSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
        if (sourceWidth <= 0 || sourceHeight <= 0) return 0 to 0
        val longSide = qualityLongSide.coerceIn(MIN_LONG_SIDE, 2400)
        val sourceLongSide = maxOf(sourceWidth, sourceHeight)
        if (sourceLongSide <= longSide) return sourceWidth to sourceHeight

        val scale = longSide.toFloat() / sourceLongSide
        var width = (sourceWidth * scale).roundToInt()
        var height = (sourceHeight * scale).roundToInt()
        width = (width / 2) * 2
        height = (height / 2) * 2
        if (width < 16) width = 16
        if (height < 16) height = 16
        return width to height
    }

    private fun onImageAvailable(imageReader: ImageReader) {
        val image: Image? = try {
            imageReader.acquireLatestImage()
        } catch (_: Throwable) {
            null
        }
        if (image == null) return

        try {
            if (stopped || paused) return
            val now = SystemClock.elapsedRealtime()
            if (now - windowStart >= 1000L) {
                fps = framesInWindow
                framesInWindow = 0
                windowStart = now
            }
            val minInterval = 1000L / TARGET_FPS
            if (now - lastFrameAt < minInterval) return
            lastFrameAt = now

            val jpeg = encodeJpeg(image) ?: return
            framesInWindow++
            onFrame(jpeg)
        } catch (t: Throwable) {
            Log.w(TAG, "frame failed", t)
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun encodeJpeg(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || pixelStride <= 0) return null

        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + rowPadding / pixelStride
        if (paddedWidth <= 0) return null

        val (targetWidth, targetHeight) = targetSize(width, height)
        if (targetWidth <= 0 || targetHeight <= 0) return null

        if (targetWidth != lastSentWidth || targetHeight != lastSentHeight) {
            lastSentWidth = targetWidth
            lastSentHeight = targetHeight
            onSizeChanged(targetWidth, targetHeight)
        }

        val padded = paddedFor(paddedWidth, height)
        try {
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)
        } catch (t: Throwable) {
            Log.w(TAG, "copyPixels failed", t)
            return null
        }

        val scaled = scaledFor(targetWidth, targetHeight)
        scaleSource.set(0, 0, width, height)
        scaleTarget.set(0, 0, targetWidth, targetHeight)
        Canvas(scaled).drawBitmap(padded, scaleSource, scaleTarget, scalePaint)

        val out = ByteArrayOutputStream(64 * 1024)
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return out.toByteArray()
    }

    private fun paddedFor(width: Int, height: Int): Bitmap {
        val existing = paddedBitmap
        if (existing != null && !existing.isRecycled && existing.width == width &&
            existing.height == height
        ) {
            return existing
        }
        if (existing != null && !existing.isRecycled) existing.recycle()
        val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        paddedBitmap = created
        return created
    }

    private fun scaledFor(width: Int, height: Int): Bitmap {
        val existing = scaledBitmap
        if (existing != null && !existing.isRecycled && existing.width == width &&
            existing.height == height
        ) {
            return existing
        }
        if (existing != null && !existing.isRecycled) existing.recycle()
        val created = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        scaledBitmap = created
        return created
    }

    private fun closeReader(imageReader: ImageReader) {
        try {
            imageReader.setOnImageAvailableListener(null, null)
        } catch (_: Throwable) {
        }
        try {
            while (true) {
                val image = imageReader.acquireLatestImage() ?: break
                image.close()
            }
        } catch (_: Throwable) {
        }
        try {
            imageReader.close()
        } catch (_: Throwable) {
        }
    }

    private fun releaseDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        reader?.let { closeReader(it) }
        reader = null
    }
}
