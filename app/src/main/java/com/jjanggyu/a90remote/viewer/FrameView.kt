package com.jjanggyu.a90remote.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * 들어온 JPEG 프레임을 화면 비율 유지(fit)로 그리고,
 * 터치를 영상 안 좌표(0..1)로 바꿔 넘긴다. 여백(레터박스)을 눌러도 좌표가 어긋나지 않는다.
 */
class FrameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface GestureListener {
        fun onTap(nx: Float, ny: Float)
        fun onSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long)
        fun onTouchDown(nx: Float, ny: Float)
        fun onTouchMove(nx: Float, ny: Float)
        fun onTouchUp(nx: Float, ny: Float)
    }

    var gestureListener: GestureListener? = null

    private var bitmap: Bitmap? = null
    private val source = Rect()
    private val target = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastMoveTime = 0L
    private var touchActive = false
    private var maxDistance = 0f
    private val touchSlop = resources.displayMetrics.density * 8f

    fun setFrame(frame: Bitmap) {
        val previous = bitmap
        bitmap = frame
        computeTarget()
        invalidate()
        if (previous != null && previous !== frame && !previous.isRecycled) {
            previous.recycle()
        }
    }

    fun clearFrame() {
        val previous = bitmap
        bitmap = null
        invalidate()
        if (previous != null && !previous.isRecycled) previous.recycle()
    }

    /** 영상이 그려지는 실제 사각형(비율 유지) */
    fun videoRect(): RectF = RectF(target)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeTarget()
    }

    private fun computeTarget() {
        val frame = bitmap
        if (frame == null || frame.width <= 0 || frame.height <= 0 || width <= 0 || height <= 0) {
            target.setEmpty()
            return
        }
        val scale = minOf(width.toFloat() / frame.width, height.toFloat() / frame.height)
        val drawWidth = frame.width * scale
        val drawHeight = frame.height * scale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        target.set(left, top, left + drawWidth, top + drawHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frame = bitmap
        if (frame == null || frame.isRecycled || target.isEmpty) return
        source.set(0, 0, frame.width, frame.height)
        canvas.drawBitmap(frame, source, target, paint)
    }

    private fun toNormalized(x: Float, y: Float): Pair<Float, Float>? {
        if (target.isEmpty) return null
        val nx = (x - target.left) / target.width()
        val ny = (y - target.top) / target.height()
        if (nx < -0.02f || nx > 1.02f || ny < -0.02f || ny > 1.02f) return null
        return nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downTime = event.eventTime
                lastMoveTime = event.eventTime
                maxDistance = 0f
                val start = toNormalized(event.x, event.y)
                touchActive = start != null
                if (start != null) {
                    gestureListener?.onTouchDown(start.first, start.second)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val distance = hypot(
                    (event.x - downX).toDouble(),
                    (event.y - downY).toDouble()
                ).toFloat()
                if (distance > maxDistance) maxDistance = distance
                if (touchActive && event.eventTime - lastMoveTime >= 35L) {
                    val pos = toNormalized(event.x, event.y)
                    if (pos != null) {
                        lastMoveTime = event.eventTime
                        gestureListener?.onTouchMove(pos.first, pos.second)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val pos = toNormalized(event.x, event.y) ?: toNormalized(downX, downY)
                if (touchActive && pos != null) {
                    gestureListener?.onTouchUp(pos.first, pos.second)
                }
                touchActive = false
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                val pos = toNormalized(event.x, event.y) ?: toNormalized(downX, downY)
                if (touchActive && pos != null) {
                    gestureListener?.onTouchUp(pos.first, pos.second)
                }
                touchActive = false
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
