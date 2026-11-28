package com.watchvideo.app.relay

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocketFactory

const val RELAY_PORT = 8770

/** 중계 서버에 등록된 기기(토큰) 저장소 */
interface RelayStore {
    /** 토큰이 등록된 기기면 true */
    fun verify(token: String?): Boolean
    /** 새 기기 등록 → 토큰 반환 */
    fun add(name: String): String
}

/**
 * 중계 서버 (S21 같은 집에 둔 폰에서 실행).
 *
 * 모든 기기가 이 서버로 "밖에서 안으로" 접속하므로 공유기 뒤에 있어도 서로 연결됩니다.
 * 연결 순서:
 *  1. 화면을 내주는 기기(PC, 공유 중인 폰)는 {"t":"host"} 로 접속해 대기 (제어 연결)
 *  2. 보는 기기가 {"t":"connect","host":id} 로 접속하면, 서버가 그 기기에 {"t":"incoming","sid"} 를 보냄
 *  3. 화면 기기가 새 연결로 {"t":"accept","sid"} → 서버가 둘을 이어 붙이고 {"t":"connected"} 를 양쪽에 보냄
 *  4. 이후 메시지는 그대로 전달 (기존 화면/입력 프로토콜, 기기 간 인증도 그대로)
 */
class RelayCore(
    port: Int,
    ssf: SSLServerSocketFactory?,
    private val store: RelayStore,
    private val log: (String) -> Unit = {},
) : NanoWSD(port) {

    data class HostInfo(val id: String, val name: String, val kind: String)

    var onChange: (() -> Unit)? = null

    private val random = SecureRandom()
    private val all: MutableSet<Conn> = Collections.newSetFromMap(ConcurrentHashMap())
    private val hosts = ConcurrentHashMap<String, Conn>()
    private val pending = ConcurrentHashMap<String, Conn>()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-timer").apply { isDaemon = true } }

    // 기기 등록 코드
    private var code: String? = null
    private var expires = 0L
    private var failed = 0

    init {
        if (ssf != null) makeSecure(ssf, null)
        // 끊긴 연결을 찾기 위한 주기적 ping
        timer.scheduleAtFixedRate({
            for (c in all) runCatching { c.ping(byteArrayOf(1)) }.onFailure { c.safeClose() }
        }, 20, 20, TimeUnit.SECONDS)
    }

    override fun stop() {
        super.stop()
        all.forEach { it.safeClose() }
        timer.shutdownNow()
    }

    fun hostList(): List<HostInfo> = hosts.values.map { HostInfo(it.hostId, it.name, it.kind) }.sortedBy { it.name }

    fun connectionCount() = all.size

    @Synchronized
    fun startPairing(): String {
        code = "%06d".format(random.nextInt(1_000_000))
        expires = System.currentTimeMillis() + 5 * 60_000L
        failed = 0
        changed()
        return code!!
    }

    @Synchronized
    fun stopPairing() { code = null; changed() }

    /** (코드, 남은 초) */
    @Synchronized
    fun pairingStatus(): Pair<String?, Int> {
        val c = code ?: return null to 0
        val left = expires - System.currentTimeMillis()
        if (left <= 0) { code = null; return null to 0 }
        return c to (left / 1000).toInt()
    }

    @Synchronized
    private fun pair(input: String, name: String): Pair<String?, String?> {
        val cur = code
        if (cur == null || System.currentTimeMillis() > expires) {
            code = null
            return null to "중계 서버(S21)에서 '기기 등록 코드'를 먼저 만들어주세요."
        }
        if (!MessageDigest.isEqual(cur.toByteArray(), input.trim().toByteArray())) {
            failed++
            if (failed >= 5) { code = null; return null to "코드를 너무 많이 틀려서 닫았어요. 새 코드를 만들어주세요." }
            return null to "코드가 틀렸어요. (${5 - failed}번 남음)"
        }
        code = null
        return store.add(name.ifBlank { "기기" }.take(40)) to null
    }

    private fun changed() { runCatching { onChange?.invoke() } }

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "Watch-Video relay")

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket = Conn(handshake)

    inner class Conn(handshake: NanoHTTPD.IHTTPSession) : NanoWSD.WebSocket(handshake) {
        @Volatile var peer: Conn? = null
        @Volatile private var closed = false
        @Volatile private var started = false
        var hostId = ""
        var name = ""
        var kind = ""
        private var sid: String? = null

        override fun onOpen() { all.add(this) }

        override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = cleanup()
        override fun onException(exception: IOException) = cleanup()
        override fun onPong(pong: NanoWSD.WebSocketFrame) {}

        override fun onMessage(message: NanoWSD.WebSocketFrame) {
            val p = peer
            if (p != null) {
                // 이어진 상태: 그대로 전달
                try {
                    if (message.opCode == NanoWSD.WebSocketFrame.OpCode.Binary) p.send(message.binaryPayload)
                    else p.send(message.textPayload)
                } catch (e: IOException) {
                    p.safeClose(); safeClose()
                }
                return
            }
            if (started || message.opCode != NanoWSD.WebSocketFrame.OpCode.Text) return
            started = true
            val m = runCatching { JSONObject(message.textPayload) }.getOrNull()
            if (m == null) { safeClose(); return }
            handleFirst(m)
        }

        private fun reply(o: JSONObject) { runCatching { send(o.toString()) } }

        private fun error(code: String, msg: String) {
            reply(JSONObject().put("t", "error").put("code", code).put("message", msg))
            closeSoon()
        }

        /** 답을 보낸 직후 바로 끊으면 일부 클라이언트가 답을 못 읽음 → 상대가 먼저 끊게 잠시 기다림 */
        fun closeSoon() {
            runCatching { timer.schedule({ safeClose() }, 2, TimeUnit.SECONDS) }.onFailure { safeClose() }
        }

        private fun handleFirst(m: JSONObject) {
            val t = m.optString("t")
            if (t == "relay_pair") {
                val (token, err) = pair(m.optString("code"), m.optString("name"))
                if (token != null) {
                    reply(JSONObject().put("t", "relay_paired").put("token", token))
                    log("기기 등록: ${m.optString("name")}")
                    changed()
                    closeSoon()
                } else error("bad_code", err ?: "실패")
                return
            }
            if (!store.verify(m.optString("token"))) {
                error("unauthorized", "중계 서버에 등록되지 않은 기기예요. 다시 등록해주세요.")
                return
            }
            when (t) {
                "host" -> {
                    hostId = m.optString("id").take(64)
                    name = m.optString("name").take(40).ifBlank { "기기" }
                    kind = if (m.optString("kind") == "phone") "phone" else "pc"
                    if (hostId.isEmpty()) { safeClose(); return }
                    val old = hosts.put(hostId, this)
                    if (old != null && old !== this) old.safeClose()
                    reply(JSONObject().put("t", "registered"))
                    log("대기 중인 기기: $name")
                    changed()
                }
                "list" -> {
                    val arr = JSONArray()
                    hostList().forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind)) }
                    reply(JSONObject().put("t", "hosts").put("hosts", arr))
                    closeSoon()
                }
                "connect" -> {
                    val host = hosts[m.optString("host")]
                    if (host == null) {
                        error("host_offline", "그 기기가 지금 중계 서버에 연결되어 있지 않아요.")
                        return
                    }
                    val s = UUID.randomUUID().toString()
                    sid = s
                    pending[s] = this
                    host.reply(JSONObject().put("t", "incoming").put("sid", s))
                    timer.schedule({
                        if (pending.remove(s) != null) error("host_timeout", "그 기기가 응답하지 않아요.")
                    }, 15, TimeUnit.SECONDS)
                }
                "accept" -> {
                    val viewer = pending.remove(m.optString("sid"))
                    if (viewer == null) { safeClose(); return }
                    peer = viewer
                    viewer.peer = this
                    val ok = JSONObject().put("t", "connected").toString()
                    runCatching { send(ok) }
                    runCatching { viewer.send(ok) }
                    changed()
                }
                else -> safeClose()
            }
        }

        fun safeClose() {
            if (closed) return
            runCatching { close(NanoWSD.WebSocketFrame.CloseCode.NormalClosure, "bye", false) }
            cleanup()
        }

        private fun cleanup() {
            if (closed) return
            closed = true
            all.remove(this)
            sid?.let { pending.remove(it) }
            if (hostId.isNotEmpty() && hosts[hostId] === this) {
                hosts.remove(hostId)
                log("연결 끊김: $name")
            }
            val p = peer
            peer = null
            if (p != null) { p.peer = null; p.safeClose() }
            changed()
        }
    }
}
