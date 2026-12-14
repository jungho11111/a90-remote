package com.jjanggyu.a90remote.viewer

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout

/**
 * 접혀 있을 때(☰)나 펼쳐진 메뉴바 상태 모두에서
 * 어디를 잡고 끌어도 메뉴 전체가 함께 이동하고 화면 밖으로 절대 나가지 않는 컨테이너.
 */
class DraggableMenuLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private var initialized = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                startX = x
                startY = y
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
                startX = x
                startY = y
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
                    applyClampedPosition(startX + dx, startY + dy)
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
            val topPad = 16f * resources.displayMetrics.density
            applyClampedPosition((p.width - width) / 2f, topPad)
            return
        }
        applyClampedPosition(x, y)
    }

    private fun applyClampedPosition(targetX: Float, targetY: Float) {
        val p = parent as? View ?: return
        if (p.width <= 0 || p.height <= 0 || width <= 0 || height <= 0) return
        val margin = 10f * resources.displayMetrics.density
        val topMargin = 14f * resources.displayMetrics.density
        val maxX = (p.width - width - margin).coerceAtLeast(margin)
        val maxY = (p.height - height - margin).coerceAtLeast(topMargin)
        x = targetX.coerceIn(margin, maxX)
        y = targetY.coerceIn(topMargin, maxY)
    }
}
