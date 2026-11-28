package com.watchvideo.app.relay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * 공유기 자동 포트포워딩 (UPnP IGD).
 * 대부분의 가정용 공유기(ipTIME 등)는 이 기능을 지원해서, 관리자 페이지에 들어가지 않아도
 * 앱이 직접 "이 포트를 이 폰으로 넘겨줘"라고 요청할 수 있습니다.
 */
object Upnp {

    data class Gateway(val controlUrl: String, val serviceType: String, val localIp: String)

    sealed class Result {
        /** 포트 열림. externalIp 가 공인 주소면 밖에서 바로 접속 가능 */
        data class Ok(val externalIp: String?, val localIp: String, val publicReachable: Boolean) : Result()
        data class Failed(val reason: String) : Result()
    }

    private val SEARCH_TARGETS = listOf(
        "urn:schemas-upnp-org:device:InternetGatewayDevice:2",
        "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
    )

    /** SSDP 로 공유기 찾기 → 설명 문서 위치(LOCATION) 목록 */
    fun discover(timeoutMs: Int = 2500): List<String> {
        val found = LinkedHashSet<String>()
        DatagramSocket(null).use { sock ->
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(0))
            sock.soTimeout = 300
            val group = InetAddress.getByName("239.255.255.250")
            repeat(2) {
                for (st in SEARCH_TARGETS) {
                    val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n"
                    val b = msg.toByteArray()
                    runCatching { sock.send(DatagramPacket(b, b.size, group, 1900)) }
                }
            }
            val end = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < end) {
                val p = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(p)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val text = String(p.data, 0, p.length)
                text.lineSequence()
                    .firstOrNull { it.startsWith("location:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                    ?.let { found.add(it) }
            }
        }
        return found.toList()
    }

    private fun http(url: String, body: String? = null, action: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 5000
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            if (action != null) c.setRequestProperty("SOAPAction", "\"$action\"")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw UpnpError(code, tag(text, "errorDescription") ?: "HTTP $code")
        return text
    }

    class UpnpError(val code: Int, msg: String) : Exception(msg)

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:[\\w-]+:)?$name\\b[^>]*>([^<]*)</(?:[\\w-]+:)?$name>", RegexOption.IGNORE_CASE)
            .find(xml)?.groupValues?.get(1)?.trim()

    /** 설명 문서에서 WANIPConnection/WANPPPConnection 서비스의 controlURL 찾기 */
    fun gatewayFrom(location: String): Gateway? {
        val xml = http(location)
        val base = tag(xml, "URLBase")?.takeIf { it.isNotEmpty() } ?: location
        val services = Regex("<service>(.*?)</service>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(xml).map { it.groupValues[1] }
        for (s in services) {
            val type = tag(s, "serviceType") ?: continue
            if (!type.contains("WANIPConnection") && !type.contains("WANPPPConnection")) continue
            val control = tag(s, "controlURL") ?: continue
            val controlUrl = URL(URL(base), control).toString()
            val u = URL(controlUrl)
            val localIp = DatagramSocket().use { d ->
                d.connect(InetSocketAddress(u.host, if (u.port > 0) u.port else 80))
                d.localAddress.hostAddress
            }
            return Gateway(controlUrl, type, localIp ?: return null)
        }
        return null
    }

    private fun soap(gw: Gateway, action: String, args: Map<String, String>): String {
        val params = args.entries.joinToString("") { "<${it.key}>${it.value}</${it.key}>" }
        val body = """<?xml version="1.0"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body><u:$action xmlns:u="${gw.serviceType}">$params</u:$action></s:Body></s:Envelope>"""
        return http(gw.controlUrl, body, "${gw.serviceType}#$action")
    }

    fun externalIp(gw: Gateway): String? =
        runCatching { tag(soap(gw, "GetExternalIPAddress", emptyMap()), "NewExternalIPAddress") }.getOrNull()
            ?.takeIf { it.isNotEmpty() }

    fun addMapping(gw: Gateway, port: Int, desc: String) {
        fun add(lease: Int) = soap(gw, "AddPortMapping", linkedMapOf(
            "NewRemoteHost" to "",
            "NewExternalPort" to port.toString(),
            "NewProtocol" to "TCP",
            "NewInternalPort" to port.toString(),
            "NewInternalClient" to gw.localIp,
            "NewEnabled" to "1",
            "NewPortMappingDescription" to desc,
            "NewLeaseDuration" to lease.toString(),
        ))
        try {
            add(0)          // 영구
        } catch (e: UpnpError) {
            if (e.code == 500) add(7200) else throw e   // 영구를 거부하는 공유기 → 2시간 (주기적으로 갱신)
        }
    }

    fun removeMapping(gw: Gateway, port: Int) {
        runCatching {
            soap(gw, "DeletePortMapping", linkedMapOf(
                "NewRemoteHost" to "", "NewExternalPort" to port.toString(), "NewProtocol" to "TCP"))
        }
    }

    /** 공인 IP 인지 (사설망·통신사 공유 주소면 false) */
    fun isPublic(ip: String?): Boolean {
        if (ip == null) return false
        val a = runCatching { InetAddress.getByName(ip) }.getOrNull() as? Inet4Address ?: return false
        val b = a.address.map { it.toInt() and 0xff }
        return !(a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress ||
            (b[0] == 100 && b[1] in 64..127) || b[0] == 0)
    }

    /** 찾기 → 포트 열기 → 바깥 주소 확인까지 한 번에 */
    fun openPort(port: Int, desc: String, locations: List<String> = discover()): Result {
        if (locations.isEmpty()) {
            return Result.Failed("공유기에서 자동 설정(UPnP)을 찾지 못했어요. 공유기 설정에서 UPnP 를 켜거나, 포트포워딩을 직접 해주세요.")
        }
        var last: String? = null
        for (loc in locations) {
            val gw = runCatching { gatewayFrom(loc) }.getOrNull() ?: continue
            try {
                addMapping(gw, port, desc)
            } catch (e: Exception) {
                last = e.message
                continue
            }
            val ext = externalIp(gw)
            return Result.Ok(ext, gw.localIp, isPublic(ext))
        }
        return Result.Failed("공유기가 자동 포트 열기를 거부했어요" + (last?.let { " ($it)" } ?: "") +
            ". 공유기 설정에서 UPnP 를 켜거나, 포트포워딩을 직접 해주세요.")
    }
}
