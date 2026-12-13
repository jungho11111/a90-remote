package com.jjanggyu.a90remote.viewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.jjanggyu.a90remote.R
import java.util.UUID

/**
 * 내 폰(보기) 탭 화면.
 *
 * - 목록 보기: 저장한 기기 + 온라인/오프라인 점(4초 간격 확인)
 * - 바둑판 보기: 20대를 2열 카드로 한눈에 + 3초마다 갱신되는 실시간 썸네일
 * - 일괄 등록/복사: "1번 100.64.0.1" 같은 줄을 여러 개 붙여넣어 한 번에 등록
 */
class ViewerScreen(
    private val activity: AppCompatActivity,
    root: View
) {

    private val store = DeviceStore(activity)
    private val devices: MutableList<Device> = store.load()
    private val thumbs = HashMap<String, Bitmap>()

    private val listAdapter = DeviceAdapter(
        items = devices,
        onClick = { device -> open(device) },
        onEdit = { device -> showEditDialog(device) },
        onDelete = { device -> confirmDelete(device) }
    )
    private val gridAdapter = DeviceGridAdapter(
        items = devices,
        thumbs = thumbs,
        onClick = { device -> open(device) }
    )

    private val recycler: RecyclerView = root.findViewById(R.id.recyclerDevices)
    private val gridRecycler: RecyclerView = root.findViewById(R.id.recyclerGrid)
    private val emptyView: TextView = root.findViewById(R.id.txtEmpty)
    private val btnAdd: Button = root.findViewById(R.id.btnAddDevice)
    private val btnViewMode: MaterialButton = root.findViewById(R.id.btnViewMode)
    private val btnBulk: MaterialButton = root.findViewById(R.id.btnBulk)

    private val ui = Handler(Looper.getMainLooper())

    private var gridMode = false
    private var polling = false
    private var probeCursor = 0
    private var thumbCursor = 0

    private val probeTicker = object : Runnable {
        override fun run() {
            if (!polling) return
            probeBatch(PROBE_PER_TICK)
            ui.postDelayed(this, PROBE_INTERVAL_MS)
        }
    }

    private val thumbTicker = object : Runnable {
        override fun run() {
            if (!polling) return
            if (gridMode) thumbBatch(THUMB_PER_TICK)
            ui.postDelayed(this, THUMB_INTERVAL_MS)
        }
    }

    init {
        recycler.layoutManager = LinearLayoutManager(activity)
        recycler.adapter = listAdapter
        gridRecycler.layoutManager = GridLayoutManager(activity, 2)
        gridRecycler.adapter = gridAdapter

        btnAdd.setOnClickListener { showEditDialog(null) }
        btnViewMode.setOnClickListener { setGridMode(!gridMode) }
        btnBulk.setOnClickListener { showBulkDialog() }
        renderList()
    }

    /** 탭이 보일 때: 목록 갱신 + 상태 확인 시작 */
    fun refresh() {
        val stored = store.load()
        devices.clear()
        devices.addAll(stored)
        pruneThumbs()
        renderList()
        onVisible()
        // 처음 보일 때는 한 번에 다 확인한다(4개 스레드·400ms라 20대도 2~3초).
        probeBatch(devices.size)
    }

    fun onVisible() {
        if (polling) return
        polling = true
        probeCursor = 0
        ui.removeCallbacks(probeTicker)
        ui.removeCallbacks(thumbTicker)
        ui.postDelayed(probeTicker, PROBE_INTERVAL_MS)
        ui.postDelayed(thumbTicker, 600L)
    }

    fun onHidden() {
        polling = false
        ui.removeCallbacks(probeTicker)
        ui.removeCallbacks(thumbTicker)
    }

    private fun setGridMode(enabled: Boolean) {
        gridMode = enabled
        recycler.visibility = if (enabled) View.GONE else View.VISIBLE
        gridRecycler.visibility = if (enabled) View.VISIBLE else View.GONE
        btnViewMode.text = activity.getString(
            if (enabled) R.string.viewer_btn_list else R.string.viewer_btn_grid
        )
        renderList()
        if (enabled) {
            probeBatch(devices.size)
            thumbBatch(THUMB_PER_TICK)
        }
    }

    private fun renderList() {
        listAdapter.notifyListChanged()
        gridAdapter.notifyListChanged()
        emptyView.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun notifyDevice(device: Device) {
        val index = devices.indexOf(device)
        if (index < 0) return
        listAdapter.notifyItemChanged(index)
        gridAdapter.notifyItemChanged(index)
    }

    // ------------------------------------------------------------ 온라인 확인

    private fun probeBatch(count: Int) {
        if (devices.isEmpty() || count <= 0) return
        val size = devices.size
        repeat(minOf(count, size)) {
            val device = devices[probeCursor % size]
            probeCursor = (probeCursor + 1) % size
            DeviceProbe.probe(device.host, device.port) { online ->
                ui.post {
                    if (device.online != online) {
                        device.online = online
                        notifyDevice(device)
                        if (!online) dropThumb(device)
                    } else {
                        notifyDevice(device)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 썸네일

    private fun thumbBatch(count: Int) {
        if (devices.isEmpty() || count <= 0) return
        if (DeviceProbe.pending >= MAX_PENDING) return
        val size = devices.size
        var launched = 0
        var attempts = 0
        while (launched < count && attempts < size) {
            val device = devices[thumbCursor % size]
            thumbCursor = (thumbCursor + 1) % size
            attempts++
            if (device.online != true) continue
            launched++
            DeviceProbe.fetchThumbnail(device.host, device.port, device.pin) { bitmap ->
                if (bitmap == null) return@fetchThumbnail
                ui.post {
                    val previous = thumbs.put(device.id, bitmap)
                    if (previous != null && previous !== bitmap && !previous.isRecycled) {
                        previous.recycle()
                    }
                    notifyDevice(device)
                }
            }
        }
    }

    private fun dropThumb(device: Device) {
        val previous = thumbs.remove(device.id) ?: return
        if (!previous.isRecycled) previous.recycle()
        notifyDevice(device)
    }

    private fun pruneThumbs() {
        val ids = devices.map { it.id }.toSet()
        val iterator = thumbs.keys.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (!ids.contains(id)) {
                val bitmap = thumbs[id]
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                iterator.remove()
            }
        }
    }

    // ------------------------------------------------------------ 열기 / 수정 / 삭제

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
            editPort.setText(HostPort.DEFAULT.toString())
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
                    ?: HostPort.DEFAULT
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
                    device.online = null
                    dropThumb(device)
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

    private fun confirmDelete(device: Device) {
        AlertDialog.Builder(activity)
            .setTitle(device.name)
            .setMessage(R.string.viewer_delete_message)
            .setPositiveButton(R.string.dialog_delete) { _, _ ->
                devices.removeAll { it.id == device.id }
                store.save(devices)
                dropThumb(device)
                renderList()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    // ------------------------------------------------------------ 일괄 등록 / 복사

    private fun showBulkDialog() {
        val view = activity.layoutInflater.inflate(R.layout.dialog_bulk, null, false)
        val edit = view.findViewById<EditText>(R.id.editBulk)
        edit.hint = activity.getString(R.string.bulk_placeholder)
        // 지금 목록을 그대로 채워 둔다 → 복사해서 다른 폰에 붙여넣거나, 뒤에 줄만 추가하면 된다.
        edit.setText(buildListText())
        edit.setSelection(edit.text.length)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.bulk_title)
            .setView(view)
            .setPositiveButton(R.string.bulk_register, null)
            .setNeutralButton(R.string.bulk_copy, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val added = importBulk(edit.text.toString())
                if (added > 0) {
                    store.save(devices)
                    renderList()
                    probeBatch(devices.size)
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.bulk_added, added),
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                } else {
                    Toast.makeText(activity, R.string.bulk_none_added, Toast.LENGTH_SHORT).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val text = buildListText()
                copyToClipboard(text)
                // 복사한 내용을 그대로 보여줘서 고쳐서 다시 등록하기 쉽게 한다.
                edit.setText(text)
                edit.setSelection(edit.text.length)
                Toast.makeText(activity, R.string.bulk_copied, Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    /** 지금 목록을 "이름 IP:포트 [PIN]" 줄들로 만든다(그대로 복사해 다른 폰에 붙여넣기). */
    private fun buildListText(): String {
        if (devices.isEmpty()) return ""
        val builder = StringBuilder()
        for (device in devices) {
            builder.append(device.name).append(' ').append(device.addressLabel)
            if (device.pin.isNotEmpty()) builder.append(' ').append(device.pin)
            builder.append('\n')
        }
        return builder.toString()
    }

    private fun copyToClipboard(text: String) {
        try {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("A90Remote", text))
        } catch (_: Throwable) {
        }
    }

    /**
     * 여러 줄을 한 번에 등록한다.
     *   "1번 100.64.0.1"       → 이름 1번, 포트 8765
     *   "100.64.0.1:9000"      → 이름 자동(기기 N), 포트 9000
     *   "폰A 100.64.0.5 1234"  → PIN 1234
     */
    private fun importBulk(text: String): Int {
        var added = 0
        var autoIndex = devices.size
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val tokens = line.split(SPLIT_REGEX).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) continue

            var addressIndex = -1
            var address: String? = null
            var portValue = HostPort.DEFAULT
            for ((index, token) in tokens.withIndex()) {
                val parsed = parseBulkAddress(token)
                if (parsed != null) {
                    addressIndex = index
                    address = parsed.first
                    portValue = parsed.second
                    break
                }
            }
            if (address == null) continue

            var name = tokens.take(addressIndex).joinToString(" ").trim()
            val after = tokens.drop(addressIndex + 1)
            var pinValue = ""
            if (after.isNotEmpty()) {
                val tail = after.last()
                if (tail.length == 4 && tail.all { it.isDigit() }) pinValue = tail
            }
            if (name.isEmpty()) {
                autoIndex++
                name = "기기 $autoIndex"
            }
            if (devices.any { it.host == address && it.port == portValue }) continue
            devices.add(
                Device(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    host = address,
                    port = portValue,
                    pin = pinValue
                )
            )
            added++
        }
        return added
    }

    /** IP(또는 도메인) 형태만 주소로 본다. "1번" 같은 이름과 헷갈리지 않게 점(.)을 요구한다. */
    private fun parseBulkAddress(token: String): Pair<String, Int>? {
        val cleaned = token.trim()
            .removePrefix("ws://")
            .removePrefix("wss://")
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.count { it == ':' } > 1) return null
        var host = cleaned
        var port: Int? = null
        if (cleaned.count { it == ':' } == 1) {
            val colon = cleaned.lastIndexOf(':')
            val candidate = cleaned.substring(colon + 1).toIntOrNull()
            if (candidate != null && candidate in 1..65535) {
                port = candidate
                host = cleaned.substring(0, colon)
            }
        }
        val looksLikeIp = IPV4_REGEX.matches(host)
        val looksLikeHost = HOST_REGEX.matches(host)
        if (!looksLikeIp && !looksLikeHost) return null
        return host to (port ?: HostPort.DEFAULT)
    }

    private object HostPort {
        const val DEFAULT = 8765
    }

    companion object {
        private const val PROBE_INTERVAL_MS = 2000L
        private const val PROBE_PER_TICK = 2
        private const val THUMB_INTERVAL_MS = 3000L
        private const val THUMB_PER_TICK = 3
        private const val MAX_PENDING = 8

        private val SPLIT_REGEX = Regex("[,;\\s]+")
        private val IPV4_REGEX = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
        private val HOST_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*\\.[A-Za-z0-9._-]+$")
    }
}
