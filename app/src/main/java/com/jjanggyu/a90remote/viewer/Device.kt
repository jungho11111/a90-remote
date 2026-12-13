package com.jjanggyu.a90remote.viewer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Device(
    val id: String,
    var name: String,
    var host: String,
    var port: Int,
    var pin: String
) {
    /**
     * 접속 확인 결과(저장하지 않는 임시 값).
     * null = 아직 확인 전, true = 온라인, false = 오프라인
     */
    @Volatile
    var online: Boolean? = null

    val addressLabel: String
        get() = "$host:$port"
}

/**
 * 보는 폰에 저장해 둔 기기 목록(SharedPreferences + JSON).
 */
class DeviceStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("a90_remote_devices", Context.MODE_PRIVATE)

    fun load(): MutableList<Device> {
        val raw = prefs.getString(KEY_DEVICES, null) ?: return ArrayList()
        val result = ArrayList<Device>()
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val host = item.optString("host", "")
                if (host.isEmpty()) continue
                val port = item.optInt("port", 8765)
                result.add(
                    Device(
                        id = item.optString("id", UUID.randomUUID().toString()),
                        name = item.optString("name", "기기"),
                        host = host,
                        port = if (port in 1..65535) port else 8765,
                        pin = item.optString("pin", "")
                    )
                )
            }
        } catch (_: Throwable) {
        }
        return result
    }

    fun save(devices: List<Device>) {
        val array = JSONArray()
        for (device in devices) {
            val item = JSONObject()
            item.put("id", device.id)
            item.put("name", device.name)
            item.put("host", device.host)
            item.put("port", device.port)
            item.put("pin", device.pin)
            array.put(item)
        }
        prefs.edit().putString(KEY_DEVICES, array.toString()).apply()
    }

    companion object {
        private const val KEY_DEVICES = "devices"
    }
}
