package com.watchvideo.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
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
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * 폰 화면을 PC로 보내는 서비스.
 *
 * - 한 번 "공유 시작"(안드로이드 화면 공유 허용)을 누르면 폰을 재부팅하거나 직접 끌 때까지 계속 대기합니다.
 * - PC와의 연결이 끊기면 자동으로 다시 연결합니다.
 * - PC에서 실제로 보고 있을 때만 화면을 인코딩해서 보냅니다 (배터리 절약).
 */
class ShareService : Service() {

    companion object {
        const val ACTION_STOP = "com.watchvideo.app.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "share"
        private const val NOTIF_ID = 1
        private const val MAX_DIM = 1280
        private const val FPS = 15
        private const val JPEG_QUALITY = 60

        @Volatile var running = false; private set
        @Volatile var connected = false; private set
        @Volatile var viewers = 0; private set
        @Volatile var lastError: String? = null; private set

        var statusListener: (() -> Unit)? = null

        fun notifyStatus() {
            Handler(Looper.getMainLooper()).post { statusListener?.invoke() }
        }
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var held: Image? = null
    private var bitmap: Bitmap? = null
    private var lastJpeg: ByteArray? = null
    private var lastW = 0
    private var lastH = 0

    private var realW = 0
    private var realH = 0
    private var dpi = 0

    private var ws: WebSocket? = null
    private var inflight = 0
    private var lastSent = 0L
    private var sendScheduled = false
    private var backoff = 1000L
    private var stopped = false
    private var authFailed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("share").also { it.start() }
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val notification = buildNotification("PC 연결 중…")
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
            if (data == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data)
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
            handler.post {
                setupDisplay()
                connect()
            }
        }
        notifyStatus()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.post { if (!stopped) setupDisplay() }  // 화면 회전
    }

    override fun onDestroy() {
        stopped = true
        running = false
        connected = false
        viewers = 0
        handler.post {
            ws?.close(1000, "stop")
            ws = null
            held?.close(); held = null
            display?.release(); display = null
            reader?.close(); reader = null
            projection?.stop(); projection = null
            thread.quitSafely()
        }
        notifyStatus()
        super.onDestroy()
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

    private fun canSend() = viewers > 0 && connected && ws != null && inflight < 2

    private fun trySend() {
        val img = held ?: return
        if (!canSend()) return
        val wait = 1000L / FPS - (SystemClock.uptimeMillis() - lastSent)
        if (wait > 0) {
            if (!sendScheduled) {
                sendScheduled = true
                handler.postDelayed({ sendScheduled = false; trySend() }, wait)
            }
            return
        }
        held = null
        val jpeg = try { encode(img) } catch (e: Exception) { null } finally { img.close() }
        if (jpeg != null) sendFrame(jpeg, lastW, lastH)
    }

    private fun encode(img: Image): ByteArray {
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
        return out.toByteArray().also { lastJpeg = it }
    }

    private fun sendFrame(jpeg: ByteArray, w: Int, h: Int) {
        val sock = ws ?: return
        sock.send(JSONObject().put("type", "frame").put("w", w).put("h", h).put("bytes", jpeg.size).toString())
        sock.send(jpeg.toByteString())
        inflight++
        lastSent = SystemClock.uptimeMillis()
    }

    /** 화면이 안 바뀌어서 새 이미지가 없을 때, 마지막 화면을 다시 보냄 */
    private fun sendCachedIfIdle() {
        if (held == null && canSend()) lastJpeg?.let { sendFrame(it, lastW, lastH) }
        trySend()
    }

    // ---------------------------------------------------------------- 연결

    private fun connect() {
        if (stopped || authFailed) return
        val host = Prefs.host(this)
        val token = Prefs.token(this)
        if (host == null || token == null) {
            lastError = "PC와 페어링되어 있지 않아요"
            main.post { stopSelf() }
            return
        }
        val req = Request.Builder().url("ws://$host/phone/ws").build()
        ws = Net.client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject()
                    .put("type", "phone_hello")
                    .put("token", token)
                    .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                handler.post { if (webSocket === ws) onMessage(m) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
        })
    }

    private fun lost(sock: WebSocket) {
        handler.post {
            if (sock !== ws) return@post
            ws = null
            connected = false
            viewers = 0
            inflight = 0
            notifyStatus()
            updateNotification()
            if (!stopped && !authFailed) {
                handler.postDelayed({ connect() }, backoff)
                backoff = min(backoff * 2, 30_000L)
            }
        }
    }

    private fun onMessage(m: JSONObject) {
        when (m.optString("type")) {
            "ready" -> {
                connected = true
                backoff = 1000L
                lastError = null
                sendStatus()
                notifyStatus(); updateNotification()
            }
            "auth_fail" -> {
                authFailed = true
                lastError = m.optString("message", "PC가 이 폰을 거부했어요. 다시 페어링해주세요.")
                main.post { stopSelf() }
            }
            "viewers" -> {
                viewers = m.optInt("count", 0)
                inflight = 0
                notifyStatus(); updateNotification()
                if (viewers > 0) { sendStatus(); sendCachedIfIdle() }
            }
            "ack" -> {
                inflight = max(0, inflight - 1)
                trySend()
            }
            "refresh" -> sendCachedIfIdle()
            "tap", "longpress", "swipe", "scroll", "global", "text", "key" -> {
                val w = realW; val h = realH
                main.post { ControlAccessibilityService.instance?.handle(m, w, h) }
                if (ControlAccessibilityService.instance == null) sendStatus()
            }
        }
    }

    private fun sendStatus() {
        ws?.send(JSONObject().put("type", "status")
            .put("accessibility", ControlAccessibilityService.isEnabled).toString())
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
            .setContentTitle("Watch-Video 폰 화면 공유")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "공유 중지", stop).build())
            .build()
    }

    private fun updateNotification() {
        val text = when {
            !connected -> "PC 연결 중…"
            viewers > 0 -> "PC에서 이 폰을 보는 중"
            else -> "대기 중 — PC에서 열면 바로 보여요"
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
