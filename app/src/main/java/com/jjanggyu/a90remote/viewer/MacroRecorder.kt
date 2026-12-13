package com.jjanggyu.a90remote.viewer

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * 보는 폰에서 손으로 한 동작(탭·스와이프·드래그)을 그대로 기억해 두었다가
 * 같은 순서로 다시 보내는 매크로.
 *
 * 저장 위치는 SharedPreferences 하나(JSON 배열)라서 앱을 껐다 켜도 그대로 남는다.
 * 재생은 RemoteViewActivity가 하고, 여기서는 기록/저장만 맡는다.
 */
data class MacroStep(
    val kind: String,
    val x: Double,
    val y: Double,
    val x2: Double = 0.0,
    val y2: Double = 0.0,
    val ms: Long = 0L,
    /** 앞 동작에서 이 동작까지 사람이 쉬었던 시간 */
    val delayMs: Long = 0L
) {
    /** 그대로 공기계에 보낼 제어 JSON */
    fun toJson(): String = when (kind) {
        "tap" -> """{"type":"tap","x":$x,"y":$y}"""
        "swipe" -> """{"type":"swipe","x1":$x,"y1":$y,"x2":$x2,"y2":$y2,"ms":$ms}"""
        "down" -> """{"type":"touch_down","x":$x,"y":$y}"""
        "move" -> """{"type":"touch_move","x":$x,"y":$y}"""
        else -> """{"type":"touch_up","x":$x,"y":$y}"""
    }

    companion object {
        fun fromJson(item: JSONObject): MacroStep = MacroStep(
            kind = item.optString("kind", "tap"),
            x = item.optDouble("x", 0.5),
            y = item.optDouble("y", 0.5),
            x2 = item.optDouble("x2", 0.0),
            y2 = item.optDouble("y2", 0.0),
            ms = item.optLong("ms", 0L),
            delayMs = item.optLong("delay", 0L)
        )
    }
}

class MacroRecorder(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(NAME, Context.MODE_PRIVATE)

    private val steps = ArrayList<MacroStep>()
    private var lastAt = 0L

    var isRecording: Boolean = false
        private set

    val recordedCount: Int
        get() = steps.size

    fun startRecording() {
        steps.clear()
        lastAt = SystemClock.elapsedRealtime()
        isRecording = true
    }

    /** 녹화를 끝내고 저장한다. 아무 동작도 없었으면 저장하지 않고 false. */
    fun stopRecording(): Boolean {
        if (!isRecording) return false
        isRecording = false
        if (steps.isEmpty()) return false
        save(steps)
        return true
    }

    fun recordTap(x: Double, y: Double) = add(MacroStep("tap", x, y, delayMs = nextDelay()))

    fun recordSwipe(x1: Double, y1: Double, x2: Double, y2: Double, ms: Long) =
        add(MacroStep("swipe", x1, y1, x2, y2, ms, nextDelay()))

    fun recordTouch(kind: String, x: Double, y: Double) =
        add(MacroStep(kind, x, y, delayMs = nextDelay()))

    private fun add(step: MacroStep) {
        if (!isRecording) return
        if (steps.size >= MAX_STEPS) return
        steps.add(step)
    }

    /** 사람이 쉬었던 시간(최대 4초까지만 기억해 재생이 늘어지지 않게) */
    private fun nextDelay(): Long {
        val now = SystemClock.elapsedRealtime()
        val gap = if (lastAt == 0L) 0L else (now - lastAt).coerceIn(0L, MAX_DELAY_MS)
        lastAt = now
        return gap
    }

    fun hasSaved(): Boolean = prefs.contains(KEY_STEPS)

    fun savedCount(): Int = load().size

    fun load(): List<MacroStep> {
        val raw = prefs.getString(KEY_STEPS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val result = ArrayList<MacroStep>(array.length())
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { result.add(MacroStep.fromJson(it)) }
            }
            result
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clear() {
        steps.clear()
        prefs.edit().remove(KEY_STEPS).apply()
    }

    private fun save(list: List<MacroStep>) {
        val array = JSONArray()
        for (step in list) {
            val item = JSONObject()
            item.put("kind", step.kind)
            item.put("x", step.x)
            item.put("y", step.y)
            item.put("x2", step.x2)
            item.put("y2", step.y2)
            item.put("ms", step.ms)
            item.put("delay", step.delayMs)
            array.put(item)
        }
        prefs.edit().putString(KEY_STEPS, array.toString()).apply()
    }

    companion object {
        private const val NAME = "a90_remote_macro"
        private const val KEY_STEPS = "steps"
        private const val MAX_STEPS = 3000
        private const val MAX_DELAY_MS = 4000L
    }
}

/**
 * 리모컨 도구 메뉴 설정(글자 인식 켜기/끄기, 자동으로 누를 글자).
 * 공기계에도 같은 값이 WebSocket으로 전달되지만, 앱을 껐다 켜도 기억하도록 여기에도 둔다.
 */
object ToolPrefs {

    const val DEFAULT_KEYWORDS = "수락,완료,건너뛰기,확인,다음,재접속"

    private const val NAME = "a90_remote_tools"
    private const val KEY_OCR_ENABLED = "ocr_enabled"
    private const val KEY_OCR_KEYWORDS = "ocr_keywords"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun isOcrEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OCR_ENABLED, false)

    fun setOcrEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OCR_ENABLED, enabled).apply()
    }

    fun keywords(context: Context): String {
        val value = prefs(context).getString(KEY_OCR_KEYWORDS, DEFAULT_KEYWORDS)
        return if (value.isNullOrBlank()) DEFAULT_KEYWORDS else value
    }

    fun setKeywords(context: Context, keywords: String) {
        prefs(context).edit().putString(KEY_OCR_KEYWORDS, keywords).apply()
    }
}
