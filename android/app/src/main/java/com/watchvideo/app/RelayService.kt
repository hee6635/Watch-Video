package com.watchvideo.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.watchvideo.app.relay.AssetSource
import com.watchvideo.app.relay.RELAY_PORT
import com.watchvideo.app.relay.RelayCore
import com.watchvideo.app.relay.Tls
import com.watchvideo.app.relay.ViewerProxy
import java.io.File

/**
 * 이 폰을 중계 서버로 사용 (집에 둔 S21 등).
 * 화면이 꺼져도 계속 동작하도록 CPU/와이파이 잠금을 유지하고, 재부팅하면 자동으로 다시 시작합니다.
 */
class RelayService : Service() {

    companion object {
        private const val CHANNEL = "relay"
        private const val NOTIF_ID = 2

        @Volatile var instance: RelayService? = null; private set
        @Volatile var error: String? = null; private set
        var statusListener: (() -> Unit)? = null

        fun notifyStatus() {
            Handler(Looper.getMainLooper()).post { statusListener?.invoke() }
        }

        fun start(c: Context) {
            RelayPrefs.setServerEnabled(c, true)
            c.startForegroundService(Intent(c, RelayService::class.java))
        }

        fun stop(c: Context) {
            RelayPrefs.setServerEnabled(c, false)
            c.stopService(Intent(c, RelayService::class.java))
        }
    }

    var core: RelayCore? = null; private set
    var fingerprint: String = ""; private set
    lateinit var store: AndroidRelayStore; private set
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = AndroidRelayStore(this)
        createChannel()
        val n = buildNotification("시작하는 중…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WatchVideo:relay").apply { acquire() }
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(mode, "WatchVideo:relay").apply { acquire() }

        Thread {
            try {
                val cert = Tls.loadOrCreate(File(filesDir, "relay"))
                fingerprint = cert.fingerprint
                val c = RelayCore(RELAY_PORT, Tls.serverSocketFactory(cert), store)
                c.onChange = { notifyStatus(); updateNotification() }
                c.start(0, true)
                core = c
                error = null
            } catch (e: Exception) {
                error = "중계 서버를 시작하지 못했어요: ${e.message}"
            }
            notifyStatus()
            updateNotification()
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        instance = null
        runCatching { core?.stop() }
        core = null
        runCatching { wake?.release() }
        runCatching { wifi?.release() }
        notifyStatus()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "중계 서버", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Watch-Video 중계 서버 실행 중")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun updateNotification() {
        val c = core
        val text = when {
            error != null -> error!!
            c == null -> "시작하는 중…"
            else -> "대기 중인 기기 ${c.hostList().size}대 · 연결 ${c.connectionCount()}개"
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}

/** 재부팅 후 중계 서버 자동 시작 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && RelayPrefs.serverEnabled(context)) {
            runCatching { context.startForegroundService(Intent(context, RelayService::class.java)) }
        }
    }
}

/** 중계 서버를 거쳐 원격 화면을 열 때 쓰는 로컬 프록시 (앱 전체에서 하나) */
object ProxyHolder {
    private var proxy: ViewerProxy? = null

    @Synchronized
    fun ensure(c: Context): Boolean {
        if (proxy?.isAlive == true) return true
        val app = c.applicationContext
        val p = ViewerProxy(AssetSource { path ->
            runCatching { app.assets.open(path).use { it.readBytes() } }.getOrNull()
        }, { RelayPrefs.config(app) })
        return try {
            p.start(0, true)
            proxy = p
            true
        } catch (e: Exception) {
            false
        }
    }
}
