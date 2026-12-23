package com.jjanggyu.a90remote.host

import android.content.Context

/**
 * 공기계(호스트) 쪽 설정. 서비스와 화면이 같은 프로세스라 prefs로 주고받는다.
 */
object HostPrefs {

    private const val NAME = "a90_remote_host"
    private const val KEY_PIN_ENABLED = "pin_enabled"
    private const val KEY_PIN = "pin"
    private const val KEY_LONG_SIDE = "long_side"
    private const val KEY_PORT = "port"
    private const val KEY_VOLUME_LOCK = "volume_lock"
    private const val KEY_DIM = "dim_screen"
    private const val KEY_OCR_ENABLED = "ocr_enabled"
    private const val KEY_OCR_KEYWORDS = "ocr_keywords"
    private const val KEY_SAVED_VOLUME = "saved_volume"
    private const val KEY_SAVED_BRIGHTNESS = "saved_brightness"
    private const val KEY_SAVED_BRIGHTNESS_MODE = "saved_brightness_mode"
    private const val KEY_OVERLAY_HINT_SHOWN = "overlay_hint_shown"

    const val DEFAULT_PORT = 8765
    const val LONG_SIDE_720 = 1280
    const val LONG_SIDE_540 = 960

    /** 리모컨에서 아무것도 보내지 않았을 때 자동 클릭할 기본 글자들 */
    const val DEFAULT_KEYWORDS = "수락,완료,건너뛰기,확인,다음,재접속"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun port(context: Context): Int {
        val p = prefs(context).getInt(KEY_PORT, DEFAULT_PORT)
        return if (p in 1024..65535) p else DEFAULT_PORT
    }

    fun setPort(context: Context, port: Int) {
        prefs(context).edit().putInt(KEY_PORT, port).apply()
    }

    fun longSide(context: Context): Int {
        val v = prefs(context).getInt(KEY_LONG_SIDE, LONG_SIDE_720)
        return if (v > 0) v else LONG_SIDE_720
    }

    fun setLongSide(context: Context, longSide: Int) {
        prefs(context).edit().putInt(KEY_LONG_SIDE, longSide).apply()
    }

    fun isPinEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_PIN_ENABLED, false)

    fun setPinEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PIN_ENABLED, enabled).apply()
    }

    fun rawPin(context: Context): String = prefs(context).getString(KEY_PIN, "") ?: ""

    fun setPin(context: Context, pin: String) {
        prefs(context).edit().putString(KEY_PIN, pin).apply()
    }

    /**
     * 서버가 요구할 PIN. 빈 문자열이면 잠금 없음.
     * PIN 사용이 켜져 있는데 4자리가 아니면 안전하게 "0000"으로 잠근다.
     */
    fun requiredPin(context: Context): String {
        if (!isPinEnabled(context)) return ""
        val pin = rawPin(context)
        return if (pin.length == 4 && pin.all { it.isDigit() }) pin else "0000"
    }

    // ------------------------------------------------------------ 공기계 보호

    /** 송출 중 게임 소리가 새지 않도록 미디어 볼륨을 0으로 고정 (기본 켜짐) */
    fun isVolumeLockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOLUME_LOCK, true)

    fun setVolumeLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOLUME_LOCK, enabled).apply()
    }

    /** 송출 중 화면을 최저 밝기로 유지해 발열·번인 줄이기 (기본 켜짐) */
    fun isDimEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_DIM, true)

    fun setDimEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DIM, enabled).apply()
    }

    /** 볼륨을 0으로 만들기 전의 원래 값(-1이면 아직 저장 안 함) */
    fun savedVolume(context: Context): Int = prefs(context).getInt(KEY_SAVED_VOLUME, -1)

    fun setSavedVolume(context: Context, volume: Int) {
        prefs(context).edit().putInt(KEY_SAVED_VOLUME, volume).apply()
    }

    /** 밝기를 낮추기 전의 원래 값(-1이면 아직 저장 안 함) */
    fun savedBrightness(context: Context): Int = prefs(context).getInt(KEY_SAVED_BRIGHTNESS, -1)

    fun setSavedBrightness(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_SAVED_BRIGHTNESS, value).apply()
    }

    /** 원래 밝기 모드(자동=1 / 수동=0), -1이면 아직 저장 안 함 */
    fun savedBrightnessMode(context: Context): Int =
        prefs(context).getInt(KEY_SAVED_BRIGHTNESS_MODE, -1)

    fun setSavedBrightnessMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_SAVED_BRIGHTNESS_MODE, mode).apply()
    }

    /** '다른 앱 위에 표시'(화면 꺼짐 방지) 권한 안내를 이미 한 번 띄웠는지 */
    fun isOverlayHintShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OVERLAY_HINT_SHOWN, false)

    fun setOverlayHintShown(context: Context, shown: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_HINT_SHOWN, shown).apply()
    }

    // ------------------------------------------------------------ OCR 자동 클릭

    fun isOcrEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OCR_ENABLED, false)

    fun setOcrEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OCR_ENABLED, enabled).apply()
    }

    fun ocrKeywords(context: Context): String {
        val v = prefs(context).getString(KEY_OCR_KEYWORDS, DEFAULT_KEYWORDS)
        return if (v.isNullOrBlank()) DEFAULT_KEYWORDS else v
    }

    fun setOcrKeywords(context: Context, keywords: String) {
        prefs(context).edit().putString(KEY_OCR_KEYWORDS, keywords).apply()
    }
}
