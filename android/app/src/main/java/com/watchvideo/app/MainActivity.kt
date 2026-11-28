package com.watchvideo.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    companion object {
        private const val REQ_CAPTURE = 10
        private const val REQ_NOTIF = 11
        private const val BG = 0xFF0F1216.toInt()
        private const val CARD = 0xFF1A1F26.toInt()
        private const val FG = 0xFFE9ECF0.toInt()
        private const val MUTED = 0xFF9AA4B1.toInt()
        private const val ACCENT = 0xFF4F7DFF.toInt()
        private const val OK = 0xFF4CC477.toInt()
        private const val WARN = 0xFFF0A020.toInt()
        private const val DANGER = 0xFFFF6B6B.toInt()
    }

    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            addView(root)
        })
    }

    override fun onResume() {
        super.onResume()
        ShareService.statusListener = { render() }
        render()
    }

    override fun onPause() {
        ShareService.statusListener = null
        super.onPause()
    }

    // ------------------------------------------------------------ 화면 구성

    private fun render() {
        root.removeAllViews()
        if (Prefs.isPaired(this)) renderHome() else renderPair()
    }

    private fun renderPair(error: String? = null, host: String = "", name: String = Build.MODEL) {
        root.addView(title("내 PC 연결하기"))
        root.addView(text("PC에서 Watch-Video 트레이 아이콘 → '새 폰 연결'을 누르면 주소와 6자리 코드가 나와요. 한 번만 하면 다음부터는 자동으로 연결돼요.", MUTED))

        val card = card()
        val hostIn = input("PC 주소 (예: 192.168.0.10)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setText(host) }
        val codeIn = input("페어링 코드 6자리", InputType.TYPE_CLASS_NUMBER)
        val nameIn = input("이 폰 이름", InputType.TYPE_CLASS_TEXT).apply { setText(name) }
        val err = text(error ?: "", DANGER)
        val btn = button("연결", ACCENT)
        card.addView(label("PC 주소")); card.addView(hostIn)
        card.addView(label("페어링 코드")); card.addView(codeIn)
        card.addView(label("이 폰 이름")); card.addView(nameIn)
        card.addView(btn); card.addView(err)
        root.addView(card)

        btn.setOnClickListener {
            val h = hostIn.text.toString()
            val code = codeIn.text.toString().filter { it.isDigit() }
            val n = nameIn.text.toString().ifBlank { Build.MODEL }
            if (h.isBlank()) { err.text = "PC 주소를 입력하세요."; return@setOnClickListener }
            if (code.length != 6) { err.text = "6자리 코드를 입력하세요."; return@setOnClickListener }
            val norm = Prefs.normalizeHost(h)
            btn.isEnabled = false
            btn.text = "연결 중…"
            err.text = ""
            Net.pair(norm, code, n) { token, error ->
                runOnUiThread {
                    if (token != null) {
                        Prefs.save(this, norm, token)
                        render()
                    } else {
                        root.removeAllViews()
                        renderPair(error, h, n)
                    }
                }
            }
        }
    }

    private fun renderHome() {
        val host = Prefs.host(this)
        root.addView(title("Watch-Video"))
        root.addView(text("연결된 PC: $host", MUTED))

        // ---- 폰 → PC 조작
        val c1 = card()
        c1.addView(heading("🖥  폰으로 PC 조작"))
        c1.addView(text("PC 화면을 보면서 터치로 마우스·키보드를 조작해요.", MUTED))
        c1.addView(button("PC 조작하기", ACCENT).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, ControlActivity::class.java)) }
        })
        root.addView(c1)

        // ---- PC → 폰 보기/조작
        val c2 = card()
        c2.addView(heading("📱  PC에서 이 폰 보기"))
        val running = ShareService.running
        val status = when {
            !running -> "꺼짐" to MUTED
            !ShareService.connected -> "PC 연결 중…" to WARN
            ShareService.viewers > 0 -> "PC에서 보는 중" to OK
            else -> "대기 중 — PC에서 열면 바로 보여요" to OK
        }
        c2.addView(statusRow("화면 공유", status.first, status.second))
        val a11y = ControlAccessibilityService.isEnabled
        c2.addView(statusRow("PC에서 조작", if (a11y) "허용됨" else "꺼짐 (보기만 가능)", if (a11y) OK else WARN))
        ShareService.lastError?.let { c2.addView(text(it, DANGER)) }

        if (running) {
            c2.addView(button("공유 중지", CARD).apply { setOnClickListener { stopShare() } })
        } else {
            c2.addView(button("폰 화면 공유 시작", ACCENT).apply { setOnClickListener { startShare() } })
        }
        if (!a11y) {
            c2.addView(button("조작 권한 켜기 (접근성)", CARD).apply { setOnClickListener { openAccessibility() } })
        }
        c2.addView(text(
            "한 번 시작하면 폰을 재부팅하거나 직접 끌 때까지 계속 대기해요. PC 트레이 아이콘 → '내 폰 화면 보기'로 열 수 있어요.\n" +
                "※ 안드로이드 보안 정책상 '공유 시작'은 재부팅 후 한 번씩 직접 눌러야 해요.", MUTED))
        root.addView(c2)

        root.addView(button("PC 연결 해제 (다시 페어링)", BG).apply {
            setTextColor(DANGER)
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("이 폰의 PC 연결 정보를 지울까요?\nPC 관리 페이지에서도 이 기기를 해제해주세요.")
                    .setPositiveButton("지우기") { _, _ ->
                        stopShare()
                        Prefs.clear(this@MainActivity)
                        render()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        })
    }

    // ------------------------------------------------------------ 동작

    private fun startShare() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return  // 결과를 받은 뒤 다시 진행
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    private fun stopShare() {
        stopService(Intent(this, ShareService::class.java))
    }

    private fun openAccessibility() {
        AlertDialog.Builder(this)
            .setTitle("조작 권한 켜기")
            .setMessage("설정 화면에서 '설치된 앱'(또는 '설치된 서비스') → 'Watch-Video 원격 조작'을 찾아 켜주세요.\n\n이 권한은 PC에서 이 폰을 탭·스와이프·글자 입력할 때만 사용돼요.")
            .setPositiveButton("설정 열기") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("취소", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) return
        val intent = Intent(this, ShareService::class.java)
            .putExtra(ShareService.EXTRA_CODE, resultCode)
            .putExtra(ShareService.EXTRA_DATA, data)
        startForegroundService(intent)
    }

    // ------------------------------------------------------------ 뷰 도우미

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun title(s: String) = TextView(this).apply {
        text = s; setTextColor(FG); textSize = 26f; typeface = Typeface.DEFAULT_BOLD
        layoutParams = lp()
    }

    private fun heading(s: String) = TextView(this).apply {
        text = s; setTextColor(FG); textSize = 18f; typeface = Typeface.DEFAULT_BOLD
        layoutParams = lp()
    }

    private fun text(s: String, color: Int) = TextView(this).apply {
        text = s; setTextColor(color); textSize = 14f
        layoutParams = lp(8)
        visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun label(s: String) = TextView(this).apply {
        text = s; setTextColor(MUTED); textSize = 13f; layoutParams = lp(12)
    }

    private fun rounded(color: Int, radius: Int = 12, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, 16)
        setPadding(dp(18), dp(16), dp(18), dp(18))
        layoutParams = lp(18)
    }

    private fun input(hint: String, type: Int) = EditText(this).apply {
        this.hint = hint; inputType = type; setTextColor(FG); setHintTextColor(0xFF5F6B7A.toInt())
        background = rounded(0xFF242B34.toInt(), 10, 0xFF2E3640.toInt())
        setPadding(dp(12), dp(10), dp(12), dp(10)); textSize = 16f
        layoutParams = lp(4)
    }

    private fun button(s: String, color: Int) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 16f
        setTextColor(if (color == ACCENT) Color.WHITE else FG)
        background = rounded(color, 12, if (color == ACCENT) null else 0xFF2E3640.toInt())
        minHeight = dp(50)
        layoutParams = lp(14)
    }

    private fun statusRow(name: String, value: String, color: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = lp(10)
        addView(TextView(this@MainActivity).apply {
            text = name; setTextColor(MUTED); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(TextView(this@MainActivity).apply {
            text = "●  $value"; setTextColor(color); textSize = 14f; gravity = Gravity.END
        })
    }
}
