package com.example.feishured

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 飞书红包自动领取：
 * 仅当「收到新红包通知」后进入武装窗口，才查找并点击红包卡片与弹窗「開」按钮。
 * 只有 com.ss.android.lark 界面会被操作。
 */
class RedPacketAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var state = State.IDLE
    private var lastActionAt = 0L
    private var lastDumpAt = 0L
    private var resetTask: Runnable? = null
    /** 已经尝试过的卡片指纹 → 时间，避免反复点同一张（含已领完） */
    private val tried = HashMap<String, Long>()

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
        if (System.currentTimeMillis() - lastActionAt < 500) return
        if (event.packageName?.toString() != "com.ss.android.lark") return

        val roots = allRoots()
        if (roots.isEmpty()) return

        // 调试：每 5 秒打一次当前界面里的可点击文本
        if (System.currentTimeMillis() - lastDumpAt > 5000) {
            lastDumpAt = System.currentTimeMillis()
            roots.forEachIndexed { idx, r -> dumpClickable(r, idx) }
        }

        // 记录已领完/已领取卡片指纹，避免日后被当新包重复扫描
        roots.forEach { r ->
            findNode(r) { isClaimedCard(it) }?.let { markTried(fingerprint(it)) }
        }

        // 必须有新红包通知才行动；避免刚建的空群/含「红包」字样的普通文本被乱点
        if (!RPState.isArmed(8000)) {
            if (state != State.IDLE) {
                RPLog.d(this, "无新红包通知，复位（不扫描普通界面）")
                reset()
            }
            return
        }

        when (state) {
            State.IDLE -> {
                val hit = roots.firstNotNullOfOrNull { r ->
                    findNode(r) { isRedPacketBubble(it) && !alreadyTried(it) }?.let { clickableParent(it) }
                        ?.takeIf { isCardShape(it) }
                }
                if (hit != null) {
                    val fp = fingerprint(hit)
                    RPLog.d(this, "发现未领取红包气泡: ${textOf(hit)} bounds=${boundsOf(hit)} fp=$fp")
                    markTried(fp)
                    if (click(hit)) {
                        state = State.CHAT_OPENED
                        lastActionAt = System.currentTimeMillis()
                        scheduleReset(6000)
                    }
                }
            }
            State.CHAT_OPENED -> {
                // 先查所有窗口里有没有「领取/拆开/開」可点击文字节点
                val btn = roots.firstNotNullOfOrNull { r -> findNode(r) { isClaimButton(it) } }
                if (btn != null) {
                    RPLog.d(this, "点击领取/開按钮: ${textOf(btn)} bounds=${boundsOf(btn)}")
                    if (click(btn)) {
                        state = State.PACKET_OPENED
                        lastActionAt = System.currentTimeMillis()
                        scheduleReset(4000)
                    }
                    return
                }
                // 如果界面出现「已领完/手慢了」，结束本轮
                if (roots.any { hasText(it, "已领完|已被领完|手慢了|已过期") }) {
                    RPLog.d(this, "红包已被领完/过期")
                    reset()
                    return
                }
                // 弹窗已出但「開」无文字节点：点弹窗里最合适的可点击自绘节点
                val big = roots.firstNotNullOfOrNull { r -> findLargestClickable(r) }
                if (big != null) {
                    val rb = boundsOf(big)
                    RPLog.d(this, "点击弹窗自绘区域 bounds=$rb")
                    if (click(big)) {
                        state = State.PACKET_OPENED
                        lastActionAt = System.currentTimeMillis()
                        scheduleReset(4000)
                    }
                }
            }
            State.PACKET_OPENED -> {
                if (roots.any { hasText(it, "已领取|领取成功|恭喜|已存入|钱包|手气") }) {
                    RPLog.d(this, "领取成功/已查看结果")
                    reset()
                }
            }
        }
    }

    /** 收集当前所有飞书窗口的 root（含弹窗独立 Window） */
    private fun allRoots(): List<AccessibilityNodeInfo> {
        val list = ArrayList<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { list.add(it) }
        runCatching {
            windows.forEach { w: AccessibilityWindowInfo ->
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    w.root?.let { r ->
                        if (list.none { it == r }) list.add(r)
                    }
                }
            }
        }
        return list
    }

    /** 递归查找满足条件的节点 */
    private fun findNode(
        node: AccessibilityNodeInfo?,
        depth: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 30) return null
        if (predicate(node) && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            findNode(node.getChild(i), depth + 1, predicate)?.let { return it }
        }
        return null
    }

    /** 找弹窗里面积最大的可点击自绘节点（通常就是「開」按钮或卡片本体） */
    private fun findLargestClickable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        fun walk(n: AccessibilityNodeInfo?, d: Int = 0) {
            if (n == null || d > 30) return
            if (n.isClickable && n.isEnabled) {
                val r = Rect(); n.getBoundsInScreen(r)
                val area = r.width() * r.height()
                if (area > bestArea && r.width() <= 400 && r.height() <= 400) {
                    bestArea = area; best = n
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(node)
        return best
    }

    private fun hasText(node: AccessibilityNodeInfo?, regex: String): Boolean {
        val r = Regex(regex)
        return findNode(node, predicate = { r.containsMatchIn(textOf(it)) }) != null
    }

    private fun textOf(n: AccessibilityNodeInfo): String {
        return listOf(n.text?.toString(), n.contentDescription?.toString())
            .filterNotNull().joinToString(" ")
    }

    private fun boundsOf(n: AccessibilityNodeInfo): Rect {
        val r = Rect(); n.getBoundsInScreen(r); return r
    }

    /** 未领取红包气泡：必须是红包卡片文案，排除菜单/规则/功能词与已领状态 */
    private val BUBBLE_HIT = Regex("拼手气红包|普通红包|恭喜发财|步步高升|大吉大利|领红包|拆红包|红包已到账|红包")
    private val BUBBLE_EXCLUDE = Regex(
        "已领完|已领取|领取了|手慢了|已过期|统计|记录|看看大家的手气|来自[:：]|" +
                "发红包|红包规则|红包设置|红包封面|红包记录|群红包|红包助手|" +
                "设置|消息|聊天|搜索|新建|创建|加号|更多|菜单|群聊|会话|通知|" +
                "恭喜发财，步步高升的红包已|你发出|我发出|自己发出"
    )

    private fun isRedPacketBubble(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n).trim()
        return BUBBLE_HIT.containsMatchIn(t) && !BUBBLE_EXCLUDE.containsMatchIn(t)
    }

    /** 红包卡片外形：占屏宽 55% 以上、高度 80~300px 的横向卡片，排除小按钮/单行文本 */
    private fun isCardShape(n: AccessibilityNodeInfo): Boolean {
        val r = boundsOf(n)
        val p = displaySize()
        return r.width() >= p.x * 0.55f && r.height() in 80..300
    }

    /** 屏幕尺寸（兼容刘海屏/全面屏） */
    private fun displaySize(): android.graphics.Point {
        val p = android.graphics.Point()
        val wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getSize(p)
        if (p.x <= 0 || p.y <= 0) {
            val m = resources.displayMetrics
            p.x = m.widthPixels; p.y = m.heightPixels
        }
        return p
    }

    /** 已领完的卡片：记录指纹防止将来被误判为新包 */
    private fun isClaimedCard(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n)
        return Regex("已领完|已领取|领取了|手慢了|已过期").containsMatchIn(t) &&
                Regex("红包|拼手气|恭喜发财|步步高升|大吉大利").containsMatchIn(t)
    }

    /** 卡片指纹：文本 + 大致坐标（同一张卡片滚动后坐标变化，但文本固定） */
    private fun fingerprint(n: AccessibilityNodeInfo): String {
        val r = boundsOf(n)
        return "${textOf(n).trim().take(80)}@${r.left / 40},${r.top / 40}"
    }

    private fun alreadyTried(n: AccessibilityNodeInfo): Boolean {
        val t = tried[fingerprint(n)] ?: return false
        return System.currentTimeMillis() - t < 24 * 60 * 60 * 1000L
    }

    private fun markTried(fp: String) {
        tried[fp] = System.currentTimeMillis()
        if (tried.size > 200) {
            val cut = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            tried.entries.removeIf { it.value < cut }
        }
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
    private fun dumpClickable(root: AccessibilityNodeInfo, idx: Int) {
        val items = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int = 0) {
            if (n == null || d > 18 || items.size >= 40) return
            val t = textOf(n).trim()
            if (t.isNotEmpty() && n.isClickable) items.add(t.take(60))
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root)
        if (items.isNotEmpty()) RPLog.d(this, "[UI-$idx] ${items.joinToString(" / ")}")
    }

    /** 领取/開按钮特征：文本短且含领取动作，或单字「開/开」 */
    private fun isClaimButton(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n).trim()
        return n.isClickable && t.length <= 12 &&
                Regex("领取|拆开|拆红包|抢红包|打开红包|^\\s*[开開]\\s*$").containsMatchIn(t)
    }

    /** 在指定屏幕坐标模拟一次真实手指点击（含按压时长） */
    private fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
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

    /** shell input tap 兜底：部分飞书自绘 View 屏蔽无障碍手势，但认真实输入事件 */
    private fun shellTap(x: Int, y: Int): Boolean {
        return runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("input", "tap", x.toString(), y.toString()))
            val code = p.waitFor()
            RPLog.d(this, "shell input tap ($x,$y) exit=$code")
            code == 0
        }.getOrDefault(false)
    }

    /** 优先 ACTION_CLICK，再手势，最后 shell input tap 三重兜底 */
    private fun click(n: AccessibilityNodeInfo): Boolean {
        val r = boundsOf(n)
        val actionOk = runCatching { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        RPLog.d(this, "ACTION_CLICK=$actionOk bounds=$r")
        if (r.width() > 0 && r.height() > 0) {
            val cx = r.centerX().toFloat()
            val cy = r.centerY().toFloat()
            tapAt(cx, cy)
            handler.postDelayed({ shellTap(cx.toInt(), cy.toInt()) }, 220)
            return true
        }
        return actionOk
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
