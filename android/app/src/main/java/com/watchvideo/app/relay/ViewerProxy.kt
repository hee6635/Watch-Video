package com.watchvideo.app.relay

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import okhttp3.Response as OkResponse
import okhttp3.WebSocket as OkWebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException

const val PROXY_PORT = 18765

/** 앱에 들어있는 화면 파일 읽기 (Android: assets, 테스트: 폴더) */
fun interface AssetSource {
    fun read(path: String): ByteArray?
}

/**
 * 이 폰 안에서만(127.0.0.1) 열리는 작은 서버.
 * 원격 화면(WebView)은 여기에 평범하게 접속하고, 이 서버가 암호화된 중계 연결로 이어줍니다.
 *
 *   /r/pc/<기기id>/          → PC 조작 화면 (assets/pc/)
 *   /r/phone/<기기id>/       → 폰 조작 화면 (assets/viewer.html)
 *   /r/<kind>/<기기id>/ws    → 중계 서버를 거쳐 그 기기와 연결
 */
class ViewerProxy(
    private val assets: AssetSource,
    private val relay: () -> RelayConfig?,
) : NanoWSD("127.0.0.1", PROXY_PORT) {

    data class Route(val kind: String, val hostId: String, val rest: String)

    private fun route(uri: String): Route? {
        val parts = uri.removePrefix("/").split('/', limit = 4)
        if (parts.size < 3 || parts[0] != "r" || parts[1] !in setOf("pc", "phone") || parts[2].isEmpty()) return null
        return Route(parts[1], parts[2], parts.getOrElse(3) { "" })
    }

    private fun mime(path: String) = when (path.substringAfterLast('.', "")) {
        "html" -> "text/html; charset=utf-8"
        "js" -> "application/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "svg" -> "image/svg+xml"
        "webmanifest", "json" -> "application/json"
        else -> "application/octet-stream"
    }

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val r = route(session.uri) ?: return notFound()
        val path = when {
            r.kind == "phone" && (r.rest.isEmpty() || r.rest == "index.html") -> "viewer.html"
            r.kind == "pc" && (r.rest.isEmpty() || r.rest == "index.html") -> "pc/index.html"
            r.kind == "pc" && r.rest.startsWith("static/") && !r.rest.contains("..") -> "pc/" + r.rest.removePrefix("static/")
            else -> return notFound()
        }
        val data = assets.read(path) ?: return notFound()
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, mime(path), ByteArrayInputStream(data), data.size.toLong()
        ).apply { addHeader("Cache-Control", "no-cache") }
    }

    private fun notFound() = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "not found"
    )

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket =
        Bridge(handshake, route(handshake.uri))

    /** 브라우저 연결 ↔ 중계 서버 연결 */
    inner class Bridge(handshake: NanoHTTPD.IHTTPSession, private val r: Route?) : NanoWSD.WebSocket(handshake) {
        @Volatile private var upstream: OkWebSocket? = null
        @Volatile private var ready = false
        @Volatile private var closed = false
        private val queue = ArrayList<String>()

        override fun onOpen() {
            val cfg = relay()
            if (r == null || cfg == null) {
                fail("중계 서버가 등록되어 있지 않아요.")
                return
            }
            upstream = RelayClient.open(cfg, object : WebSocketListener() {
                override fun onOpen(webSocket: OkWebSocket, response: OkResponse) {
                    webSocket.send(JSONObject().put("t", "connect").put("token", cfg.token).put("host", r.hostId).toString())
                }

                override fun onMessage(webSocket: OkWebSocket, text: String) {
                    if (!ready) {
                        val m = runCatching { JSONObject(text) }.getOrNull()
                        when (m?.optString("t")) {
                            "connected" -> {
                                synchronized(queue) {
                                    ready = true
                                    queue.forEach { webSocket.send(it) }
                                    queue.clear()
                                }
                            }
                            "error" -> fail(m.optString("message"))
                        }
                        return
                    }
                    try { send(text) } catch (e: IOException) { shutdown() }
                }

                override fun onMessage(webSocket: OkWebSocket, bytes: ByteString) {
                    try { send(bytes.toByteArray()) } catch (e: IOException) { shutdown() }
                }

                override fun onClosed(webSocket: OkWebSocket, code: Int, reason: String) = shutdown()
                override fun onFailure(webSocket: OkWebSocket, t: Throwable, response: OkResponse?) =
                    fail("중계 서버에 연결할 수 없어요. (${t.message})")
            })
        }

        /** 화면에 오류를 보여주고 끊음 (화면 코드는 auth_fail 이 아닌 error 를 상태로 표시) */
        private fun fail(msg: String) {
            if (closed) return
            runCatching { send(JSONObject().put("type", "error").put("message", msg).toString()) }
            shutdown()
        }

        private fun shutdown() {
            if (closed) return
            closed = true
            upstream?.close(1000, null)
            runCatching { close(NanoWSD.WebSocketFrame.CloseCode.NormalClosure, "bye", false) }
        }

        override fun onMessage(message: NanoWSD.WebSocketFrame) {
            val up = upstream ?: return
            if (message.opCode == NanoWSD.WebSocketFrame.OpCode.Binary) {
                up.send(ByteString.of(*message.binaryPayload))
                return
            }
            val text = message.textPayload
            synchronized(queue) {
                if (!ready) { queue.add(text); return }
            }
            up.send(text)
        }

        override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = shutdown()
        override fun onException(exception: IOException) = shutdown()
        override fun onPong(pong: NanoWSD.WebSocketFrame) {}
    }
}
