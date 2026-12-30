package com.example.feishured

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 飞书红包自动领取：
 * 状态机 等待会话 → 点开红包 → 点「领取」→ 复位
 * 只作用于 com.ss.android.lark（飞书）界面
 */
class RedPacketAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var state = State.IDLE
    private var lastActionAt = 0L
    private var lastDumpAt = 0L
    private var resetTask: Runnable? = null

    private enum class State { IDLE, CHAT_OPENED, PACKET_OPENED }

    override fun onServiceConnected() {
        // 在 XML 配置的基础上增量修改，保留 canPerformGestures 等能力声明
        val s: AccessibilityServiceInfo = serviceInfo
        s.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
        s.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        s.flags = s.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        s.packageNames = arrayOf("com.ss.android.lark", "com.lark.desktop")
        s.notificationTimeout = 80
        serviceInfo = s
        RPLog.d(this, "无障碍服务已启动, canPerformGestures=${(s.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // 冷却：防止连续误触
        if (System.currentTimeMillis() - lastActionAt < 600) return
        val root = rootInActiveWindow ?: return
        if (event.packageName?.toString() != "com.ss.android.lark") return

        // 调试：每 5 秒打一次当前界面里的可点击文本，便于核对红包卡片真实文案
        if (System.currentTimeMillis() - lastDumpAt > 5000) {
            lastDumpAt = System.currentTimeMillis()
            dumpClickable(root)
        }

        when (state) {
            State.IDLE -> {
                // 会话里出现红包气泡/恭喜发财等祝福语卡片 → 找到可点击父节点点它
                val pkt = findNode(root) { isRedPacketBubble(it) }?.let { clickableParent(it) }
                if (pkt != null) {
                    RPLog.d(this, "发现红包气泡: ${textOf(pkt)}")
                    if (click(pkt)) {
                        state = State.CHAT_OPENED
                        lastActionAt = System.currentTimeMillis()
                        scheduleReset(4000)
                    }
                }
            }
            State.CHAT_OPENED -> {
                // 红包详情弹窗里的「领取 / 拆红包 / 开」按钮
                val btn = findNode(root) { isClaimButton(it) }
                if (btn != null) {
                    RPLog.d(this, "点击领取按钮: ${textOf(btn)}")
                    if (click(btn)) {
                        state = State.PACKET_OPENED
                        lastActionAt = System.currentTimeMillis()
                        scheduleReset(3500)
                    }
                } else if (hasText(root, "已领完|已被领完|手慢了|过期")) {
                    RPLog.d(this, "红包已被领完/过期")
                    reset()
                } else if (hasText(root, "看看大家的手气|来自[:：]|恭喜发财|步步高升")) {
                    // 红包详情弹窗已弹出：飞书「開」是纯自绘圆按钮，节点无文字。
                    // 按截图量出的比例（屏高约 65%）连点几个候选坐标，兼容不同状态栏/导航条高度。
                    RPLog.d(this, "已进入红包详情弹窗，坐标连点「開」按钮")
                    tapOpenButtonSequence()
                    state = State.PACKET_OPENED
                    lastActionAt = System.currentTimeMillis()
                    scheduleReset(4000)
                }
            }
            State.PACKET_OPENED -> {
                // 领取结果页出现后复位，准备下一个
                if (hasText(root, "已领取|领取成功|恭喜|已存入|钱包")) {
                    RPLog.d(this, "领取成功")
                    reset()
                }
            }
        }
    }

    /** 递归查找满足条件的节点 */
    private fun findNode(
        node: AccessibilityNodeInfo?,
        depth: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        if (predicate(node) && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            findNode(node.getChild(i), depth + 1, predicate)?.let { return it }
        }
        return null
    }

    private fun hasText(node: AccessibilityNodeInfo?, regex: String): Boolean {
        val r = Regex(regex)
        return findNode(node, predicate = { r.containsMatchIn(textOf(it)) }) != null
    }

    private fun textOf(n: AccessibilityNodeInfo): String {
        return listOf(n.text?.toString(), n.contentDescription?.toString())
            .filterNotNull().joinToString(" ")
    }

    /** 红包气泡特征：含「红包」或常见拼手气祝福语，排除已领取/自己发出 */
    private val BUBBLE_HIT = Regex("红包|拼手气|恭喜发财|步步高升|大吉大利|恭喜发财，步步高升")
    private val BUBBLE_EXCLUDE = Regex("已领完|已领取|领取了|手慢了|已过期|你发|我发|统计|记录")

    private fun isRedPacketBubble(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n)
        return BUBBLE_HIT.containsMatchIn(t) && !BUBBLE_EXCLUDE.containsMatchIn(t)
    }

    /** 从匹配节点向上找最近的可点击父容器 */
    private fun clickableParent(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = n
        repeat(6) {
            if (cur == null) return null
            if (cur.isClickable && cur.isEnabled) return cur
            cur = cur.parent
        }
        return null
    }

    /** 调试输出当前界面可点击文本 */
    private fun dumpClickable(root: AccessibilityNodeInfo) {
        val items = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int = 0) {
            if (n == null || d > 18 || items.size >= 40) return
            val t = textOf(n).trim()
            if (t.isNotEmpty() && n.isClickable) items.add(t.take(60))
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root)
        if (items.isNotEmpty()) RPLog.d(this, "[UI] ${items.joinToString(" / ")}")
    }

    /** 领取按钮特征：文本短且含领取动作 */
    private fun isClaimButton(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n).trim()
        return n.isClickable && t.length <= 12 &&
                Regex("领取|拆开|拆红包|抢红包|打开红包|^\\s*开\\s*$").containsMatchIn(t)
    }

    /** 按截图比例连点红包详情弹窗中央的圆形「開」按钮 */
    private fun tapOpenButtonSequence() {
        val p = displaySize()
        val x = p.x * 0.5f
        val ratios = floatArrayOf(0.65f, 0.66f, 0.64f, 0.67f)
        ratios.forEachIndexed { idx, r ->
            handler.postDelayed({
                RPLog.d(this, "坐标点「開」#${idx + 1} (${x.toInt()},${(p.y * r).toInt()})")
                tapAt(x, p.y * r)
            }, idx * 260L)
        }
    }

    /** 屏幕尺寸（兼容刘海屏/全面屏） */
    private fun displaySize(): Point {
        val p = Point()
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getSize(p)
        if (p.x <= 0 || p.y <= 0) {
            val m = resources.displayMetrics
            p.x = m.widthPixels
            p.y = m.heightPixels
        }
        return p
    }

    /** 在指定屏幕坐标模拟一次真实手指点击 */
    private fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 90))
            .build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                RPLog.d(this@RedPacketAccessibilityService, "手势点击完成 ($x,$y)")
            }
            override fun onCancelled(g: GestureDescription?) {
                RPLog.d(this@RedPacketAccessibilityService, "手势点击被取消 ($x,$y)")
            }
        }, handler)
        if (ok) RPLog.d(this, "已发送手势点击 ($x,$y)") else RPLog.d(this, "手势派发失败 ($x,$y)")
        return ok
    }

    /** 模拟真实手指点击节点中心——飞书自绘卡片必须走手势，ACTION_CLICK 常常无效 */
    private fun click(n: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        n.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            val cx = r.centerX().toFloat()
            val cy = r.centerY().toFloat()
            if (tapAt(cx, cy)) {
                RPLog.d(this, "节点手势点击 bounds=$r")
                return true
            }
            RPLog.d(this, "手势失败，回退 ACTION_CLICK")
        }
        return runCatching { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
    }

    private fun scheduleReset(delay: Long) {
        resetTask?.let { handler.removeCallbacks(it) }
        val task = Runnable { reset() }
        resetTask = task
        handler.postDelayed(task, delay)
    }

    private fun reset() {
        state = State.IDLE
        resetTask?.let { handler.removeCallbacks(it) }
    }

    override fun onInterrupt() { RPLog.d(this, "无障碍服务被中断") }
    override fun onDestroy() {
        reset()
        super.onDestroy()
    }
}
