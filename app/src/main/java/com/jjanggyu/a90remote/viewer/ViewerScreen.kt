package com.jjanggyu.a90remote.viewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
 * - 바둑판 보기: 20대를 4열 카드로 한눈에 + 3초마다 갱신되는 실시간 썸네일
 * - 일괄 등록/복사: "1번 100.64.0.1" 같은 줄을 여러 개 붙여넣어 한 번에 등록
 */
class ViewerScreen(
    private val activity: AppCompatActivity,
    root: View
) {

    private val store = DeviceStore(activity)
    private val devices: MutableList<Device> = store.load()
    private val thumbs = HashMap<String, Bitmap>()

    /** 썸네일이 멈췄거나 꺼진 기기 id (바둑판에서 빨간 테두리) */
    private val stuckIds = HashSet<String>()

    /** 기기별 마지막 썸네일 지문(픽셀 표본 해시)과 그 지문이 마지막으로 바뀐 시각 */
    private val thumbSignatures = HashMap<String, Long>()
    private val thumbChangedAt = HashMap<String, Long>()

    private val listAdapter = DeviceAdapter(
        items = devices,
        onClick = { device -> open(device) },
        onEdit = { device -> showEditDialog(device) },
        onDelete = { device -> confirmDelete(device) }
    )
    private val gridAdapter = DeviceGridAdapter(
        items = devices,
        thumbs = thumbs,
        stuckIds = stuckIds,
        onClick = { device -> open(device) }
    )

    private val recycler: RecyclerView = root.findViewById(R.id.recyclerDevices)
    private val gridRecycler: RecyclerView = root.findViewById(R.id.recyclerGrid)
    private val emptyView: TextView = root.findViewById(R.id.txtEmpty)
    private val btnAdd: Button = root.findViewById(R.id.btnAddDevice)
    private val btnViewMode: MaterialButton = root.findViewById(R.id.btnViewMode)
    private val btnBulk: MaterialButton = root.findViewById(R.id.btnBulk)

    private val ui = Handler(Looper.getMainLooper())
    private val probeFailCounts = HashMap<String, Int>()

    private var gridMode = false
    private var polling = false
    private var thumbCursor = 0

    private val probeTicker = object : Runnable {
        override fun run() {
            if (!polling) return
            probeAll()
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

    /** 꺼짐·멈춤 경보를 1초마다 다시 계산한다(15초 정지 판정을 놓치지 않게). */
    private val alertTicker = object : Runnable {
        override fun run() {
            if (!polling) return
            refreshAlerts()
            ui.postDelayed(this, ALERT_INTERVAL_MS)
        }
    }

    init {
        recycler.layoutManager = LinearLayoutManager(activity)
        recycler.adapter = listAdapter
        // 3.5: 기본 4열 고정(토글 없음) — 20대를 5줄로 한눈에 본다.
        gridRecycler.layoutManager = GridLayoutManager(activity, GRID_COLUMNS)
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
        probeAll()
    }

    fun onVisible() {
        if (polling) return
        polling = true
        ui.removeCallbacks(probeTicker)
        ui.removeCallbacks(thumbTicker)
        ui.removeCallbacks(alertTicker)
        ui.postDelayed(probeTicker, PROBE_INTERVAL_MS)
        ui.postDelayed(thumbTicker, 600L)
        ui.postDelayed(alertTicker, 1000L)
    }

    fun onHidden() {
        polling = false
        ui.removeCallbacks(probeTicker)
        ui.removeCallbacks(thumbTicker)
        ui.removeCallbacks(alertTicker)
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
            probeAll()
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

    /** 저장한 기기 전부를 2초 타임아웃 TCP 접속으로 확인하고 연속 2회 실패 시에만 오프라인 처리한다. */
    private fun probeAll() {
        if (devices.isEmpty()) return
        for (device in devices) {
            DeviceProbe.probe(device.host, device.port, 2000) { online ->
                ui.post {
                    if (online) {
                        probeFailCounts[device.id] = 0
                        if (device.online != true) {
                            val wasOffline = device.online == false
                            device.online = true
                            if (wasOffline) {
                                thumbSignatures.remove(device.id)
                                thumbChangedAt.remove(device.id)
                            }
                            notifyDevice(device)
                            refreshAlerts()
                        }
                    } else {
                        val fails = (probeFailCounts[device.id] ?: 0) + 1
                        probeFailCounts[device.id] = fails
                        if (fails >= 2 && device.online != false) {
                            device.online = false
                            dropThumb(device)
                            notifyDevice(device)
                            refreshAlerts()
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 썸네일

    private fun thumbBatch(count: Int) {
        if (devices.isEmpty() || count <= 0) return
        if (DeviceProbe.thumbnailPending >= MAX_PENDING) return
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
                val signature = signatureOf(bitmap)
                ui.post {
                    val previous = thumbs.put(device.id, bitmap)
                    if (previous != null && previous !== bitmap && !previous.isRecycled) {
                        previous.recycle()
                    }
                    val now = SystemClock.elapsedRealtime()
                    val before = thumbSignatures.put(device.id, signature)
                    if (before == null || before != signature || (thumbChangedAt[device.id] ?: 0L) == 0L) {
                        thumbChangedAt[device.id] = now
                    }
                    if (device.online != true) device.online = true
                    notifyDevice(device)
                    refreshAlerts()
                }
            }
        }
    }

    private fun dropThumb(device: Device) {
        thumbSignatures.remove(device.id)
        thumbChangedAt.remove(device.id)
        val previous = thumbs.remove(device.id)
        if (previous != null && !previous.isRecycled) previous.recycle()
        notifyDevice(device)
    }

    // ------------------------------------------------------------ 멈춤/끊김 경보

    /**
     * 카드 상태를 다시 계산한다.
     *   - 오프라인            → 바로 빨간 테두리("끊김")
     *   - 썸네일이 15초째 그대로 → 빨간 테두리("멈춤")  (게임이 죽거나 화면이 얼었을 때)
     */
    private fun refreshAlerts() {
        if (devices.isEmpty()) {
            if (stuckIds.isNotEmpty()) {
                stuckIds.clear()
                gridAdapter.notifyDataSetChanged()
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        var changed = false
        for (device in devices) {
            // 오직 실제 오프라인(연결 끊김)일 때만 빨간 경고 표시.
            // 온라인 상태에서 화면이 가만히 있는 것(홈 화면·대기 등)은 멈춤 경고를 띄우지 않는다.
            val stale = (device.online == false)
            val had = stuckIds.contains(device.id)
            if (stale != had) {
                if (stale) stuckIds.add(device.id) else stuckIds.remove(device.id)
                changed = true
            }
        }
        if (changed) gridAdapter.notifyDataSetChanged()
    }

    /**
     * 썸네일 지문: 화면을 16x16으로 솎아 낸 픽셀 값의 해시.
     * (같은 화면이면 같은 값 → 값이 그대로면 화면이 멈춘 것으로 본다)
     *
     * 위쪽 8%는 상태바(시계)라서 뺀다. 시간이 바뀔 때마다 "화면이 바뀌었다"고
     * 잘못 판정하면 멈춘 기기를 놓치기 때문이다.
     */
    private fun signatureOf(bitmap: Bitmap): Long {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return 0L
        var hash = 1125899906842597L
        val stepX = (width / 16).coerceAtLeast(1)
        val startY = (height * 0.08f).toInt()
        val endY = (height * 0.96f).toInt().coerceAtLeast(startY + 1)
        val stepY = ((endY - startY) / 16).coerceAtLeast(1)
        var y = startY
        while (y < endY) {
            var x = 0
            while (x < width) {
                hash = hash * 31 + bitmap.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return hash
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
        thumbSignatures.keys.retainAll(ids)
        thumbChangedAt.keys.retainAll(ids)
        stuckIds.retainAll(ids)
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
                    probeAll()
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
        /** 바둑판 한 줄에 보여 줄 기기 수(4열 고정) */
        const val GRID_COLUMNS = 4

        private const val PROBE_INTERVAL_MS = 4000L
        private const val THUMB_INTERVAL_MS = 3000L
        private const val THUMB_PER_TICK = 3
        private const val MAX_PENDING = 4
        private const val ALERT_INTERVAL_MS = 1000L

        /** 썸네일이 이만큼 그대로면 "멈춤"으로 본다 */
        private const val FROZEN_MS = 15_000L

        private val SPLIT_REGEX = Regex("[,;\\s]+")
        private val IPV4_REGEX = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
        private val HOST_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*\\.[A-Za-z0-9._-]+$")
    }
}
