package com.jjanggyu.a90remote.viewer

import android.content.Intent
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jjanggyu.a90remote.R
import java.util.UUID

/**
 * 내 폰(보기) 탭 화면: 저장한 기기 목록 + 추가/수정/삭제.
 */
class ViewerScreen(
    private val activity: AppCompatActivity,
    root: View
) {

    private val store = DeviceStore(activity)
    private val devices: MutableList<Device> = store.load()
    private val adapter = DeviceAdapter(
        items = devices,
        onClick = { device -> open(device) },
        onEdit = { device -> showEditDialog(device) },
        onDelete = { device -> confirmDelete(device) }
    )

    private val recycler: RecyclerView = root.findViewById(R.id.recyclerDevices)
    private val emptyView: TextView = root.findViewById(R.id.txtEmpty)
    private val btnAdd: Button = root.findViewById(R.id.btnAddDevice)

    init {
        recycler.layoutManager = LinearLayoutManager(activity)
        recycler.adapter = adapter
        btnAdd.setOnClickListener { showEditDialog(null) }
        renderList()
    }

    fun refresh() {
        val stored = store.load()
        devices.clear()
        devices.addAll(stored)
        renderList()
    }

    private fun renderList() {
        adapter.notifyListChanged()
        emptyView.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun open(device: Device) {
        val intent = Intent(activity, RemoteViewActivity::class.java).apply {
            putExtra(RemoteViewActivity.EXTRA_NAME, device.name)
            putExtra(RemoteViewActivity.EXTRA_HOST, device.host)
            putExtra(RemoteViewActivity.EXTRA_PORT, device.port)
            putExtra(RemoteViewActivity.EXTRA_PIN, device.pin)
        }
        activity.startActivity(intent)
    }

    private fun showEditDialog(device: Device?) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_device, null, false)
        val editName = view.findViewById<EditText>(R.id.editName)
        val editHost = view.findViewById<EditText>(R.id.editHost)
        val editPort = view.findViewById<EditText>(R.id.editPort)
        val editPin = view.findViewById<EditText>(R.id.editPin)

        editPin.inputType = InputType.TYPE_CLASS_NUMBER

        if (device == null) {
            editName.setText("")
            editHost.setText("")
            editPort.setText("8765")
            editPin.setText("")
        } else {
            editName.setText(device.name)
            editHost.setText(device.host)
            editPort.setText(device.port.toString())
            editPin.setText(device.pin)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (device == null) R.string.device_add_title else R.string.device_edit_title)
            .setView(view)
            .setPositiveButton(R.string.dialog_ok, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val (host, addressPort) = parseAddress(editHost.text.toString())
                if (host.isEmpty()) {
                    Toast.makeText(activity, R.string.toast_invalid_host, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val portValue = addressPort
                    ?: editPort.text.toString().trim().toIntOrNull()
                    ?: 8765
                if (portValue !in 1..65535) {
                    Toast.makeText(activity, R.string.toast_invalid_port, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val name = editName.text.toString().trim().ifEmpty { "기기 ${devices.size + 1}" }
                val pin = editPin.text.toString().trim()

                if (device == null) {
                    devices.add(
                        Device(
                            id = UUID.randomUUID().toString(),
                            name = name,
                            host = host,
                            port = portValue,
                            pin = pin
                        )
                    )
                } else {
                    device.name = name
                    device.host = host
                    device.port = portValue
                    device.pin = pin
                }
                store.save(devices)
                renderList()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /**
     * "ws://100.1.2.3:8765/" 처럼 붙여넣어도 IP와 포트를 알아서 나눈다.
     */
    private fun parseAddress(raw: String): Pair<String, Int?> {
        var text = raw.trim()
            .removePrefix("ws://")
            .removePrefix("wss://")
            .removePrefix("http://")
            .removePrefix("https://")
        text = text.substringBefore('/').trim().trimEnd('/')
        var port: Int? = null
        if (text.count { it == ':' } == 1) {
            val colon = text.lastIndexOf(':')
            val parsed = text.substring(colon + 1).toIntOrNull()
            if (parsed != null && parsed in 1..65535) {
                port = parsed
                text = text.substring(0, colon)
            }
        }
        return text to port
    }

    private fun confirmDelete(device: Device) {        AlertDialog.Builder(activity)
            .setTitle(device.name)
            .setMessage("이 기기를 목록에서 지울까요?")
            .setPositiveButton(R.string.dialog_delete) { _, _ ->
                devices.removeAll { it.id == device.id }
                store.save(devices)
                renderList()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }
}
