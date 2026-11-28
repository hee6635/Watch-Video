package com.watchvideo.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.watchvideo.app.relay.DataChannel
import com.watchvideo.app.relay.HostLink
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.min

/**
 * 이 폰 화면을 다른 기기로 보내는 서비스.
 *
 * 보내는 곳(Sink)은 여러 개일 수 있어요:
 *  - 다른 폰/브라우저: 이 폰 안의 서버(LocalServer, 포트 8765)에 직접 접속
 *  - PC: PC 호스트와 페어링되어 있으면 PC로 접속해서 대기
 *
 * 한 번 "공유 시작"을 누르면 재부팅하거나 직접 끌 때까지 대기하고,
 * 누군가 보고 있을 때만 화면을 인코딩해서 보냅니다 (배터리 절약).
 */
class ShareService : Service() {

    companion object {
        const val ACTION_STOP = "com.watchvideo.app.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "share"
        private const val NOTIF_ID = 1
        private const val MAX_DIM = 1280
        private const val FPS = 20
        private const val JPEG_QUALITY = 60
        private val INPUT_TYPES = setOf("tap", "longpress", "swipe", "scroll", "global", "text", "key")

        @Volatile var instance: ShareService? = null; private set
        @Volatile var running = false; private set
        @Volatile var pcConnected = false; private set
        @Volatile var watchers = 0; private set
        @Volatile var serverError: String? = null; private set
        @Volatile var lastError: String? = null; private set
        @Volatile var relayConnected = false; private set
        @Volatile var relayError: String? = null; private set

        var statusListener: (() -> Unit)? = null

        fun notifyStatus() {
            Handler(Looper.getMainLooper()).post { statusListener?.invoke() }
        }
    }

    // ---------------------------------------------------------------- 보내는 곳

    abstract class Sink {
        var inflight = 0
        var seq = -1L
        abstract fun watching(): Boolean
        abstract fun sendText(s: String)
        abstract fun sendBytes(b: ByteArray)
    }

    /** PC 호스트 연결 */
    private inner class PcSink(val ws: WebSocket) : Sink() {
        var ready = false
        var viewers = 0
        override fun watching() = ready && viewers > 0
        override fun sendText(s: String) { ws.send(s) }
        override fun sendBytes(b: ByteArray) { ws.send(b.toByteString()) }
    }

    /** 이 폰에 접속해서 보는 기기 (페어링/토큰으로 인증 필요) */
    abstract class AuthSink : Sink() {
        @Volatile var authed = false
        override fun watching() = authed
        abstract fun close()
    }

    /** 같은 와이파이에서 이 폰 서버에 직접 접속한 기기 */
    inner class LocalSink(private val conn: LocalServer.Conn) : AuthSink() {
        override fun sendText(s: String) { runCatching { conn.safeSend(s) }.onFailure { close() } }
        override fun sendBytes(b: ByteArray) { runCatching { conn.safeSend(b) }.onFailure { close() } }
        override fun close() = conn.safeClose()
    }

