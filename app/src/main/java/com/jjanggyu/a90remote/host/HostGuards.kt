package com.jjanggyu.a90remote.host

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * 공기계를 오래 켜 두기 위한 두 가지 잠금.
 *
 * 1) [MediaVolumeGuard] : 송출 중 미디어 볼륨을 0으로 계속 되돌린다.
 *    (게임이 볼륨을 1로 올려도 다시 0 → 소리가 새지 않는다)
 * 2) [BrightnessGuard] : 화면 밝기를 최저로 낮춰 발열·번인을 줄인다.
 *    WRITE_SETTINGS 권한이 있으면 시스템 밝기를 직접, 없으면 화면(Activity)만 어둡게.
 *
 * 둘 다 송출이 끝나면 원래 값으로 되돌린다.
 */
object MediaVolumeGuard {

    private const val TAG = "A90Volume"
    private const val INTERVAL_MS = 3000L

    private val handler = Handler(Looper.getMainLooper())

    private var running = false
    private var audioManager: AudioManager? = null
    private var appContext: Context? = null

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            mute()
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    fun start(context: Context) {
        val app = context.applicationContext
        appContext = app
        audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (running) {
            mute()
            return
        }
        running = true
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    fun stop(context: Context) {
        running = false
        handler.removeCallbacks(ticker)
        val app = context.applicationContext
        val manager = audioManager ?: (app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
        try {
            val saved = HostPrefs.savedVolume(app)
            if (saved in 0..100) {
                manager?.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "restore failed", t)
        }
        HostPrefs.setSavedVolume(app, -1)
        audioManager = null
        appContext = null
    }

    private fun mute() {
        val app = appContext ?: return
        val manager = audioManager ?: return
        try {
            val current = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (current == 0) return
            // 사용자가 직접 올린 값이든 게임이 올린 값이든, 처음 0으로 만들 때의 값을 기억해 둔다.
            if (HostPrefs.savedVolume(app) < 0) HostPrefs.setSavedVolume(app, current)
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "mute failed", t)
        }
    }
}

object BrightnessGuard {

    private const val TAG = "A90Bright"
    private const val MIN_BRIGHTNESS = 1

    /** 시스템 밝기를 직접 바꿀 수 있는지(설정 → 특수 권한) */
    fun canWrite(context: Context): Boolean = try {
        Settings.System.canWrite(context)
    } catch (_: Throwable) {
        false
    }

    fun openPermission(context: Context) {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {
            }
        }
    }

    /** 최저 밝기로 내린다(권한이 있을 때만 실제로 바뀐다). 주기적으로 다시 불러도 안전. */
    fun apply(context: Context) {
        val app = context.applicationContext
        if (!HostPrefs.isDimEnabled(app)) return
        if (!canWrite(app)) return
        val resolver = app.contentResolver
        try {
            val mode = Settings.System.getInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            val current = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1)

            if (HostPrefs.savedBrightness(app) < 0 && current > MIN_BRIGHTNESS) {
                HostPrefs.setSavedBrightness(app, current)
                HostPrefs.setSavedBrightnessMode(app, mode)
            }
            // 자동 밝기로 두면 아래 값이 무시되므로 수동으로 바꿔야 실제로 어두워진다.
            if (mode != Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL) {
                Settings.System.putInt(
                    resolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
            }
            if (current != MIN_BRIGHTNESS) {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, MIN_BRIGHTNESS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "apply failed", t)
        }
    }

    /** 원래 밝기·모드로 되돌린다. */
    fun restore(context: Context) {
        val app = context.applicationContext
        if (!canWrite(app)) {
            HostPrefs.setSavedBrightness(app, -1)
            HostPrefs.setSavedBrightnessMode(app, -1)
            return
        }
        val resolver = app.contentResolver
        val saved = HostPrefs.savedBrightness(app)
        val mode = HostPrefs.savedBrightnessMode(app)
        try {
            if (saved > 0 && saved <= 255) {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, saved)
            }
            if (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ||
                mode == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            ) {
                Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "restore failed", t)
        }
        HostPrefs.setSavedBrightness(app, -1)
        HostPrefs.setSavedBrightnessMode(app, -1)
    }

    /**
     * 권한이 없을 때의 대체 수단: 이 앱 화면만 아주 어둡게.
     * (게임 화면까지 어둡게 하려면 WRITE_SETTINGS 권한이 필요하다)
     */
    fun windowBrightness(context: Context): Float {
        if (!HostPrefs.isDimEnabled(context)) return android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (canWrite(context)) return android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        return 0.01f
    }

    /** 이 기기에서 '게임 화면까지' 어둡게 할 수 있는 상태인지 (안내 문구 표시용) */
    fun needsPermission(context: Context): Boolean =
        HostPrefs.isDimEnabled(context) && !canWrite(context)
}
