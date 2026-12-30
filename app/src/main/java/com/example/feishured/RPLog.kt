package com.example.feishured

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 统一日志：同时写内存（供界面显示）和本地文件，方便排查飞书 UI 变化 */
object RPLog {
    private val sb = StringBuilder()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private const val FILE = "rp_log.txt"

    fun d(ctx: Context, msg: String) {
        val line = "[${fmt.format(Date())}] $msg\n"
        synchronized(sb) {
            sb.append(line)
            if (sb.length > 16000) sb.delete(0, sb.length - 16000)
            ctx.openFileOutput(FILE, Context.MODE_APPEND).use { it.write(line.toByteArray()) }
        }
    }

    fun text(): String = synchronized(sb) { sb.toString() }
}
