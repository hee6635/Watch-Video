package com.watchvideo.app

import android.content.Context
import android.os.Build
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit

const val DEFAULT_PORT = 8765

/** 내가 PC 호스트와 페어링한 정보 (폰 → PC 조작, 폰 화면을 PC로 보내기) */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("watchvideo", Context.MODE_PRIVATE)

    fun host(c: Context): String? = sp(c).getString("host", null)
    fun token(c: Context): String? = sp(c).getString("token", null)
    fun isPaired(c: Context) = host(c) != null && token(c) != null

    fun save(c: Context, host: String, token: String) {
        sp(c).edit().putString("host", host).putString("token", token).apply()
    }

    fun clear(c: Context) {
        sp(c).edit().remove("host").remove("token").remove("pc_name").apply()
    }

    /** 목록에 보이는 PC 별명 */
    fun pcName(c: Context): String = sp(c).getString("pc_name", null) ?: "내 PC"
    fun setPcName(c: Context, name: String) = sp(c).edit().putString("pc_name", name).apply()

    /** "192.168.0.10" / "http://192.168.0.10:8765/" → "192.168.0.10:8765" */
    fun normalizeHost(input: String): String {
        var h = input.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        h = h.substringBefore('/')
        if (!h.contains(':')) h = "$h:$DEFAULT_PORT"
        return h
    }
}

/** 내가 연결할 수 있는 다른 폰 목록 (이 폰 → 다른 폰 조작) */
/** kind: "phone" 또는 "pc" (목록 아이콘용) */
data class Target(val id: String, val name: String, val host: String, val token: String, val kind: String = "phone")

object Targets {
    private fun sp(c: Context) = c.getSharedPreferences("watchvideo", Context.MODE_PRIVATE)

    fun list(c: Context): List<Target> {
        val arr = runCatching { JSONArray(sp(c).getString("targets", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Target(o.getString("id"), o.getString("name"), o.getString("host"), o.getString("token"),
                o.optString("kind", "phone"))
        }
    }

    private fun write(c: Context, list: List<Target>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("host", it.host).put("token", it.token)
                .put("kind", it.kind))
        }
        sp(c).edit().putString("targets", arr.toString()).apply()
    }

    fun add(c: Context, name: String, host: String, token: String, kind: String = "phone") {
        // 같은 주소면 교체
        val rest = list(c).filter { it.host != host }
        write(c, rest + Target(UUID.randomUUID().toString().take(12), name, host, token, kind))
    }

    fun rename(c: Context, id: String, name: String) =
        write(c, list(c).map { if (it.id == id) it.copy(name = name) else it })

    fun remove(c: Context, id: String) = write(c, list(c).filter { it.id != id })
}

/** 이 폰을 다른 기기가 볼 때의 인증 (페어링 코드 + 신뢰 기기 목록) */
object HostAuth {
    private const val PAIR_MS = 5 * 60 * 1000L
    private const val MAX_ATTEMPTS = 5
    private val random = SecureRandom()
    private var code: String? = null
    private var expires = 0L
    private var failed = 0

    private fun sp(c: Context) = c.getSharedPreferences("watchvideo_host", Context.MODE_PRIVATE)

    private fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    @Synchronized
    fun startPairing(): String {
        code = "%06d".format(random.nextInt(1_000_000))
        expires = System.currentTimeMillis() + PAIR_MS
        failed = 0
        return code!!
    }

    @Synchronized
    fun stopPairing() { code = null }

    /** (코드, 남은 초) */
    @Synchronized
    fun status(): Pair<String?, Int> {
        val c = code ?: return null to 0
        val left = expires - System.currentTimeMillis()
        if (left <= 0) { code = null; return null to 0 }
        return c to (left / 1000).toInt()
    }

