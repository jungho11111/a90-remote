package com.jjanggyu.a90remote.host

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Tailscale(100.64.0.0/10, tun0) 주소와 같은 와이파이 대역 주소를 찾는다.
 */
object NetUtils {

    data class Address(val name: String, val ip: String)

    data class Result(
        val tailscale: String?,
        val wifi: String?,
        val all: List<Address>
    ) {
        /** 화면에 보여줄 대표 주소 (Tailscale 우선) */
        val primary: String?
            get() = tailscale ?: wifi ?: all.firstOrNull()?.ip
    }

    fun collect(): Result {
        val all = ArrayList<Address>()
        var tailscale: String? = null
        var wifi: String? = null

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                val up = try {
                    nif.isUp
                } catch (_: Throwable) {
                    false
                }
                if (!up || nif.isLoopback) continue
                val interfaceName = nif.name ?: continue
                for (address in nif.inetAddresses) {
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress) continue
                    val ip = address.hostAddress ?: continue
                    all.add(Address(interfaceName, ip))
                    if (isTailscaleAddress(ip)) {
                        if (tailscale == null) tailscale = ip
                    } else if (isWifiInterface(interfaceName)) {
                        if (wifi == null) wifi = ip
                    }
                }
            }
        } catch (_: Throwable) {
        }

        if (wifi == null) {
            wifi = all.firstOrNull { isWifiInterface(it.name) }?.ip
                ?: all.firstOrNull { !isTailscaleAddress(it.ip) && !it.ip.startsWith("169.254.") }?.ip
        }

        return Result(tailscale = tailscale, wifi = wifi, all = all)
    }

    fun isTailscaleAddress(ip: String): Boolean {
        if (!ip.startsWith("100.")) return false
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val second = parts[1].toIntOrNull() ?: return false
        return second in 64..127
    }

    private fun isWifiInterface(name: String): Boolean {
        return name.startsWith("wlan") || name.startsWith("ap") ||
            name.startsWith("swlan") || name.startsWith("wifi")
    }
}
