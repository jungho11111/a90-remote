package com.jjanggyu.a90remote

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.jjanggyu.a90remote.host.BrightnessGuard
import com.jjanggyu.a90remote.host.HostPrefs
import com.jjanggyu.a90remote.host.HostScreen
import com.jjanggyu.a90remote.host.HostState
import com.jjanggyu.a90remote.host.ScreenShareService
import com.jjanggyu.a90remote.viewer.ViewerScreen

class MainActivity : AppCompatActivity() {

    private lateinit var hostScreen: HostScreen
    private lateinit var viewerScreen: ViewerScreen
    private lateinit var hostView: View
    private lateinit var viewerView: View

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                ScreenShareService.start(this, result.resultCode, data)
            } else {
                Toast.makeText(this, R.string.toast_capture_denied, Toast.LENGTH_SHORT).show()
            }
        }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // 알림을 거부해도 화면 공유 자체는 동작한다.
        }

    // ‘다른 앱 위에 표시’ 설정 화면에서 돌아오면 안내를 마치고 바로 화면 공유로 이어간다.
    private val overlaySettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (!canDrawOverlays()) {
                Toast.makeText(this, R.string.toast_overlay_not_granted, Toast.LENGTH_LONG).show()
            }
            launchCapture()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        hostView = findViewById(R.id.hostScreen)
        viewerView = findViewById(R.id.viewerScreen)

        hostScreen = HostScreen(this, hostView) { requestScreenCapture() }
        viewerScreen = ViewerScreen(this, viewerView)

        val nav = findViewById<BottomNavigationView>(R.id.bottomNav)
        nav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_host -> {
                    showHost()
                    true
                }

                R.id.nav_viewer -> {
                    showViewer()
                    true
                }

                else -> false
            }
        }

        if (savedInstanceState == null) {
            nav.selectedItemId = R.id.nav_host
        }
        showHost()
        UpdateChecker.checkOnLaunch(this)
    }

    private fun showHost() {
        hostView.visibility = View.VISIBLE
        viewerView.visibility = View.GONE
        viewerScreen.onHidden()
        hostScreen.refresh()
        applyHostWindowBrightness()
    }

    private fun showViewer() {
        hostView.visibility = View.GONE
        viewerView.visibility = View.VISIBLE
        resetWindowBrightness()
        viewerScreen.refresh()
    }

    /**
     * 밝기 권한(WRITE_SETTINGS)이 없을 때의 대체 수단:
     * 공기계 탭을 보고 있는 동안 이 앱 화면만 아주 어둡게 유지한다.
     */
    private fun applyHostWindowBrightness() {
        try {
            val attrs = window.attributes
            val value = BrightnessGuard.windowBrightness(this)
            if (attrs.screenBrightness != value) {
                attrs.screenBrightness = value
                window.attributes = attrs
            }
        } catch (_: Throwable) {
        }
    }

    private fun resetWindowBrightness() {
        try {
            val attrs = window.attributes
            if (attrs.screenBrightness != android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
                attrs.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = attrs
            }
        } catch (_: Throwable) {
        }
    }

    private fun canDrawOverlays(): Boolean = try {
        Settings.canDrawOverlays(this)
    } catch (_: Throwable) {
        false
    }

    private fun requestScreenCapture() {
        // S22 Ultra(원UI 6+·안드로이드 14)에서 송출 중 화면이 꺼지지 않게 하려면 오버레이 권한이 필요하다.
        // 이 안내는 기기마다 한 번만 띄우고, 버튼이나 메뉴는 늘리지 않는다.
        if (!canDrawOverlays() && !HostPrefs.isOverlayHintShown(this)) {
            HostPrefs.setOverlayHintShown(this, true)
            showOverlayPermissionDialog()
            return
        }
        launchCapture()
    }

    private fun showOverlayPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.overlay_dialog_title)
            .setMessage(R.string.overlay_dialog_message)
            .setPositiveButton(R.string.overlay_dialog_positive) { _, _ -> openOverlaySettings() }
            .setNegativeButton(R.string.overlay_dialog_negative) { _, _ -> launchCapture() }
            .setOnCancelListener { launchCapture() }
            .show()
    }

    private fun openOverlaySettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlaySettingsLauncher.launch(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.toast_overlay_not_granted, Toast.LENGTH_LONG).show()
            launchCapture()
        }
    }

    private fun launchCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        try {
            captureLauncher.launch(manager.createScreenCaptureIntent())
        } catch (t: Throwable) {
            Toast.makeText(this, "화면 공유를 열지 못했어요: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStart() {
        super.onStart()
        hostScreen.attach()
    }

    override fun onStop() {
        hostScreen.detach()
        viewerScreen.onHidden()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        hostScreen.refresh()
        HostState.publish()
        if (viewerView.visibility == View.VISIBLE) viewerScreen.onVisible()
        if (hostView.visibility == View.VISIBLE) applyHostWindowBrightness()
    }
}
