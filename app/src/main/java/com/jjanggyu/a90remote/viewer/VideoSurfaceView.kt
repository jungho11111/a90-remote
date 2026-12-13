package com.jjanggyu.a90remote.viewer

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * H.264 디코더가 직접 그리는 SurfaceView.
 *
 * 비트맵을 만들지 않고 GPU 표면에 바로 출력한다(60fps에서도 메모리 할당 없음).
 * 영상 비율에 딱 맞게 자기 크기를 잡아서 레터박스 없이 꽉 차고,
 * 터치 좌표는 영상 안 기준(0..1)으로 그대로 바꿔 넘긴다.
 */
class VideoSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    interface GestureListener {
        fun onTap(nx: Float, ny: Float)
        fun onSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long)
        fun onTouchDown(nx: Float, ny: Float)
        fun onTouchMove(nx: Float, ny: Float)
        fun onTouchUp(nx: Float, ny: Float)
    }

    var gestureListener: GestureListener? = null

    /** 영상 가로/세로 비율. 0이면 아직 영상이 없다는 뜻. */
    private var videoAspect = 0f

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastMoveTime = 0L
    private var touchActive = false
    private var streamStarted = false
    private var downNormX = 0f
    private var downNormY = 0f
    private var maxDistance = 0f
    private val touchSlop = resources.displayMetrics.density * 8f
    private val pendingDown = Runnable {
        if (touchActive && !streamStarted) {
            streamStarted = true
            gestureListener?.onTouchDown(downNormX, downNormY)
        }
    }

    private fun startContinuousIfNeeded() {
        if (!streamStarted && touchActive) {
            removeCallbacks(pendingDown)
            streamStarted = true
            gestureListener?.onTouchDown(downNormX, downNormY)
        }
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val aspect = width.toFloat() / height
        if (abs(aspect - videoAspect) < 0.0005f) return
        videoAspect = aspect
        requestLayout()
    }

    fun clearVideo() {
        if (videoAspect == 0f) return
        videoAspect = 0f
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentWidth = MeasureSpec.getSize(widthMeasureSpec)
        val parentHeight = MeasureSpec.getSize(heightMeasureSpec)
        if (videoAspect <= 0f || parentWidth <= 0 || parentHeight <= 0) {
            setMeasuredDimension(parentWidth, parentHeight)
            return
        }
        val parentAspect = parentWidth.toFloat() / parentHeight
        if (videoAspect > parentAspect) {
            setMeasuredDimension(parentWidth, (parentWidth / videoAspect).roundToInt())
        } else {
            setMeasuredDimension((parentHeight * videoAspect).roundToInt(), parentHeight)
        }
    }

    private fun toNormalized(x: Float, y: Float): Pair<Float, Float>? {
        if (width <= 0 || height <= 0) return null
        // 이 뷰 자체가 영상 영역과 1:1이라 여백 계산이 필요 없다.
        val nx = x / width
        val ny = y / height
        if (nx < -0.02f || nx > 1.02f || ny < -0.02f || ny > 1.02f) return null
        return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(pendingDown)
                downX = event.x
                downY = event.y
                downTime = event.eventTime
                lastMoveTime = event.eventTime
                maxDistance = 0f
                streamStarted = false
                val start = toNormalized(event.x, event.y)
                touchActive = start != null
                if (start != null) {
                    downNormX = start.first
                    downNormY = start.second
                    postDelayed(pendingDown, TAP_HOLD_THRESHOLD_MS)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val distance = hypot(
                    (event.x - downX).toDouble(),
                    (event.y - downY).toDouble()
                ).toFloat()
                if (distance > maxDistance) maxDistance = distance
                if (touchActive && distance >= touchSlop) {
                    startContinuousIfNeeded()
                }
                if (touchActive && streamStarted && event.eventTime - lastMoveTime >= MOVE_INTERVAL_MS) {
                    val pos = toNormalized(event.x, event.y)
                    if (pos != null) {
                        lastMoveTime = event.eventTime
                        gestureListener?.onTouchMove(pos.first, pos.second)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(pendingDown)
                val pos = toNormalized(event.x, event.y) ?: toNormalized(downX, downY)
                if (touchActive && pos != null) {
                    if (streamStarted) {
                        gestureListener?.onTouchUp(pos.first, pos.second)
                    } else {
                        gestureListener?.onTap(pos.first, pos.second)
                    }
                }
                touchActive = false
                streamStarted = false
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(pendingDown)
                val pos = toNormalized(event.x, event.y) ?: toNormalized(downX, downY)
                if (touchActive && streamStarted && pos != null) {
                    gestureListener?.onTouchUp(pos.first, pos.second)
                }
                touchActive = false
                streamStarted = false
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    companion object {
        /** 20ms마다 이동을 보내 60fps 화면과 리듬을 맞춘다. */
        private const val MOVE_INTERVAL_MS = 20L
        /** 110ms 안에 떼면 깔끔한 단발 탭(onTap)으로 처리해 0.1초 터치도 즉시 먹히게 한다. */
        private const val TAP_HOLD_THRESHOLD_MS = 110L
    }
}
