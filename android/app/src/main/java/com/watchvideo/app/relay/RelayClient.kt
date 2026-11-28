package com.watchvideo.app.relay

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** 등록된 중계 서버 정보 */
data class RelayConfig(val url: String, val token: String, val fp: String) {
    fun toJson(): JSONObject = JSONObject().put("url", url).put("token", token).put("fp", fp)

    companion object {
        fun fromJson(s: String?): RelayConfig? = runCatching {
            val o = JSONObject(s!!)
            RelayConfig(o.getString("url"), o.getString("token"), o.getString("fp"))
        }.getOrNull()
    }
}

data class RelayHost(val id: String, val name: String, val kind: String)

object RelayClient {

    /** "myhome.iptime.org" → "wss://myhome.iptime.org:8770" */
    fun normalize(input: String): String {
        var h = input.trim().removePrefix("wss://").removePrefix("https://")
            .removePrefix("ws://").removePrefix("http://").trimEnd('/')
        h = h.substringBefore('/')
        if (!h.substringAfterLast(']').contains(':')) h = "$h:$RELAY_PORT"
        return "wss://$h"
    }

    private fun once(
        client: okhttp3.OkHttpClient, url: String, first: JSONObject,
        onReply: (JSONObject?, String?) -> Unit,
    ) {
        client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            var done = false
            fun finish(m: JSONObject?, err: String?) {
                if (done) return
                done = true
                onReply(m, err)
            }
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(first.toString()) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                finish(runCatching { JSONObject(text) }.getOrNull(), null)
                webSocket.close(1000, null)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                finish(null, "중계 서버에 연결할 수 없어요. 주소와 포트포워딩을 확인해주세요.\n(${t.message})")
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish(null, "연결이 끊겼어요.")
        })
    }

    /** 중계 서버에 이 기기 등록. 처음 본 인증서 지문을 기억함. */
    fun pair(address: String, code: String, name: String, done: (RelayConfig?, String?) -> Unit) {
        val url = normalize(address)
        val trust = Tls.PinTrust(null)
        val first = JSONObject().put("t", "relay_pair").put("code", code).put("name", name)
        once(Tls.client(trust), url, first) { m, err ->
            when {
                m == null -> done(null, err)
                m.optString("t") == "relay_paired" && trust.seen != null ->
                    done(RelayConfig(url, m.getString("token"), trust.seen!!), null)
                else -> done(null, m.optString("message", "등록 실패"))
            }
        }
    }

    /** 지금 중계 서버에 연결되어 있는 기기 목록 */
    fun list(cfg: RelayConfig, done: (List<RelayHost>?, String?) -> Unit) {
        val first = JSONObject().put("t", "list").put("token", cfg.token)
        once(Tls.pinnedClient(cfg.fp), cfg.url, first) { m, err ->
            if (m == null) { done(null, err); return@once }
            if (m.optString("t") != "hosts") { done(null, m.optString("message", "목록을 가져오지 못했어요")); return@once }
            val arr = m.getJSONArray("hosts")
            done((0 until arr.length()).map {
                val h = arr.getJSONObject(it)
                RelayHost(h.getString("id"), h.getString("name"), h.getString("kind"))
            }, null)
        }
    }

    fun open(cfg: RelayConfig, listener: WebSocketListener): WebSocket =
        Tls.pinnedClient(cfg.fp).newWebSocket(Request.Builder().url(cfg.url).build(), listener)
}

/** 중계로 이어진 하나의 연결 (보는 쪽 ↔ 화면 기기) */
class DataChannel internal constructor() {
    internal var ws: WebSocket? = null
    @Volatile var onText: ((String) -> Unit)? = null
    @Volatile var onBytes: ((ByteString) -> Unit)? = null
    @Volatile var onClose: (() -> Unit)? = null

    fun sendText(s: String): Boolean = ws?.send(s) ?: false
    fun sendBytes(b: ByteArray): Boolean = ws?.send(ByteString.of(*b)) ?: false
    fun sendBytes(b: ByteString): Boolean = ws?.send(b) ?: false
    fun close() { ws?.close(1000, null) }
}

/**
 * 화면을 내주는 기기(공유 중인 폰)가 중계 서버에 계속 붙어 있게 함.
 * 보는 기기가 접속하면 onSession 으로 새 DataChannel 을 넘겨줌.
 */
class HostLink(
    private val cfg: RelayConfig,
    private val hostId: String,
    private val name: String,
    private val kind: String,
    private val onSession: (DataChannel) -> Unit,
    private val onState: (connected: Boolean, error: String?) -> Unit,
) {
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "host-link").apply { isDaemon = true } }
    @Volatile private var stopped = false
    @Volatile private var control: WebSocket? = null
    private var backoff = 1000L
    private var retry: ScheduledFuture<*>? = null

    fun start() { exec.execute { connect() } }

    fun stop() {
        stopped = true
        retry?.cancel(false)
        control?.close(1000, null)
        exec.shutdownNow()
    }

    private fun connect() {
        if (stopped) return
        val ws = RelayClient.open(cfg, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("t", "host").put("token", cfg.token)
                    .put("id", hostId).put("name", name).put("kind", kind).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (m.optString("t")) {
                    "registered" -> { backoff = 1000L; onState(true, null) }
                    "incoming" -> accept(m.optString("sid"))
                    "error" -> {
                        onState(false, m.optString("message"))
                        if (m.optString("code") == "unauthorized") stopped = true
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
        })
        control = ws
    }

    private fun lost(ws: WebSocket) {
        if (ws !== control) return
        control = null
        onState(false, null)
        if (stopped) return
        retry = runCatching {
            exec.schedule({ connect() }, backoff, TimeUnit.MILLISECONDS)
        }.getOrNull()
        backoff = minOf(backoff * 2, 30_000L)
    }

    private fun accept(sid: String) {
        val ch = DataChannel()
        var ready = false
        ch.ws = RelayClient.open(cfg, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("t", "accept").put("token", cfg.token).put("sid", sid).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!ready) {
                    if (runCatching { JSONObject(text).optString("t") }.getOrNull() == "connected") {
                        ready = true
                        onSession(ch)
                    } else webSocket.close(1000, null)
                    return
                }
                ch.onText?.invoke(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { ch.onBytes?.invoke(bytes) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { ch.onClose?.invoke() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { ch.onClose?.invoke() }
        })
    }
}
