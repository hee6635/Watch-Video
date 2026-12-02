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
import com.watchvideo.app.relay.PROXY_PORT
import com.watchvideo.app.relay.RELAY_PORT
import com.watchvideo.app.relay.RelayClient
import com.watchvideo.app.relay.RelayHost
import com.watchvideo.app.relay.Tls
import com.watchvideo.app.relay.Upnp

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
        private const val GREEN = 0xFF2E9E5B.toInt()
        private const val OK = 0xFF4CC477.toInt()
        private const val WARN = 0xFFF0A020.toInt()
        private const val DANGER = 0xFFFF6B6B.toInt()
    }

    private enum class Page { HOME, ADD_PC, ADD_PHONE, ADD_RELAY, EDIT_SHORTCUT }

    private var editingShortcut: String? = null

    private var relayHosts: List<RelayHost>? = null
    private var relayHostsError: String? = null

    private lateinit var root: LinearLayout
    private var page = Page.HOME
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (page == Page.HOME && (HostAuth.status().first != null ||
                    RelayService.instance?.core?.pairingStatus()?.first != null)) render()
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
        RelayService.statusListener = { if (page == Page.HOME) render() }
        ticker.post(tick)
        render()
        loadRelayHosts()
    }

    override fun onPause() {
        ShareService.statusListener = null
        RelayService.statusListener = null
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
            Page.ADD_RELAY -> renderAddRelay()
            Page.EDIT_SHORTCUT -> renderEditShortcut()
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
            val pcName = Prefs.pcName(this)
            c1.addView(deviceRow("🖥", pcName, pcHost,
                onOpen = { openRemote("http://$pcHost/#token=${Prefs.token(this)}") },
                onDelete = {
                    confirm("PC 연결 정보를 지울까요?\n(PC 관리 페이지에서도 이 폰을 해제해주세요)") {
                        Prefs.clear(this); stopShareIfIdle(); render()
                    }
                },
                onRename = { renameDialog(pcName) { Prefs.setPcName(this, it); render() } }))
        }
        for (t in targets) {
            c1.addView(deviceRow(if (t.kind == "pc") "🖥" else "📱", t.name, t.host,
                onOpen = { openRemote("http://${t.host}/#token=${t.token}") },
                onDelete = { confirm("'${t.name}' 연결 정보를 지울까요?") { Targets.remove(this, t.id); render() } },
                onRename = { renameDialog(t.name) { Targets.rename(this, t.id, it); render() } }))
        }
        if (pcHost != null || targets.isNotEmpty()) c1.addView(text("이름을 누르면 별명을 바꿀 수 있어요.", MUTED))
        val addRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(14) }
        addRow.addView(button("+ 다른 폰 추가", ACCENT).apply {
            layoutParams = weightLp(); setOnClickListener { page = Page.ADD_PHONE; render() }
        })
        addRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        addRow.addView(button("+ PC 추가", FIELD).apply {
            layoutParams = weightLp(); setOnClickListener { page = Page.ADD_PC; render() }
        })
        c1.addView(addRow)
        root.addView(c1)

        // ---- 1-1. 바로가기 (Home Assistant 등)
        val cs = card()
        cs.addView(heading("바로가기"))
        val shortcuts = Shortcuts.list(this)
        if (shortcuts.isEmpty()) {
            cs.addView(text("Home Assistant 처럼 집 안 웹 화면을 버튼 하나로 열 수 있어요.", MUTED))
        }
        for (sc in shortcuts) {
            val sub = buildString {
                append(sc.homeUrl.removePrefix("http://").removePrefix("https://"))
                if (sc.awayUrl.isNotBlank()) append("  ·  밖: ").append(sc.awayUrl.removePrefix("http://").removePrefix("https://"))
            }
            cs.addView(deviceRow(if (sc.pkg == Shortcuts.HA_PACKAGE) "🏠" else "🔗", sc.name, sub,
                onOpen = { openShortcut(sc) },
                onDelete = { confirm("'${sc.name}' 바로가기를 지울까요?") { Shortcuts.remove(this, sc.id); render() } },
                onRename = { editingShortcut = sc.id; page = Page.EDIT_SHORTCUT; render() },
                openColor = GREEN))
        }
        if (shortcuts.isNotEmpty()) cs.addView(text("이름을 누르면 이름·주소를 바꿀 수 있어요.", MUTED))
        cs.addView(button("+ 바로가기 추가", FIELD).apply {
            setOnClickListener { editingShortcut = null; page = Page.EDIT_SHORTCUT; render() }
        })
        root.addView(cs)

        // ---- 1-2. 집 밖에서 연결 (중계 서버 경유)
        val relayCfg = RelayPrefs.config(this)
        val c3 = card()
        c3.addView(heading("집 밖에서 연결"))
        if (relayCfg == null) {
            c3.addView(text("집에 둔 중계 서버 폰(S21 등)에 이 폰을 등록하면, 밖에서도 내 PC와 폰에 접속할 수 있어요.", MUTED))
            c3.addView(button("중계 서버 등록", FIELD).apply { setOnClickListener { page = Page.ADD_RELAY; render() } })
        } else {
            c3.addView(text("중계 서버: ${relayCfg.url.removePrefix("wss://")}  ·  지문 ${Tls.shortFp(relayCfg.fp)}", MUTED))
            val hosts = relayHosts?.filter { it.id != RelayPrefs.selfId(this) }
            when {
                relayHostsError != null -> c3.addView(text(relayHostsError!!, DANGER))
                hosts == null -> c3.addView(text("기기 목록 불러오는 중…", MUTED))
                hosts.isEmpty() -> c3.addView(text("지금 중계 서버에 연결된 기기가 없어요. PC 프로그램이 켜져 있는지, 폰은 '화면 공유'가 켜져 있는지 확인하세요.", MUTED))
                else -> hosts.forEach { h ->
                    c3.addView(deviceRow(if (h.kind == "pc") "🖥" else "📱", h.name, "중계 서버 경유",
                        onOpen = { openRelay(h) }, onDelete = null))
                }
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(12) }
            row.addView(button("새로고침", FIELD).apply {
                layoutParams = weightLp(); setOnClickListener { relayHosts = null; relayHostsError = null; render(); loadRelayHosts() }
            })
            row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            row.addView(button("등록 해제", FIELD).apply {
                layoutParams = weightLp(); setTextColor(DANGER)
                setOnClickListener {
                    confirm("중계 서버 등록을 해제할까요?") {
                        RelayPrefs.setConfig(this@MainActivity, null); relayHosts = null
                        ShareService.instance?.restartRelayLink(); render()
                    }
                }
            })
            c3.addView(row)
        }
        root.addView(c3)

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
        if (running && relayCfg != null) {
            c2.addView(statusRow("집 밖에서 보기", if (ShareService.relayConnected) "가능 (중계 서버 연결됨)" else "중계 서버 연결 중…",
                if (ShareService.relayConnected) OK else WARN))
            ShareService.relayError?.let { c2.addView(text(it, DANGER)) }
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

        renderRelayServer()
    }

    // ------------------------------------------------------------ 이 폰을 중계 서버로 (S21)

    private fun renderRelayServer() {
        val c = card()
        c.addView(heading("이 폰을 중계 서버로 쓰기"))
        val rs = RelayService.instance
        if (rs == null) {
            c.addView(text("집에 남는 폰이 있다면 집 와이파이에 연결해 두고 이걸 켜두세요. 밖에 있는 내 폰이 이 폰을 거쳐 집의 PC나 다른 폰에 접속할 수 있어요.\n" +
                "공유기에서 포트포워딩(TCP $RELAY_PORT)을 한 번 설정해야 해요.", MUTED))
            c.addView(button("중계 서버 시작", FIELD).apply {
                setOnClickListener { RelayService.start(this@MainActivity); ticker.postDelayed({ render() }, 800) }
            })
            root.addView(c)
            return
        }
        val core = rs.core
        c.addView(statusRow("상태", when {
            RelayService.error != null -> "오류"
            core == null -> "시작하는 중…"
            else -> "실행 중"
        }, if (core != null) OK else WARN))
        RelayService.error?.let { c.addView(text(it, DANGER)) }
        if (core != null) {
            val hosts = core.hostList()
            c.addView(statusRow("대기 중인 기기", if (hosts.isEmpty()) "없음" else hosts.joinToString(", ") { it.name }, if (hosts.isEmpty()) MUTED else OK))
            // ---- 공유기 자동 설정 결과
            c.addView(label("밖에서 접속할 주소"))
            when (val u = RelayService.upnp) {
                null -> c.addView(text(if (RelayService.upnpBusy) "공유기 자동 설정 중…" else "확인 중…", MUTED))
                is Upnp.Result.Ok -> if (u.publicReachable && u.externalIp != null) {
                    c.addView(TextView(this).apply {
                        text = u.externalIp; setTextColor(OK); textSize = 26f
                        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); setTextIsSelectable(true); layoutParams = lp(4)
                    })
                    c.addView(text("✓ 공유기 포트가 자동으로 열렸어요. 밖에서 쓸 기기에 이 주소를 입력하세요.\n" +
                        "(집 인터넷 주소는 가끔 바뀔 수 있어요. 바뀌면 여기에 새 주소가 표시돼요)", MUTED))
                } else {
                    c.addView(text("공유기 포트는 열었지만, 집 공유기 바깥 주소(${u.externalIp ?: "알 수 없음"})가 인터넷 공인 주소가 아니에요.\n" +
                        "통신사 모뎀/공유기 아래에 공유기가 한 번 더 있거나(이중 공유기), 통신사가 주소를 공유하는 경우예요. " +
                        "윗단 모뎀을 브리지 모드로 바꾸거나 그 공유기에서도 포트포워딩이 필요해요.", WARN))
                }
                is Upnp.Result.Failed -> c.addView(text(u.reason, WARN))
            }
            if (RelayService.upnp !is Upnp.Result.Ok || (RelayService.upnp as Upnp.Result.Ok).publicReachable.not()) {
                c.addView(button(if (RelayService.upnpBusy) "설정 중…" else "공유기 자동 설정 다시 시도", FIELD).apply {
                    isEnabled = !RelayService.upnpBusy
                    setOnClickListener { rs.retryUpnp() }
                })
            }
            c.addView(label("이 폰 내부 주소 (직접 포트포워딩할 때만 필요)"))
            c.addView(TextView(this).apply {
                text = NetUtil.localAddresses().firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") }?.let { "$it : $RELAY_PORT" }
                    ?: "와이파이에 연결해주세요"
                setTextColor(FG); textSize = 18f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true); layoutParams = lp(4)
            })
            c.addView(label("인증서 지문 (기기 등록할 때 표시되는 지문과 같은지 확인)"))
            c.addView(TextView(this).apply {
                text = Tls.shortFp(rs.fingerprint); setTextColor(FG); textSize = 16f; typeface = Typeface.MONOSPACE; layoutParams = lp(4)
            })
            val (code, left) = core.pairingStatus()
            if (code != null) {
                c.addView(label("기기 등록 코드 · ${left / 60}:${"%02d".format(left % 60)} 남음"))
                c.addView(TextView(this).apply {
                    text = code.chunked(3).joinToString(" ")
                    setTextColor(FG); textSize = 40f; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    letterSpacing = 0.15f; layoutParams = lp(2)
                })
                c.addView(button("코드 취소", FIELD).apply { setOnClickListener { core.stopPairing(); render() } })
            } else {
                c.addView(button("기기 등록 코드 만들기", ACCENT).apply { setOnClickListener { core.startPairing(); render() } })
            }
        }
        val devices = rs.store.devices()
        if (devices.isNotEmpty()) {
            c.addView(label("등록된 기기"))
            for ((id, name) in devices) {
                c.addView(deviceRow("🔑", name, null, onOpen = null, onDelete = {
                    confirm("'$name' 등록을 해제할까요? 다음 연결부터 막혀요.") { rs.store.remove(id); render() }
                }))
            }
        }
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            c.addView(button("절전 예외로 설정 (꺼지지 않게)", ACCENT).apply {
                setOnClickListener {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
                    }
                }
            })
        }
        c.addView(text(
            "다른 기기(PC 관리 페이지, 폰 앱 '집 밖에서 연결')에서 위 '밖에서 접속할 주소'와 등록 코드를 입력하세요.\n" +
                "재부팅해도 자동으로 다시 켜지고, 공유기 설정도 다시 해요.", MUTED))
        c.addView(button("중계 서버 중지", FIELD).apply {
            setTextColor(DANGER)
            setOnClickListener { confirm("중계 서버를 끌까요? 밖에서 접속할 수 없게 돼요.") { RelayService.stop(this@MainActivity); ticker.postDelayed({ render() }, 500) } }
        })
        root.addView(c)
    }

    // ------------------------------------------------------------ 중계 서버 등록 (이 폰을 클라이언트로)

    private fun renderAddRelay(error: String? = null, address: String = "") {
        root.addView(button("← 뒤로", BG).apply {
            setTextColor(MUTED); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { page = Page.HOME; render() }
        })
        root.addView(title("중계 서버 등록"))
        root.addView(text("집에 둔 중계 서버 폰의 앱 → '이 폰을 중계 서버로 쓰기' → '기기 등록 코드 만들기'를 누르면 코드가 나와요.\n" +
            "주소는 공유기 DDNS 주소(예: 내이름.iptime.org)를 입력하세요. 집 안에서는 중계 서버 폰의 내부 주소도 돼요.", MUTED))
        val card = card()
        val addrIn = input("중계 서버 주소", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply { setText(address) }
        val codeIn = input("등록 코드 6자리", InputType.TYPE_CLASS_NUMBER)
        val err = text(error ?: "", DANGER)
        val btn = button("등록", ACCENT)
        card.addView(label("주소")); card.addView(addrIn)
        card.addView(label("등록 코드")); card.addView(codeIn)
        card.addView(btn); card.addView(err)
        root.addView(card)
        btn.setOnClickListener {
            val a = addrIn.text.toString()
            val code = codeIn.text.toString().filter { it.isDigit() }
            if (a.isBlank() || code.length != 6) {
                err.text = "주소와 6자리 코드를 입력하세요."; err.visibility = View.VISIBLE; return@setOnClickListener
            }
            btn.isEnabled = false; btn.text = "등록 중…"
            RelayClient.pair(a, code, Build.MODEL) { cfg, e ->
                runOnUiThread {
                    if (cfg != null) {
                        RelayPrefs.setConfig(this, cfg)
                        ShareService.instance?.restartRelayLink()
                        AlertDialog.Builder(this)
                            .setMessage("등록됐어요.\n중계 서버 인증서 지문: ${Tls.shortFp(cfg.fp)}\n(중계 서버 폰 화면에 보이는 지문과 같은지 확인하세요)")
                            .setPositiveButton("확인", null).show()
                        page = Page.HOME; relayHosts = null; render(); loadRelayHosts()
                    } else {
                        root.removeAllViews(); renderAddRelay(e, a)
                    }
                }
            }
        }
    }

    private fun loadRelayHosts() {
        val cfg = RelayPrefs.config(this) ?: return
        RelayClient.list(cfg) { hosts, err ->
            runOnUiThread {
                relayHosts = hosts ?: emptyList()
                relayHostsError = err
                if (page == Page.HOME) render()
            }
        }
    }

    private fun openRelay(h: RelayHost) {
        if (!ProxyHolder.ensure(this)) {
            AlertDialog.Builder(this).setMessage("내부 연결을 열지 못했어요. 앱을 다시 실행해주세요.").setPositiveButton("확인", null).show()
            return
        }
        openRemote("http://127.0.0.1:$PROXY_PORT/r/${h.kind}/${h.id}/")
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
                        when {
                            pc && !Prefs.isPaired(this) -> Prefs.save(this, norm, token)
                            pc -> Targets.add(this, peer ?: "PC (${norm.substringBefore(':')})", norm, token, kind = "pc")
                            else -> Targets.add(this, peer ?: norm.substringBefore(':'), norm, token)
                        }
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

    private fun renameDialog(current: String, onSave: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(current); setSelection(current.length); setSingleLine()
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        AlertDialog.Builder(this).setTitle("별명 바꾸기").setView(input)
            .setPositiveButton("저장") { _, _ -> input.text.toString().trim().take(40).takeIf { it.isNotEmpty() }?.let(onSave) }
            .setNegativeButton("취소", null)
            .show()
    }

    // ------------------------------------------------------------ 바로가기

    private fun renderEditShortcut() {
        val cur = Shortcuts.get(this, editingShortcut)
        root.addView(button("← 뒤로", BG).apply {
            setTextColor(MUTED); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { page = Page.HOME; render() }
        })
        root.addView(title(if (cur == null) "바로가기 추가" else "바로가기 수정"))
        root.addView(text("집 와이파이에서는 집 주소, 밖에서는 밖 주소(Tailscale 등)로 자동으로 열어요. " +
            "비밀번호는 저장하지 않아요 — 로그인은 열린 화면에서 직접 하세요.", MUTED))
        val card = card()
        val nameIn = input("버튼 이름", InputType.TYPE_CLASS_TEXT).apply { setText(cur?.name ?: "HA 열기") }
        val homeIn = input("집 주소 (예: http://192.168.50.243)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            .apply { setText(cur?.homeUrl ?: "http://192.168.50.243") }
        val awayIn = input("밖 주소 (선택, 예: http://100.x.x.x)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            .apply { setText(cur?.awayUrl ?: "") }
        val pkgIn = input("먼저 열 앱 패키지 (선택)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            .apply { setText(cur?.pkg ?: if (cur == null) Shortcuts.HA_PACKAGE else "") }
        val err = text("", DANGER)
        card.addView(label("이름")); card.addView(nameIn)
        card.addView(label("집 주소")); card.addView(homeIn)
        card.addView(label("밖 주소 (비워둬도 돼요)")); card.addView(awayIn)
        card.addView(label("이 앱이 폰에 있으면 그 앱으로 열기 (비우면 항상 앱 안 화면으로)")); card.addView(pkgIn)
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = lp(4) }
        presets.addView(button("Home Assistant 앱", FIELD).apply {
            layoutParams = weightLp(); textSize = 14f; setOnClickListener { pkgIn.setText(Shortcuts.HA_PACKAGE) }
        })
        presets.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        presets.addView(button("앱 안 쓰기", FIELD).apply {
            layoutParams = weightLp(); textSize = 14f; setOnClickListener { pkgIn.setText("") }
        })
        card.addView(presets)
        card.addView(button("저장", ACCENT).apply {
            setOnClickListener {
                val name = nameIn.text.toString().trim().take(40)
                val home = Shortcuts.normalizeUrl(homeIn.text.toString())
                val away = Shortcuts.normalizeUrl(awayIn.text.toString())
                if (name.isEmpty() || (home.isEmpty() && away.isEmpty())) {
                    err.text = "이름과 주소(집 또는 밖)를 입력하세요."; err.visibility = View.VISIBLE; return@setOnClickListener
                }
                Shortcuts.save(this@MainActivity, Shortcut(cur?.id ?: Shortcuts.newId(), name, home, away, pkgIn.text.toString().trim()))
                page = Page.HOME; render()
            }
        })
        card.addView(err)
        root.addView(card)
    }

    private fun openShortcut(sc: Shortcut) {
        // 1) 지정한 앱이 설치되어 있으면 그 앱
        if (sc.pkg.isNotBlank()) {
            packageManager.getLaunchIntentForPackage(sc.pkg)?.let {
                startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
        }
        // 2) 집 주소에 먼저 접속해 보고, 안 되면 밖 주소
        val candidates = listOf(sc.homeUrl, sc.awayUrl).filter { it.isNotBlank() }
        if (candidates.isEmpty()) return
        if (candidates.size == 1) { openWeb(candidates[0]); return }
        val wait = AlertDialog.Builder(this).setMessage("'${sc.name}' 연결 확인 중…").setCancelable(true).show()
        Thread {
            val url = candidates.firstOrNull { reachable(it) } ?: candidates.last()
            runOnUiThread {
                if (wait.isShowing) { wait.dismiss(); openWeb(url) }
            }
        }.start()
    }

    private fun reachable(url: String): Boolean = runCatching {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = 1500
        c.instanceFollowRedirects = false
        try { c.responseCode; true } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun openWeb(url: String) {
        startActivity(Intent(this, ControlActivity::class.java)
            .putExtra(ControlActivity.EXTRA_URL, url)
            .putExtra(ControlActivity.EXTRA_FULLSCREEN, false))
    }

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

    private fun deviceRow(
        icon: String, name: String, sub: String?, onOpen: (() -> Unit)?, onDelete: (() -> Unit)?,
        onRename: (() -> Unit)? = null, openColor: Int = ACCENT,
    ) =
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
                if (onRename != null) {
                    isClickable = true
                    setOnClickListener { onRename() }
                }
                addView(TextView(this@MainActivity).apply {
                    text = if (onRename != null) "$name  ✎" else name
                    setTextColor(FG); textSize = 16f; typeface = Typeface.DEFAULT_BOLD
                })
                if (sub != null) addView(TextView(this@MainActivity).apply { text = sub; setTextColor(MUTED); textSize = 13f })
            })
            if (onOpen != null) {
                addView(Button(this@MainActivity).apply {
                    text = "열기"; isAllCaps = false; setTextColor(Color.WHITE); textSize = 15f
                    background = rounded(openColor, 10); minHeight = dp(40); minWidth = dp(64)
                    setOnClickListener { onOpen() }
                })
            }
            if (onDelete != null) addView(Button(this@MainActivity).apply {
                text = "✕"; setTextColor(MUTED); textSize = 15f
                background = rounded(FIELD, 10); minHeight = dp(40); minWidth = dp(44)
                setOnClickListener { onDelete() }
            })
        }
}
