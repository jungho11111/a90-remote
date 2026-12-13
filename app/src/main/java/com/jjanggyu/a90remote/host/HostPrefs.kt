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

    const val DEFAULT_PORT = 8765
    const val LONG_SIDE_720 = 1280
    const val LONG_SIDE_540 = 960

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
}
