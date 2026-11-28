package com.watchvideo.app

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("watchvideo", Context.MODE_PRIVATE)

    fun host(c: Context): String? = sp(c).getString("host", null)
    fun token(c: Context): String? = sp(c).getString("token", null)
    fun isPaired(c: Context) = host(c) != null && token(c) != null

    fun save(c: Context, host: String, token: String) {
        sp(c).edit().putString("host", host).putString("token", token).apply()
    }

    fun clear(c: Context) {
        sp(c).edit().clear().apply()
    }

    /** "192.168.0.10" / "http://192.168.0.10:8765/" → "192.168.0.10:8765" */
    fun normalizeHost(input: String): String {
        var h = input.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        h = h.substringBefore('/')
        if (!h.contains(':')) h = "$h:8765"
        return h
    }
}

object Net {
    val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .build()

    /** PC 호스트와 페어링. 결과는 OkHttp 스레드에서 호출됩니다. */
    fun pair(host: String, code: String, name: String, done: (token: String?, error: String?) -> Unit) {
        val req = Request.Builder().url("ws://$host/ws").build()
        client.newWebSocket(req, object : WebSocketListener() {
            var finished = false
            fun finish(token: String?, error: String?) {
                if (finished) return
                finished = true
                done(token, error)
            }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "pair").put("code", code).put("name", name).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (m.optString("type")) {
                    "paired" -> {
                        finish(m.getString("token"), null)
                        webSocket.close(1000, null)
                    }
                    "auth_fail" -> finish(null, m.optString("message", "페어링 실패"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finish(null, "PC에 연결할 수 없어요. 주소와 같은 와이파이인지 확인해주세요.\n(${t.message})")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(null, "연결이 끊겼어요.")
            }
        })
    }
}
