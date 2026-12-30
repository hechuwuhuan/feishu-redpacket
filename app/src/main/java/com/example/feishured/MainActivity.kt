package com.example.feishured

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.status)
        logView = findViewById(R.id.log)
        findViewById<Button>(R.id.btn_accessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btn_notification).setOnClickListener {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        }
        findViewById<Button>(R.id.btn_test).setOnClickListener {
            val i = packageManager.getLaunchIntentForPackage("com.ss.android.lark")
            if (i != null) {
                startActivity(i)
                RPLog.d(this, "测试拉起飞书成功")
            } else {
                RPLog.d(this, "未检测到飞书（com.ss.android.lark）")
            }
            refresh()
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val acc = isAccessibilityOn()
        val notif = isNotificationOn()
        status.text = "无障碍权限：${if (acc) "✅ 已开启" else "❌ 未开启"}\n" +
                "通知读取权限：${if (notif) "✅ 已开启" else "❌ 未开启"}"
        logView.text = RPLog.text()
        logView.scrollTo(0, logView.bottom)
    }

    private fun isAccessibilityOn(): Boolean {
        val name = ComponentName(this, RedPacketAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        return enabled.contains(name)
    }

    private fun isNotificationOn(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        return flat.contains(packageName)
    }
}
