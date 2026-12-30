package com.example.feishured

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** 监听飞书通知：识别「红包」关键词，自动点开通知进入会话 */
class RedPacketNotificationListener : NotificationListenerService() {

    companion object {
        const val FEISHU = "com.ss.android.lark"
        // 命中红包/常见祝福语；只排除「自己发出」和「已领取」噪声
        private val HIT = Regex("红包|拼手气|恭喜发财|步步高升|大吉大利|领取")
        private val EXCLUDE = Regex("^\\s*(你|我|自己)(发|发出)|已领取|领取了|已领完|抢到了")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != FEISHU) return
        val n: Notification = sbn.notification ?: return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val text = "$title $body"
        // 调试：记录所有飞书通知，方便核对真实文案
        RPLog.d(this, "[通知] title=$title | body=$body")
        if (!HIT.containsMatchIn(text)) return
        if (EXCLUDE.containsMatchIn(text)) {
            RPLog.d(this, "忽略已领取/自己发出的通知: $text")
            return
        }
        RPLog.d(this, "捕获红包通知: $text")
        RPState.arm(text)

        // 直接点击通知的 contentIntent（精准进入对应会话）
        val pi = n.contentIntent
        if (pi != null) {
            runCatching {
                pi.send()
                RPLog.d(this, "已点击红包通知，拉起会话")
            }.onFailure {
                RPLog.d(this, "点击通知失败(${it.message})，改用启动应用")
                launchFeishu()
            }
        } else {
            launchFeishu()
        }
    }

    private fun launchFeishu() {
        val i = packageManager.getLaunchIntentForPackage(FEISHU) ?: return
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
    }
}
