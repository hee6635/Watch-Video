package com.watchvideo.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min

/**
 * PC에서 보낸 입력(탭/스와이프/글자)을 폰에서 실행합니다.
 * 사용자가 설정 > 접근성에서 직접 켜야 동작합니다.
 */
class ControlAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ControlAccessibilityService? = null
            private set

        val isEnabled get() = instance != null
    }

    override fun onServiceConnected() {
        instance = this
        ShareService.notifyStatus()
    }

    override fun onDestroy() {
        instance = null
        ShareService.notifyStatus()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** 좌표는 0..1 정규화 값, w/h 는 실제 화면 픽셀 크기 */
    fun handle(m: JSONObject, w: Int, h: Int) {
        fun px(k: String) = (m.optDouble(k, 0.0).coerceIn(0.0, 1.0) * (w - 1)).toFloat()
        fun py(k: String) = (m.optDouble(k, 0.0).coerceIn(0.0, 1.0) * (h - 1)).toFloat()

        when (m.optString("type")) {
            "tap" -> stroke(px("x"), py("y"), px("x"), py("y"), 60)
            "longpress" -> stroke(px("x"), py("y"), px("x"), py("y"), 800)
            "swipe" -> stroke(px("x1"), py("y1"), px("x2"), py("y2"),
                m.optLong("ms", 300).coerceIn(60, 3000))
            "scroll" -> {
                // dy > 0 : 아래로 스크롤 → 손가락은 위로
                val dy = m.optDouble("dy", 0.0)
                if (dy == 0.0) return
                val dist = min(abs(dy) * 0.22 * h, 0.6 * h).toFloat()
                val x = px("x")
                var y1 = py("y")
                var y2 = if (dy > 0) y1 - dist else y1 + dist
                // 화면 밖으로 나가면 시작점을 옮김
                if (y2 < 1) { y1 += 1 - y2; y2 = 1f }
                if (y2 > h - 2) { y1 -= y2 - (h - 2); y2 = (h - 2).toFloat() }
                stroke(x, y1.coerceIn(1f, h - 2f), x, y2, 250)
            }
            "global" -> {
                val action = when (m.optString("action")) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
                    "power" -> GLOBAL_ACTION_POWER_DIALOG
                    "lock" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else null
                    else -> null
                }
                if (action != null) performGlobalAction(action)
            }
            "text" -> editText { cur, s, e -> Edit(cur.substring(0, s) + m.optString("text") + cur.substring(e), s + m.optString("text").length) }
            "key" -> when (m.optString("key")) {
                "backspace" -> editText { cur, s, e ->
                    when {
                        s != e -> Edit(cur.substring(0, s) + cur.substring(e), s)
                        s > 0 -> Edit(cur.substring(0, s - 1) + cur.substring(s), s - 1)
                        else -> null
                    }
                }
                "enter" -> pressEnter()
            }
        }
    }

    private fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private data class Edit(val text: String, val cursor: Int)

    private fun focusedInput(): AccessibilityNodeInfo? =
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    /** 포커스된 입력칸의 글자를 바꿉니다. (cur, selStart, selEnd) -> 새 글자 */
    private fun editText(op: (String, Int, Int) -> Edit?) {
        val node = focusedInput() ?: return
        val cur = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
        var s = node.textSelectionStart
        var e = node.textSelectionEnd
        if (s < 0 || s > cur.length) s = cur.length
        if (e < s || e > cur.length) e = s
        val edit = op(cur, s, e) ?: return
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edit.text)
        })
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, edit.cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, edit.cursor)
        })
    }

    private fun pressEnter() {
        val node = focusedInput() ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            val ok = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (ok) return
        }
        editText { cur, s, e -> Edit(cur.substring(0, s) + "\n" + cur.substring(e), s + 1) }
    }
}
