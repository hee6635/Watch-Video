package com.watchvideo.app

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import java.io.IOException

/**
 * 이 폰 안에서 돌아가는 작은 서버.
 *  GET /    → 보기·조작 화면 (assets/viewer.html)
 *  /ws      → 화면 스트림 + 입력 (페어링 코드 또는 토큰으로 인증)
 */
class LocalServer(private val service: ShareService, port: Int) : NanoWSD(port) {

    private val viewerHtml: String by lazy {
        service.assets.open("viewer.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        return when (session.uri) {
            "/", "/index.html" -> NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", viewerHtml
            ).apply { addHeader("Cache-Control", "no-cache") }
            else -> NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "not found"
            )
        }
    }

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket = Conn(handshake)

    inner class Conn(handshake: NanoHTTPD.IHTTPSession) : NanoWSD.WebSocket(handshake) {
        private val sink = service.LocalSink(this)
        @Volatile private var closed = false

        override fun onOpen() {
            service.addLocal(sink)
        }

        override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            closed = true
            service.removeSink(sink)
        }

        override fun onMessage(message: NanoWSD.WebSocketFrame) {
            val text = message.textPayload ?: return
            service.onLocalMessage(sink, text)
        }

        override fun onPong(pong: NanoWSD.WebSocketFrame) {}

        override fun onException(exception: IOException) {
            closed = true
            service.removeSink(sink)
        }

        fun safeSend(s: String) {
            if (closed) throw IOException("closed")
            send(s)
        }

        fun safeSend(b: ByteArray) {
            if (closed) throw IOException("closed")
            send(b)
        }

        fun safeClose() {
            if (closed) return
            closed = true
            runCatching { close(NanoWSD.WebSocketFrame.CloseCode.NormalClosure, "bye", false) }
            service.removeSink(sink)
        }
    }
}
