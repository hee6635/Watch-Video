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
import android.os.Handler
import android.os.Looper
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
        private const val FIELD = 0xFF242B34.toInt()
        private const val LINE = 0xFF2E3640.toInt()
        private const val FG = 0xFFE9ECF0.toInt()
        private const val MUTED = 0xFF9AA4B1.toInt()
        private const val ACCENT = 0xFF4F7DFF.toInt()
        private const val OK = 0xFF4CC477.toInt()
        private const val WARN = 0xFFF0A020.toInt()
        private const val DANGER = 0xFFFF6B6B.toInt()
    }

    private enum class Page { HOME, ADD_PC, ADD_PHONE }

    private lateinit var root: LinearLayout
    private var page = Page.HOME
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (page == Page.HOME && HostAuth.status().first != null) render()
            ticker.postDelayed(this, 1000)
        }
    }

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
        ShareService.statusListener = { if (page == Page.HOME) render() }
        ticker.post(tick)
        render()
    }

    override fun onPause() {
        ShareService.statusListener = null
        ticker.removeCallbacks(tick)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (page != Page.HOME) { page = Page.HOME; render() } else {
            @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    private fun render() {
        root.removeAllViews()
        when (page) {
            Page.HOME -> renderHome()
            Page.ADD_PC -> renderAdd(pc = true)
            Page.ADD_PHONE -> renderAdd(pc = false)
        }
    }

    // ------------------------------------------------------------ 홈

    private fun renderHome() {
        root.addView(title("Watch-Video"))

        // ---- 1. 내가 조작할 기기
        val c1 = card()
        c1.addView(heading("내 기기에 연결"))
        val pcHost = Prefs.host(this)
        val targets = Targets.list(this)
        if (pcHost == null && targets.isEmpty()) {
            c1.addView(text("아직 추가한 기기가 없어요. 아래에서 PC나 다른 폰을 추가하세요.", MUTED))
        }
        if (pcHost != null) {
            c1.addView(deviceRow("🖥", "내 PC", pcHost,
                onOpen = { openRemote("http://$pcHost/#token=${Prefs.token(this)}") },
                onDelete = {
                    confirm("PC 연결 정보를 지울까요?\n(PC 관리 페이지에서도 이 폰을 해제해주세요)") {
                        Prefs.clear(this); stopShareIfIdle(); render()
                    }
                }))
        }
        for (t in targets) {
            c1.addView(deviceRow("📱", t.name, t.host,
                onOpen = { openRemote("http://${t.host}/#token=${t.token}") },
                onDelete = { confirm("'${t.name}' 연결 정보를 지울까요?") { Targets.remove(this, t.id); render() } }))
        }
        val addRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(14) }
        addRow.addView(button("+ 다른 폰 추가", ACCENT).apply {
            layoutParams = weightLp(); setOnClickListener { page = Page.ADD_PHONE; render() }
        })
        if (pcHost == null) {
            addRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            addRow.addView(button("+ PC 추가", FIELD).apply {
                layoutParams = weightLp(); setOnClickListener { page = Page.ADD_PC; render() }
            })
        }
        c1.addView(addRow)
        root.addView(c1)

        // ---- 2. 이 폰을 다른 기기에서 보기
        val c2 = card()
        c2.addView(heading("이 폰을 다른 기기에서 보기"))
        val running = ShareService.running
        val shareStatus = when {
            !running -> "꺼짐" to MUTED
            ShareService.watchers > 0 -> "보는 중 (${ShareService.watchers})" to OK
            else -> "켜짐 — 연결 기다리는 중" to OK
        }
        c2.addView(statusRow("화면 공유", shareStatus.first, shareStatus.second))
        val a11y = ControlAccessibilityService.isEnabled
        c2.addView(statusRow("원격 조작", if (a11y) "허용됨" else "꺼짐 (보기만 가능)", if (a11y) OK else WARN))
        if (pcHost != null && running) {
            c2.addView(statusRow("PC 연결", if (ShareService.pcConnected) "연결됨" else "연결 중…",
                if (ShareService.pcConnected) OK else WARN))
        }
        ShareService.serverError?.let { c2.addView(text(it, DANGER)) }
        ShareService.lastError?.let { c2.addView(text(it, DANGER)) }

        if (running) {
            val addrs = NetUtil.localAddresses()
            c2.addView(label("이 폰 주소 (다른 폰에서 입력)"))
            c2.addView(TextView(this).apply {
                text = if (addrs.isEmpty()) "와이파이에 연결해주세요" else addrs.joinToString("\n") { "$it" }
                setTextColor(FG); textSize = 20f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
                layoutParams = lp(4)
            })
            val (code, left) = HostAuth.status()
            if (code != null) {
                c2.addView(label("새 기기 연결 코드 · ${left / 60}:${"%02d".format(left % 60)} 남음"))
                c2.addView(TextView(this).apply {
                    text = code.chunked(3).joinToString(" ")
                    setTextColor(FG); textSize = 40f; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    letterSpacing = 0.15f; layoutParams = lp(2)
                })
                c2.addView(button("코드 취소", FIELD).apply { setOnClickListener { HostAuth.stopPairing(); render() } })
            } else {
                c2.addView(button("새 기기 연결 코드 만들기", ACCENT).apply {
                    setOnClickListener { HostAuth.startPairing(); render() }
                })
            }
            c2.addView(button("공유 중지", FIELD).apply { setOnClickListener { stopShare() } })
        } else {
            c2.addView(button("화면 공유 시작", ACCENT).apply { setOnClickListener { startShare() } })
        }
        if (!a11y) {
            c2.addView(button("원격 조작 허용하기 (접근성)", FIELD).apply { setOnClickListener { openAccessibility() } })
        }

        val trusted = HostAuth.devices(this)
        if (trusted.isNotEmpty()) {
            c2.addView(label("연결을 허용한 기기"))
            for ((id, name) in trusted) {
                c2.addView(deviceRow("🔑", name, null, onOpen = null, onDelete = {
                    confirm("'$name'의 연결 허용을 해제할까요?") {
                        HostAuth.remove(this, id)
                        ShareService.instance?.dropUntrusted()
                        render()
                    }
                }))
            }
        }
        c2.addView(text(
            "다른 폰에서: Watch-Video 앱 → '+ 다른 폰 추가' → 위 주소와 코드 입력.\n" +
                "한 번 연결하면 다음부터는 코드 없이 바로 열려요. 공유는 재부팅하거나 끌 때까지 켜져 있어요.\n" +
                "※ 안드로이드 정책상 '화면 공유 시작'은 재부팅 후 한 번씩 직접 눌러야 해요.", MUTED))
        root.addView(c2)
    }

    // ------------------------------------------------------------ 기기 추가

    private fun renderAdd(pc: Boolean, error: String? = null, host: String = "", name: String = Build.MODEL) {
        root.addView(button("← 뒤로", BG).apply {
            setTextColor(MUTED); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { page = Page.HOME; render() }
        })
        root.addView(title(if (pc) "PC 추가" else "다른 폰 추가"))
        root.addView(text(
            if (pc) "PC 트레이 아이콘 → '새 폰 연결'을 누르면 주소와 6자리 코드가 나와요."
            else "연결할 폰에서 Watch-Video 앱 → '화면 공유 시작' → '새 기기 연결 코드 만들기'를 누르면 주소와 코드가 나와요.",
            MUTED))

        val card = card()
        val hostIn = input(if (pc) "PC 주소 (예: 192.168.0.10)" else "폰 주소 (예: 192.168.0.23)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setText(host) }
        val codeIn = input("6자리 코드", InputType.TYPE_CLASS_NUMBER)
        val nameIn = input("이 폰 이름", InputType.TYPE_CLASS_TEXT).apply { setText(name) }
        val err = text(error ?: "", DANGER)
        val btn = button("연결", ACCENT)
        card.addView(label("주소")); card.addView(hostIn)
        card.addView(label("연결 코드")); card.addView(codeIn)
        card.addView(label("이 폰 이름 (상대에게 표시)")); card.addView(nameIn)
        card.addView(btn); card.addView(err)
        root.addView(card)

        btn.setOnClickListener {
            val h = hostIn.text.toString()
            val code = codeIn.text.toString().filter { it.isDigit() }
            val n = nameIn.text.toString().ifBlank { Build.MODEL }
            if (h.isBlank()) { err.text = "주소를 입력하세요."; err.visibility = View.VISIBLE; return@setOnClickListener }
            if (code.length != 6) { err.text = "6자리 코드를 입력하세요."; err.visibility = View.VISIBLE; return@setOnClickListener }
            val norm = Prefs.normalizeHost(h)
            btn.isEnabled = false
            btn.text = "연결 중…"
            Net.pair(norm, code, n) { token, peer, error ->
                runOnUiThread {
                    if (token != null) {
                        if (pc) Prefs.save(this, norm, token)
                        else Targets.add(this, peer ?: norm.substringBefore(':'), norm, token)
                        page = Page.HOME
                        render()
                    } else {
                        root.removeAllViews()
                        renderAdd(pc, error, h, n)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 동작

    private fun openRemote(url: String) {
        startActivity(Intent(this, ControlActivity::class.java).putExtra(ControlActivity.EXTRA_URL, url))
    }

    private fun startShare() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return  // 결과를 받은 뒤 계속
        }
        requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    private fun stopShare() {
        stopService(Intent(this, ShareService::class.java))
    }

    private fun stopShareIfIdle() {
        if (ShareService.running && ShareService.watchers == 0) stopShare()
    }

    private fun openAccessibility() {
        AlertDialog.Builder(this)
            .setTitle("원격 조작 허용하기")
            .setMessage("설정 화면에서 '설치된 앱'(또는 '설치된 서비스') → 'Watch-Video 원격 조작'을 찾아 켜주세요.\n\n" +
                "이 권한은 연결을 허용한 기기가 이 폰을 탭·스와이프·글자 입력할 때만 사용돼요.")
            .setPositiveButton("설정 열기") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun confirm(msg: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton("확인") { _, _ -> yes() }
            .setNegativeButton("취소", null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) requestCapture()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE || resultCode != RESULT_OK || data == null) return
        startForegroundService(Intent(this, ShareService::class.java)
            .putExtra(ShareService.EXTRA_CODE, resultCode)
            .putExtra(ShareService.EXTRA_DATA, data))
    }

    // ------------------------------------------------------------ 뷰 도우미

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun weightLp() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun title(s: String) = TextView(this).apply {
        text = s; setTextColor(FG); textSize = 26f; typeface = Typeface.DEFAULT_BOLD; layoutParams = lp()
    }

    private fun heading(s: String) = TextView(this).apply {
        text = s; setTextColor(FG); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; layoutParams = lp()
    }

    private fun text(s: String, color: Int) = TextView(this).apply {
        text = s; setTextColor(color); textSize = 14f; layoutParams = lp(8)
        visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun label(s: String) = TextView(this).apply {
        text = s; setTextColor(MUTED); textSize = 13f; layoutParams = lp(14)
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
        background = rounded(FIELD, 10, LINE)
        setPadding(dp(12), dp(10), dp(12), dp(10)); textSize = 16f
        layoutParams = lp(4)
    }

    private fun button(s: String, color: Int) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 16f
        setTextColor(if (color == ACCENT) Color.WHITE else FG)
        background = rounded(color, 12, if (color == ACCENT || color == BG) null else LINE)
        minHeight = dp(50)
        layoutParams = lp(12)
    }

    private fun statusRow(name: String, value: String, color: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = lp(10)
        addView(TextView(this@MainActivity).apply {
            text = name; setTextColor(MUTED); textSize = 14f; layoutParams = weightLp()
        })
        addView(TextView(this@MainActivity).apply {
            text = "●  $value"; setTextColor(color); textSize = 14f; gravity = Gravity.END
        })
    }

    private fun deviceRow(icon: String, name: String, sub: String?, onOpen: (() -> Unit)?, onDelete: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = lp(10)
            background = rounded(FIELD, 12)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            addView(TextView(this@MainActivity).apply { text = icon; textSize = 22f; setPadding(0, 0, dp(10), 0) })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = weightLp()
                addView(TextView(this@MainActivity).apply { text = name; setTextColor(FG); textSize = 16f; typeface = Typeface.DEFAULT_BOLD })
                if (sub != null) addView(TextView(this@MainActivity).apply { text = sub; setTextColor(MUTED); textSize = 13f })
            })
            if (onOpen != null) {
                addView(Button(this@MainActivity).apply {
                    text = "열기"; isAllCaps = false; setTextColor(Color.WHITE); textSize = 15f
                    background = rounded(ACCENT, 10); minHeight = dp(40); minWidth = dp(64)
                    setOnClickListener { onOpen() }
                })
            }
            addView(Button(this@MainActivity).apply {
                text = "✕"; setTextColor(MUTED); textSize = 15f
                background = rounded(FIELD, 10); minHeight = dp(40); minWidth = dp(44)
                setOnClickListener { onDelete() }
            })
        }
}