    /** 중계 서버를 거쳐 접속한 기기 */
    inner class RelaySink(private val ch: DataChannel) : AuthSink() {
        override fun sendText(s: String) { if (!ch.sendText(s)) close() }
        override fun sendBytes(b: ByteArray) { if (!ch.sendBytes(b)) close() }
        override fun close() = ch.close()
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val main = Handler(Looper.getMainLooper())
    private val sinks = CopyOnWriteArrayList<Sink>()

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var server: LocalServer? = null
    private var held: Image? = null
    private var bitmap: Bitmap? = null
    private var lastJpeg: ByteArray? = null
    private var lastW = 0
    private var lastH = 0
    private var frameSeq = 0L

    private var realW = 0
    private var realH = 0
    private var dpi = 0

    private var pc: PcSink? = null
    private var lastSent = 0L
    private var sendScheduled = false
    private var backoff = 1000L
    private var stopped = false
    private var pcAuthFailed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        thread = HandlerThread("share").also { it.start() }
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val notification = buildNotification("시작하는 중…")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        if (projection == null) {
            val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
            }
            val p = data?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, it) }
            if (p == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post { stopSelf() }
                }
            }, handler)
            running = true
            lastError = null
            startServer()
            startRelayLink()
            handler.post {
                setupDisplay()
                connectPc()
            }
        }
        notifyStatus()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.post { if (!stopped) setupDisplay() }  // 화면 회전, 폴드 펼침/접힘
    }

    override fun onDestroy() {
        stopped = true
        instance = null
        running = false
        pcConnected = false
        watchers = 0
        runCatching { server?.stop() }
        relayLink?.stop()
        relayLink = null
        relayConnected = false
        server = null
        handler.post {
            pc?.ws?.close(1000, "stop"); pc = null
            sinks.clear()
            held?.close(); held = null
            display?.release(); display = null
            reader?.close(); reader = null
            projection?.stop(); projection = null
            thread.quitSafely()
        }
        notifyStatus()
        super.onDestroy()
    }

    private var relayLink: HostLink? = null

    /** 중계 서버가 등록되어 있으면 이 폰도 거기에 올려서 밖에서 볼 수 있게 함 */
    private fun startRelayLink() {
        val cfg = RelayPrefs.config(this) ?: return
        relayLink = HostLink(cfg, RelayPrefs.selfId(this), Build.MODEL, "phone",
            onSession = { ch ->
                val sink = RelaySink(ch)
                ch.onText = { onLocalMessage(sink, it) }
                ch.onClose = { removeSink(sink) }
                addLocal(sink)
            },
            onState = { connected, err ->
                relayConnected = connected
                if (connected) relayError = null else if (err != null) relayError = err
                notifyStatus()
            }).also { it.start() }
    }

    /** 중계 서버 등록/해제 후 다시 연결 */
    fun restartRelayLink() {
        relayLink?.stop()
        relayLink = null
        relayConnected = false
        relayError = null
        startRelayLink()
        notifyStatus()
    }

    private fun startServer() {
        serverError = null
        try {
            server = LocalServer(this, DEFAULT_PORT).also { it.start(0, true) }
        } catch (e: Exception) {
            serverError = "다른 기기용 연결을 열지 못했어요 (${e.message})"
        }
    }

    // ---------------------------------------------------------------- 캡처

    private fun readMetrics() {
        val wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            realW = b.width(); realH = b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            realW = dm.widthPixels; realH = dm.heightPixels
        }
        dpi = resources.displayMetrics.densityDpi
    }

    private fun setupDisplay() {
        val p = projection ?: return
        val oldW = realW; val oldH = realH
        readMetrics()
        if (display != null && oldW == realW && oldH == realH) return
        val scale = min(1f, MAX_DIM.toFloat() / max(realW, realH))
        val w = ((realW * scale).toInt() / 2) * 2
        val h = ((realH * scale).toInt() / 2) * 2
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        newReader.setOnImageAvailableListener({ r -> onImage(r) }, handler)
        val d = display
        if (d == null) {
            display = p.createVirtualDisplay(
                "WatchVideo", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface, null, handler
            )
        } else {
            d.resize(w, h, dpi)
            d.surface = newReader.surface
        }
        held?.close(); held = null
        reader?.close()
        reader = newReader
    }

    private fun onImage(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        held?.close()
        held = img
        trySend()
    }

    private fun ready(s: Sink) = s.watching() && s.inflight < 2

    private fun trySend() {
        val img = held ?: return
        if (sinks.none { ready(it) }) return
        val wait = 1000L / FPS - (SystemClock.uptimeMillis() - lastSent)
        if (wait > 0) {
            if (!sendScheduled) {
                sendScheduled = true
                handler.postDelayed({ sendScheduled = false; trySend() }, wait)
            }
            return
        }
        held = null
        val ok = try { encode(img); true } catch (e: Exception) { false } finally { img.close() }
        if (!ok) return
        frameSeq++
        lastSent = SystemClock.uptimeMillis()
        sinks.forEach { if (ready(it)) deliver(it) }
    }

    private fun deliver(s: Sink) {
        val jpeg = lastJpeg ?: return
        try {
            s.sendText(JSONObject().put("type", "frame").put("w", lastW).put("h", lastH).put("bytes", jpeg.size).toString())
            s.sendBytes(jpeg)
            s.inflight++
            s.seq = frameSeq
        } catch (e: Exception) {
            removeSink(s)
        }
    }

    private fun encode(img: Image) {
        val plane = img.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * img.width
        val bw = img.width + rowPadding / pixelStride
        var bmp = bitmap
        if (bmp == null || bmp.width != bw || bmp.height != img.height) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(bw, img.height, Bitmap.Config.ARGB_8888)
            bitmap = bmp
        }
        val buf = plane.buffer
        buf.rewind()
        bmp!!.copyPixelsFromBuffer(buf)
        val src = if (bw == img.width) bmp else Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
        val out = ByteArrayOutputStream(64 * 1024)
        src.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        if (src !== bmp) src.recycle()
        lastW = img.width; lastH = img.height
        lastJpeg = out.toByteArray()
    }

    /** 새로 보기 시작한 곳: 화면이 그대로면 새 이미지가 안 오므로 마지막 화면을 바로 보냄 */
    private fun startWatching(s: Sink) {
        s.inflight = 0
        s.seq = -1
        if (held == null && lastJpeg != null) deliver(s)
        trySend()
        updateWatchers()
    }

    private fun onAck(s: Sink) {
        s.inflight = max(0, s.inflight - 1)
        if (s.seq < frameSeq && held == null && ready(s)) deliver(s)
        trySend()
    }

    private fun onInput(m: JSONObject) {
        val w = realW; val h = realH
        main.post { ControlAccessibilityService.instance?.handle(m, w, h) }
    }

    private fun statusJson() = JSONObject().put("type", "status")
        .put("accessibility", ControlAccessibilityService.isEnabled).toString()

    private fun updateWatchers() {
        watchers = sinks.count { it.watching() }
        notifyStatus()
        updateNotification()
    }

    // ---------------------------------------------------------------- 직접 접속 (다른 폰/브라우저)

    fun addLocal(s: AuthSink) { handler.post { sinks.add(s) } }

    fun removeSink(s: Sink) {
        handler.post {
            if (sinks.remove(s)) updateWatchers()
        }
    }

    fun onLocalMessage(s: AuthSink, text: String) {
        val m = runCatching { JSONObject(text) }.getOrNull() ?: return
        handler.post {
            if (!sinks.contains(s)) return@post
            val type = m.optString("type")
            if (!s.authed) {
                when (type) {
                    "pair" -> {
                        val (token, err) = HostAuth.pair(this, m.optString("code"), m.optString("name"))
                        if (token == null) {
                            s.sendText(JSONObject().put("type", "auth_fail").put("reason", "bad_code").put("message", err).toString())
                            s.close()
                            return@post
                        }
                        s.sendText(JSONObject().put("type", "paired").put("token", token).put("host_name", Net.deviceName).toString())
                        notifyStatus()
                    }
                    "hello" -> {
                        if (HostAuth.verify(this, m.optString("token")) == null) {
                            s.sendText(JSONObject().put("type", "auth_fail").put("reason", "unknown_device")
                                .put("message", "이 기기는 연결 허용 목록에 없어요. 다시 페어링해주세요.").toString())
                            s.close()
                            return@post
                        }
                    }
                    else -> { s.close(); return@post }
                }
                s.authed = true
                s.sendText(JSONObject().put("type", "welcome").put("host", Net.deviceName).toString())
                s.sendText(statusJson())
                startWatching(s)
                return@post
            }
            when (type) {
                "ack" -> onAck(s)
                "refresh" -> { if (held == null && lastJpeg != null && s.inflight < 2) deliver(s); trySend() }
                in INPUT_TYPES -> {
                    onInput(m)
                    if (!ControlAccessibilityService.isEnabled) s.sendText(statusJson())
                }
            }
        }
    }

    /** 연결 허용을 해제한 기기는 바로 끊음 */
    fun dropUntrusted() {
        handler.post {
            // 토큰을 기억하지 않으므로, 해제 시 모든 직접 연결을 끊고 다시 인증하게 함
            sinks.filterIsInstance<AuthSink>().forEach { it.close() }
        }
    }

    // ---------------------------------------------------------------- PC 연결

    private fun connectPc() {
        if (stopped || pcAuthFailed) return
        val host = Prefs.host(this) ?: return
        val token = Prefs.token(this) ?: return
        val req = Request.Builder().url("ws://$host/phone/ws").build()
        val ws = Net.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject()
                    .put("type", "phone_hello")
                    .put("token", token)
                    .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                handler.post { if (webSocket === pc?.ws) onPcMessage(m) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = pcLost(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = pcLost(webSocket)
        })
        val sink = PcSink(ws)
        pc = sink
        sinks.add(sink)
    }

    private fun pcLost(ws: WebSocket) {
        handler.post {
            val s = pc ?: return@post
            if (s.ws !== ws) return@post
            sinks.remove(s)
            pc = null
            pcConnected = false
            updateWatchers()
            if (!stopped && !pcAuthFailed) {
                handler.postDelayed({ connectPc() }, backoff)
                backoff = min(backoff * 2, 30_000L)
            }
        }
    }

    private fun onPcMessage(m: JSONObject) {
        val s = pc ?: return
        when (val type = m.optString("type")) {
            "ready" -> {
                s.ready = true
                pcConnected = true
                backoff = 1000L
                s.sendText(statusJson())
                updateWatchers()
            }
            "auth_fail" -> {
                pcAuthFailed = true
                lastError = "PC가 이 폰을 거부했어요. PC를 다시 추가해주세요."
                notifyStatus()
            }
            "viewers" -> {
                val was = s.watching()
                s.viewers = m.optInt("count", 0)
                if (s.watching() && !was) { s.sendText(statusJson()); startWatching(s) } else updateWatchers()
            }
            "ack" -> onAck(s)
            "refresh" -> { if (held == null && lastJpeg != null && s.inflight < 2) deliver(s); trySend() }
            else -> if (type in INPUT_TYPES) {
                onInput(m)
                if (!ControlAccessibilityService.isEnabled) s.sendText(statusJson())
            }
        }
    }

    // ---------------------------------------------------------------- 알림

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "폰 화면 공유", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Watch-Video 화면 공유 중")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "공유 중지", stop).build())
            .build()
    }

    private fun updateNotification() {
        val text = if (watchers > 0) "다른 기기에서 이 폰을 보는 중 ($watchers)" else "대기 중 — 연결하면 바로 보여요"
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
