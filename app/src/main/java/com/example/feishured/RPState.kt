package com.example.feishured

/** 通知监听与无障碍服务之间的轻量共享状态 */
object RPState {
    @Volatile
    var armedAt: Long = 0L

    @Volatile
    var targetHint: String = ""

    fun arm(hint: String) {
        armedAt = System.currentTimeMillis()
        targetHint = hint
    }

    fun isArmed(windowMs: Long = 12000): Boolean {
        return armedAt > 0 && System.currentTimeMillis() - armedAt < windowMs
    }

    fun disarm() {
        armedAt = 0L
        targetHint = ""
    }
}
