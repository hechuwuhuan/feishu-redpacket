package com.example.feishured

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Handler
import android.os.Looper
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
    private var resetTask: Runnable? = null

    private enum class State { IDLE, CHAT_OPENED, PACKET_OPENED }

    override fun onServiceConnected() {
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            packageNames = arrayOf("com.ss.android.lark", "com.lark.desktop")
            notificationTimeout = 80
        }
        RPLog.d(this, "无障碍服务已启动")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // 冷却：防止连续误触
        if (System.currentTimeMillis() - lastActionAt < 600) return
        val root = rootInActiveWindow ?: return
        if (event.packageName?.toString() != "com.ss.android.lark") return

        when (state) {
            State.IDLE -> {
                // 会话里出现「红包」气泡 → 点它
                val pkt = findNode(root) { isRedPacketBubble(it) }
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

    /** 红包气泡特征：文本含「红包」但同时排除已领取提示 */
    private fun isRedPacketBubble(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n)
        return n.isClickable && t.contains("红包") &&
                !Regex("已领取|领取了|已领完|发出|你发|统计|记录").containsMatchIn(t)
    }

    /** 领取按钮特征 */
    private fun isClaimButton(n: AccessibilityNodeInfo): Boolean {
        val t = textOf(n)
        return n.isClickable && Regex("^\\s*(领取|拆红包|拆开|打开|开)\\s*$").containsMatchIn(t)
    }

    private fun click(n: AccessibilityNodeInfo): Boolean {
        return runCatching {
            n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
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