    /** 성공: (토큰, null) / 실패: (null, 오류 메시지) */
    @Synchronized
    fun pair(c: Context, input: String, name: String): Pair<String?, String?> {
        val cur = code
        if (cur == null || System.currentTimeMillis() > expires) {
            code = null
            return null to "이 폰에서 '새 기기 연결 코드'를 먼저 만들어주세요."
        }
        if (!MessageDigest.isEqual(cur.toByteArray(), input.trim().toByteArray())) {
            failed++
            if (failed >= MAX_ATTEMPTS) {
                code = null
                return null to "코드를 너무 많이 틀려서 닫았어요. 새 코드를 만들어주세요."
            }
            return null to "코드가 틀렸어요. (${MAX_ATTEMPTS - failed}번 남음)"
        }
        code = null
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val arr = devicesJson(c)
        arr.put(JSONObject()
            .put("id", UUID.randomUUID().toString().take(12))
            .put("name", name.ifBlank { "기기" }.take(40))
            .put("hash", hash(token))
            .put("created", System.currentTimeMillis()))
        sp(c).edit().putString("devices", arr.toString()).apply()
        return token to null
    }

    @Synchronized
    fun verify(c: Context, token: String?): JSONObject? {
        if (token.isNullOrEmpty()) return null
        val h = hash(token).toByteArray()
        val arr = devicesJson(c)
        for (i in 0 until arr.length()) {
            val d = arr.getJSONObject(i)
            if (MessageDigest.isEqual(d.getString("hash").toByteArray(), h)) return d
        }
        return null
    }

    private fun devicesJson(c: Context) =
        runCatching { JSONArray(sp(c).getString("devices", "[]")) }.getOrElse { JSONArray() }

    @Synchronized
    fun devices(c: Context): List<Pair<String, String>> {
        val arr = devicesJson(c)
        return (0 until arr.length()).map { arr.getJSONObject(it).let { d -> d.getString("id") to d.getString("name") } }
    }

    @Synchronized
    fun remove(c: Context, id: String) {
        val arr = devicesJson(c)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val d = arr.getJSONObject(i)
            if (d.getString("id") != id) out.put(d)
        }
        sp(c).edit().putString("devices", out.toString()).apply()
    }
}

object NetUtil {
    /** 이 폰의 IPv4 주소들 (와이파이, Tailscale 등) */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress ?: "" }
            .filter { it.isNotEmpty() }
            .sortedBy { if (it.startsWith("192.168.")) 0 else if (it.startsWith("100.")) 1 else 2 }
    }.getOrElse { emptyList() }
}

object Net {
    val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .build()

