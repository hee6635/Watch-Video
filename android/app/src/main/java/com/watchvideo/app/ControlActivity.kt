package com.watchvideo.app

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.webkit.WebViewClient

/** 원격 화면 (PC 또는 다른 폰이 제공하는 웹 화면을 전체 화면으로 띄움) */
class ControlActivity : Activity() {
    companion object {
        const val EXTRA_URL = "url"
        /** false: 바로가기(HA 등) — 상태 표시줄 보이고 화면 자동 꺼짐 허용 */
        const val EXTRA_FULLSCREEN = "fullscreen"
    }

    private lateinit var web: WebView
    private var fullscreen = true

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fullscreen = intent.getBooleanExtra(EXTRA_FULLSCREEN, true)
        if (fullscreen) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.statusBarColor = 0xFF0F1216.toInt()
        }
        val url = intent.getStringExtra(EXTRA_URL)
        if (url == null) { finish(); return }

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            webChromeClient = android.webkit.WebChromeClient()
            setBackgroundColor(0xFF0F1216.toInt())
        }
        setContentView(web)
        web.loadUrl(url)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreen) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    override fun onDestroy() {
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }
}
