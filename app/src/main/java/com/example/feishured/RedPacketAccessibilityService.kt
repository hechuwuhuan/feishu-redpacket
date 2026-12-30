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
    private var lastDiagAt = 0L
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
        if (event.packageName?.toString() != "com.ss.android.lark") return

        // 消息到达即抢：通知事件里直接看文本，命中红包立刻武装 + 拉起会话，不等卡片渲染
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val txt = event.text?.joinToString(" ") ?: ""
            if (txt.contains("红包") || txt.contains("拼手气")) {
                RPLog.d(this, "[通知事件] 消息到达: $txt")
                RPState.arm(txt)
                if (state == State.IDLE) startPolling()
            }
            return
        }

        if (System.currentTimeMillis() - lastActionAt < 500) return

        val roots = allRoots()
        if (roots.isEmpty()) return

        // 调试：每 5 秒打一次当前界面里的可点击文本
        if (System.currentTimeMillis() - lastDumpAt > 5000) {
            lastDumpAt = System.currentTimeMillis()
            roots.forEachIndexed { idx, r -> dumpClickable(r, idx) }
        }

        // 通知只作为加速信号，不作为硬门槛：停在飞书界面也能扫到真实红包卡片
        when (state) {
            State.IDLE -> {
                // 只判当前候选卡片本身是否已领，不因历史消息里的一条「已领取」屏蔽整个界面
                val hit = roots.firstNotNullOfOrNull { r ->
                    findNode(r) { isRedPacketBubble(it) && !alreadyTried(it) && !subtreeClaimed(it) }
                        ?.let { clickableParent(it) }
                        ?.takeIf { !subtreeClaimed(it) && !alreadyTried(it) }
                }
                if (hit == null) diagCandidates(roots)
                if (hit != null) {
                    val fp = fingerprint(hit)
                    RPLog.d(this, "发现未领取红包气泡: ${textOf(hit)} bounds=${boundsOf(hit)} fp=$fp")
                    markTried(fp)
                    if (click(hit)) {
                        state = State.CHAT_OPENED
                        lastActionAt = System.currentTimeMillis()
                        scheduleReset(6000)
                        startPolling()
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
                // 如果界面出现「红包已领完/已领取/你领取了自己的红包」，结束本轮并登记指纹
                if (roots.any { subtreeClaimed(it) }) {
                    RPLog.d(this, "红包已被领完/过期，停止本轮")
                    reset()
                    return
                }
                // 弹窗已出但「開」无文字节点：点弹窗里最合适的可点击自绘节点
                val big = roots.firstNotNullOfOrNull { r -> findLargestClickable(r) }
                if (big != null) {
                    val rb = boundsOf(big)
                    RPLog.d(this, "点击弹窗自绘区域 bounds=$rb")
                    if (click(big)) {
                        // 记录当前界面祝福语指纹，防止领完返回会话后再次点同一张卡
                        roots.forEach { r ->
                            findNode(r) { BUBBLE_WISH.containsMatchIn(textOf(it)) }?.let { markTried(fingerprint(it)) }
                        }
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

    /**
     * 真实红包卡片判据（对照截图：主文案「恭喜发财，步步高升」+ 角标「拼手气红包」+ 圆「開」）
     * 命中「拼手气红包/普通红包」或「祝福语 + 红包」双特征，避免空群里单个「红包」字样误触
     */
    private val BUBBLE_HIT = Regex("拼手气红包|普通红包|红包")
    private val BUBBLE_WISH = Regex("恭喜发财|步步高升|大吉大利|恭喜发财，步步高升")
    private val BUBBLE_EXCLUDE = Regex(
        "已领完|已领取|领取了|手慢了|已过期|看看大家的手气|来自[:：]|" +
                "发红包|红包规则|红包设置|红包封面|红包记录|红包助手|领取记录"
    )

    private fun isRedPacketBubble(n: AccessibilityNodeInfo): Boolean {
        // 优先看节点自身文本；自身是纯角标时，向上看父链文本补齐「祝福语」
        val own = textOf(n).trim()
        val chain = chainText(n)
        if (BUBBLE_EXCLUDE.containsMatchIn(chain)) return false
        return Regex("拼手气红包|普通红包").containsMatchIn(chain) ||
                (BUBBLE_HIT.containsMatchIn(own) && BUBBLE_WISH.containsMatchIn(chain))
    }

    /** 节点自身 + 父链 4 层文本拼接 */
    private fun chainText(n: AccessibilityNodeInfo?): String {
        val sb = StringBuilder()
        var cur = n
        repeat(5) {
            if (cur == null) return sb.toString()
            sb.append(textOf(cur)).append(' ')
            cur = cur.parent
        }
        return sb.toString()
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
    private val CLAIMED = Regex("红包已领完|已领完|已领取|领取了|已被领完|手慢了|已过期")
    private val RED_PACKET_TEXT = Regex("红包|拼手气|恭喜发财|步步高升|大吉大利")

    private fun isClaimedCard(n: AccessibilityNodeInfo): Boolean {
        val t = subtreeText(n)
        return CLAIMED.containsMatchIn(t) && RED_PACKET_TEXT.containsMatchIn(t)
    }

    /** 子树任意位置含「已领完/已领取」 → 这张卡片已经处理过 */
    private fun subtreeClaimed(n: AccessibilityNodeInfo?): Boolean {
        return n != null && CLAIMED.containsMatchIn(subtreeText(n))
    }

    /** 收集节点及所有子孙文本（父容器往往不带「已领完」，状态在子节点里） */
    private fun subtreeText(n: AccessibilityNodeInfo?, depth: Int = 0): String {
        if (n == null || depth > 20) return ""
        val sb = StringBuilder(textOf(n)).append(' ')
        for (i in 0 until n.childCount) sb.append(subtreeText(n.getChild(i), depth + 1))
        return sb.toString()
    }

    /**
     * 卡片指纹：祝福语+类型+精确坐标（left,top,width,height）。
     * 同祝福语多张卡靠位置区分；去重窗口 90 秒，同一张卡短时间内不重复点即可，
     * 避免 24h 长窗口把新发的同祝福语红包误挡。
     */
    private fun fingerprint(n: AccessibilityNodeInfo): String {
        val r = boundsOf(n)
        val t = subtreeText(n).trim()
        val wish = BUBBLE_WISH.find(t)?.value ?: ""
        val kind = Regex("拼手气红包|普通红包").find(t)?.value ?: ""
        return "$wish|$kind@${r.left},${r.top},${r.width()},${r.height()}"
    }

    private fun alreadyTried(n: AccessibilityNodeInfo): Boolean {
        val t = tried[fingerprint(n)] ?: return false
        return System.currentTimeMillis() - t < 90_000L
    }

    private fun markTried(fp: String) {
        tried[fp] = System.currentTimeMillis()
        if (tried.size > 200) {
            val cut = System.currentTimeMillis() - 90_000L
            tried.entries.removeIf { it.value < cut }
        }
    }

    /** 未命中时的诊断：列出界面上所有含「红包/拼手气/祝福语」的节点及子树文本 */
    private fun diagCandidates(roots: List<AccessibilityNodeInfo>) {
        val now = System.currentTimeMillis()
        if (now - lastDiagAt < 3000) return
        lastDiagAt = now
        val hits = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int = 0) {
            if (n == null || d > 18 || hits.size >= 8) return
            val t = textOf(n).trim()
            if (t.isNotEmpty() && (t.contains("红包") || t.contains("拼手气") ||
                    t.contains("恭喜发财") || t.contains("步步高升"))) {
                val claimed = subtreeClaimed(n)
                val triedFlag = alreadyTried(n)
                hits.add("text=$t claimed=$claimed tried=$triedFlag clickable=${n.isClickable} bounds=${boundsOf(n)}")
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        roots.forEach { walk(it) }
        if (hits.isNotEmpty()) RPLog.d(this, "[DIAG] 未命中候选: ${hits.joinToString(" | ")}")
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

    /** 消息到达后不等下一次无障碍事件：每 120ms 主动扫一次，最多 2 秒 */
    private var polling = false
    private fun startPolling() {
        if (polling) return
        polling = true
        var ticks = 0
        val tick = object : Runnable {
            override fun run() {
                if (!polling || ticks++ > 16 || state == State.IDLE) {
                    polling = false
                    return
                }
                val roots = allRoots()
                if (roots.isNotEmpty()) {
                    when (state) {
                        State.IDLE -> {
                            val hit = roots.firstNotNullOfOrNull { r ->
                                findNode(r) { isRedPacketBubble(it) && !alreadyTried(it) && !subtreeClaimed(it) }
                                    ?.let { clickableParent(it) }
                                    ?.takeIf { !subtreeClaimed(it) && !alreadyTried(it) }
                            }
                            if (hit != null) {
                                RPLog.d(this@RedPacketAccessibilityService, "[轮询] 命中红包气泡: ${textOf(hit)}")
                                markTried(fingerprint(hit))
                                if (click(hit)) {
                                    state = State.CHAT_OPENED
                                    lastActionAt = System.currentTimeMillis()
                                    scheduleReset(6000)
                                }
                            }
                        }
                        State.CHAT_OPENED -> {
                            val btn = roots.firstNotNullOfOrNull { r -> findNode(r) { isClaimButton(it) } }
                            if (btn != null) {
                                RPLog.d(this@RedPacketAccessibilityService, "[轮询] 点「開」: ${textOf(btn)}")
                                if (click(btn)) {
                                    state = State.PACKET_OPENED
                                    lastActionAt = System.currentTimeMillis()
                                    scheduleReset(4000)
                                    polling = false
                                    return
                                }
                            } else if (!roots.any { subtreeClaimed(it) }) {
                                val big = roots.firstNotNullOfOrNull { r -> findLargestClickable(r) }
                                if (big != null) {
                                    RPLog.d(this@RedPacketAccessibilityService, "[轮询] 点弹窗自绘区域: ${boundsOf(big)}")
                                    if (click(big)) {
                                        state = State.PACKET_OPENED
                                        lastActionAt = System.currentTimeMillis()
                                        scheduleReset(4000)
                                        polling = false
                                        return
                                    }
                                }
                            }
                        }
                        else -> {}
                    }
                }
                handler.postDelayed(this, 120)
            }
        }
        handler.post(tick)
    }

    private fun reset() {
        state = State.IDLE
        polling = false
        resetTask?.let { handler.removeCallbacks(it) }
    }

    override fun onInterrupt() { RPLog.d(this, "无障碍服务被中断") }
    override fun onDestroy() {
        reset()
        super.onDestroy()
    }
}
