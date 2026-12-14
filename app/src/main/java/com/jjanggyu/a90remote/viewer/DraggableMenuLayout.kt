package com.jjanggyu.a90remote.viewer

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.roundToInt

/**
 * 접혀 있을 때(☰)나 펼쳐진 메뉴바 상태 모두에서
 * 어디를 잡고 끌어도 메뉴 전체가 함께 이동하고 화면 밖으로 절대 나가지 않는 컨테이너.
 *
 * SurfaceView 위에서 translationX/Y로 이동하면 일부 기기에서 클리핑/가려짐이 생기므로
 * FrameLayout.LayoutParams의 leftMargin/topMargin을 직접 갱신한다.
 */
class DraggableMenuLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downRawX = 0f
    private var downRawY = 0f
    private var startMarginX = 0
    private var startMarginY = 0
    private var dragging = false
    private var initialized = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                val lp = layoutParams as? FrameLayout.LayoutParams
                startMarginX = lp?.leftMargin ?: left
                startMarginY = lp?.topMargin ?: top
                dragging = false
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (dx * dx + dy * dy > touchSlop * touchSlop) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                val lp = layoutParams as? FrameLayout.LayoutParams
                startMarginX = lp?.leftMargin ?: left
                startMarginY = lp?.topMargin ?: top
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!dragging && dx * dx + dy * dy > touchSlop * touchSlop) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) {
                    applyClampedPosition(startMarginX + dx.roundToInt(), startMarginY + dy.roundToInt())
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun clampInsideParent() {
        val p = parent as? View ?: return
        if (p.width <= 0 || p.height <= 0 || width <= 0 || height <= 0) return
        if (!initialized) {
            initialized = true
            val topPad = (16f * resources.displayMetrics.density).roundToInt()
            applyClampedPosition((p.width - width) / 2, topPad)
            return
        }
        val lp = layoutParams as? FrameLayout.LayoutParams ?: return
        applyClampedPosition(lp.leftMargin, lp.topMargin)
    }

    private fun applyClampedPosition(targetX: Int, targetY: Int) {
        val p = parent as? View ?: return
        if (p.width <= 0 || p.height <= 0 || width <= 0 || height <= 0) return
        val margin = (10f * resources.displayMetrics.density).roundToInt()
        val topMargin = (14f * resources.displayMetrics.density).roundToInt()
        val maxX = (p.width - width - margin).coerceAtLeast(margin)
        val maxY = (p.height - height - margin).coerceAtLeast(topMargin)
        val clampedX = targetX.coerceIn(margin, maxX)
        val clampedY = targetY.coerceIn(topMargin, maxY)
        val lp = layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.gravity != (Gravity.TOP or Gravity.START) || lp.leftMargin != clampedX || lp.topMargin != clampedY) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = clampedX
            lp.topMargin = clampedY
            translationX = 0f
            translationY = 0f
            layoutParams = lp
        }
    }
}