    /**
     * PC 호스트 또는 다른 폰과 페어링. 결과는 OkHttp 스레드에서 호출됩니다.
     * done(token, 상대 이름, 오류)
     */
    fun pair(host: String, code: String, name: String, done: (String?, String?, String?) -> Unit) {
        val req = Request.Builder().url("ws://$host/ws").build()
        client.newWebSocket(req, object : WebSocketListener() {
            var finished = false
            fun finish(token: String?, peer: String?, error: String?) {
                if (finished) return
                finished = true
                done(token, peer, error)
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "pair").put("code", code).put("name", name).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (m.optString("type")) {
                    "paired" -> {
                        finish(m.getString("token"), m.optString("host_name").ifEmpty { null }, null)
                        webSocket.close(1000, null)
                    }
                    "auth_fail" -> finish(null, null, m.optString("message", "페어링 실패"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(null, null, "연결할 수 없어요. 주소가 맞는지, 같은 와이파이인지 확인해주세요.\n(${t.message})")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(null, null, "연결이 끊겼어요.")
            }
        })
    }

    val deviceName: String get() = Build.MODEL
}

/** 중계 서버 관련 설정 */
object RelayPrefs {
    private fun sp(c: Context) = c.getSharedPreferences("watchvideo", Context.MODE_PRIVATE)

    /** 이 폰이 등록한 중계 서버 (밖에서 접속할 때 사용) */
    fun config(c: Context): com.watchvideo.app.relay.RelayConfig? =
        com.watchvideo.app.relay.RelayConfig.fromJson(sp(c).getString("relay", null))

    fun setConfig(c: Context, cfg: com.watchvideo.app.relay.RelayConfig?) {
        sp(c).edit().apply { if (cfg == null) remove("relay") else putString("relay", cfg.toJson().toString()) }.apply()
    }

    /** 이 폰을 중계 서버에 화면 기기로 올릴 때 쓰는 고정 id */
    fun selfId(c: Context): String {
        sp(c).getString("self_id", null)?.let { return it }
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        sp(c).edit().putString("self_id", id).apply()
        return id
    }

    /** 이 폰이 중계 서버 역할을 하는지 (재부팅 후 자동 시작용) */
    fun serverEnabled(c: Context) = sp(c).getBoolean("relay_server", false)
    fun setServerEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean("relay_server", on).apply()
}

/** 중계 서버(이 폰)에 등록된 기기 목록 */
class AndroidRelayStore(private val c: Context) : com.watchvideo.app.relay.RelayStore {
    private fun sp() = c.getSharedPreferences("watchvideo_relay", Context.MODE_PRIVATE)
    private fun hash(t: String) = MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun arr() = runCatching { JSONArray(sp().getString("devices", "[]")) }.getOrElse { JSONArray() }

    @Synchronized
    override fun verify(token: String?): Boolean {
        if (token.isNullOrEmpty()) return false
        val h = hash(token).toByteArray()
        val a = arr()
        return (0 until a.length()).any { MessageDigest.isEqual(a.getJSONObject(it).getString("hash").toByteArray(), h) }
    }

    @Synchronized
    override fun add(name: String): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val a = arr()
        a.put(JSONObject().put("id", UUID.randomUUID().toString().take(12)).put("name", name).put("hash", hash(token)))
        sp().edit().putString("devices", a.toString()).apply()
        return token
    }

    @Synchronized
    fun devices(): List<Pair<String, String>> {
        val a = arr()
        return (0 until a.length()).map { a.getJSONObject(it).let { d -> d.getString("id") to d.getString("name") } }
    }

    @Synchronized
    fun remove(id: String) {
        val a = arr()
        val out = JSONArray()
        for (i in 0 until a.length()) if (a.getJSONObject(i).getString("id") != id) out.put(a.getJSONObject(i))
        sp().edit().putString("devices", out.toString()).apply()
    }
}


/**
 * 바로가기 (Home Assistant 같은 집 안 웹 화면).
 * 비밀번호/토큰은 저장하지 않음 — 로그인은 그 화면에서 직접.
 */
data class Shortcut(
    val id: String,
    val name: String,
    val homeUrl: String,
    val awayUrl: String = "",
    /** 설치되어 있으면 먼저 실행할 앱 (예: Home Assistant 공식 앱) */
    val pkg: String = "",
)

object Shortcuts {
    const val HA_PACKAGE = "io.homeassistant.companion.android"
    private fun sp(c: Context) = c.getSharedPreferences("watchvideo", Context.MODE_PRIVATE)

    fun list(c: Context): List<Shortcut> {
        val arr = runCatching { JSONArray(sp(c).getString("shortcuts", "[]")) }.getOrElse { JSONArray() }
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Shortcut(o.getString("id"), o.getString("name"), o.optString("home"), o.optString("away"), o.optString("pkg"))
        }
    }

    private fun write(c: Context, list: List<Shortcut>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("home", it.homeUrl)
                .put("away", it.awayUrl).put("pkg", it.pkg))
        }
        sp(c).edit().putString("shortcuts", arr.toString()).apply()
    }

    fun get(c: Context, id: String?) = list(c).firstOrNull { it.id == id }

    /** id 가 없거나 처음 보는 id 면 추가, 있으면 수정 */
    fun save(c: Context, s: Shortcut) {
        val cur = list(c)
        write(c, if (cur.any { it.id == s.id }) cur.map { if (it.id == s.id) s else it } else cur + s)
    }

    fun remove(c: Context, id: String) = write(c, list(c).filter { it.id != id })

    fun newId() = UUID.randomUUID().toString().take(12)

    /** "192.168.50.243" → "http://192.168.50.243" */
    fun normalizeUrl(u: String): String {
        val t = u.trim()
        if (t.isEmpty()) return t
        return if (t.contains("://")) t else "http://$t"
    }
}
