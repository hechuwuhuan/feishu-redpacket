package com.example.feishured

import android.app.Notification
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** 监听飞书通知：识别「红包」关键词，自动点开通知进入会话 */
class RedPacketNotificationListener : NotificationListenerService() {

    companion object {
        const val FEISHU = "com.ss.android.lark"
        // 命中红包且排除「已领取/领取了/你发出的」等噪声
        private val HIT = Regex("红包|领取红包|抢红包")
        private val EXCLUDE = Regex("已领取|领取了|已领完|你发出的|发出一个红包|发了一个红包")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName != FEISHU) return
        val n: Notification = sbn.notification ?: return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val text = "$title $body"
        if (!HIT.containsMatchIn(text)) return
        if (EXCLUDE.containsMatchIn(text)) {
            RPLog.d(this, "忽略已领取/发出的通知: $text")
            return
        }
        RPLog.d(this, "捕获红包通知: $text")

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
