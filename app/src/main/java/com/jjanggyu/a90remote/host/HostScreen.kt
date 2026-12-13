package com.jjanggyu.a90remote.host

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.jjanggyu.a90remote.R

/**
 * 공기계(송출) 탭 화면.
 */
class HostScreen(
    private val activity: AppCompatActivity,
    private val root: View,
    private val onRequestCapture: () -> Unit
) {

    private val txtTailscale: TextView = root.findViewById(R.id.txtTailscale)
    private val txtWifi: TextView = root.findViewById(R.id.txtWifi)
    private val txtPort: TextView = root.findViewById(R.id.txtPort)
    private val txtOtherIps: TextView = root.findViewById(R.id.txtOtherIps)
    private val txtAccessibility: TextView = root.findViewById(R.id.txtAccessibility)
    private val txtShareState: TextView = root.findViewById(R.id.txtShareState)
    private val btnRefreshIp: Button = root.findViewById(R.id.btnRefreshIp)
    private val btnCopyIp: Button = root.findViewById(R.id.btnCopyIp)
    private val btnAccessibility: Button = root.findViewById(R.id.btnAccessibility)
    private val btnShare: Button = root.findViewById(R.id.btnShare)
    private val switchPin: SwitchCompat = root.findViewById(R.id.switchPin)
    private val editPin: EditText = root.findViewById(R.id.editPin)

    private val stateListener: () -> Unit = { render() }
    private var addresses: NetUtils.Result? = null
    private var pinSyncing = false
    private var attached = false

    init {
        btnRefreshIp.setOnClickListener { refreshAddresses() }
        btnCopyIp.setOnClickListener { copyAddress() }
        btnAccessibility.setOnClickListener { RemoteAccessibilityService.openSettings(activity) }
        btnShare.setOnClickListener {
            if (HostState.streaming) {
                ScreenShareService.stop(activity)
            } else {
                onRequestCapture()
            }
        }

        switchPin.setOnCheckedChangeListener { _, checked ->
            if (pinSyncing) return@setOnCheckedChangeListener
            HostPrefs.setPinEnabled(activity, checked)
            if (checked && HostPrefs.rawPin(activity).length != 4) {
                HostPrefs.setPin(activity, "0000")
            }
            syncPinUi()
        }

        editPin.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            }

            override fun afterTextChanged(s: Editable?) {
                if (pinSyncing) return
                val value = s?.toString() ?: return
                HostPrefs.setPin(activity, value)
            }
        })

        syncPinUi()
        render()
    }

    fun attach() {
        if (!attached) {
            HostState.addListener(stateListener)
            attached = true
        }
        refreshAccessibility()
        render()
    }

    fun detach() {
        if (attached) {
            HostState.removeListener(stateListener)
            attached = false
        }
    }

    fun refresh() {
        render()
        refreshAddresses()
    }

    private fun syncPinUi() {
        pinSyncing = true
        val enabled = HostPrefs.isPinEnabled(activity)
        switchPin.isChecked = enabled
        val stored = HostPrefs.rawPin(activity)
        editPin.setText(
            when {
                stored.length == 4 -> stored
                enabled -> "0000"
                else -> ""
            }
        )
        editPin.isEnabled = enabled
        pinSyncing = false
    }

    private fun refreshAddresses() {
        txtTailscale.text = "Tailscale IP: 확인 중…"
        txtWifi.text = "Wi-Fi IP: 확인 중…"
        Thread {
            val result = NetUtils.collect()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                addresses = result
                txtTailscale.text = "Tailscale IP: " + (result.tailscale ?: "없음 (Tailscale 켜기)")
                txtWifi.text = "Wi-Fi IP: " + (result.wifi ?: "없음")
                val others = result.all.filter { it.ip != result.tailscale && it.ip != result.wifi }
                txtOtherIps.text = if (others.isEmpty()) {
                    ""
                } else {
                    "그 외: " + others.joinToString(", ") { "${it.name} ${it.ip}" }
                }
                txtPort.text = "포트: ${HostPrefs.port(activity)}"
            }
        }.start()
    }

    private fun copyAddress() {
        val primary = addresses?.primary
        if (primary.isNullOrEmpty()) {
            Toast.makeText(activity, "주소를 아직 못 찾았어요", Toast.LENGTH_SHORT).show()
            return
        }
        val port = HostPrefs.port(activity)
        val text = "$primary:$port"
        try {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("A90Remote", text))
            Toast.makeText(activity, "$text 복사됨", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    private fun refreshAccessibility() {
        val enabled = RemoteAccessibilityService.isEnabled(activity)
        txtAccessibility.text = if (enabled) "켜짐" else "꺼짐"
        txtAccessibility.setTextColor(if (enabled) 0xFF1B8A3A.toInt() else 0xFFC0392B.toInt())
    }

    private fun render() {
        val running = HostState.streaming
        btnShare.text = activity.getString(
            if (running) R.string.host_btn_share_stop else R.string.host_btn_share_start
        )

        txtShareState.text = if (running) {
            val parts = ArrayList<String>()
            parts.add("송출 중")
            parts.add("연결 ${HostState.clients}대")
            if (HostState.captureWidth > 0 && HostState.captureHeight > 0) {
                parts.add("${HostState.captureWidth}x${HostState.captureHeight}")
            }
            if (HostState.fps > 0) {
                parts.add("${HostState.fps}fps")
            }
            parts.joinToString(" · ")
        } else {
            activity.getString(R.string.host_state_idle)
        }

        val error = HostState.error
        if (!error.isNullOrEmpty()) {
            txtShareState.append("\n⚠ $error")
        }

        txtPort.text = "포트: ${HostPrefs.port(activity)}"
        refreshAccessibility()
    }
}
