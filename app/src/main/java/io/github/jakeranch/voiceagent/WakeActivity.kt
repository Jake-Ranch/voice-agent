package io.github.jakeranch.voiceagent

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * 只为“把屏幕点亮”而存在：系统只允许 Activity 唤醒屏幕，
 * 后台服务不能直接点亮，所以听到唤醒词时先拉起这个透明页。
 */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 没有密码/图案锁时直接把锁屏划开（有安全锁会弹验证，交给主人）
        runCatching {
            val km = getSystemService(KeyguardManager::class.java)
            if (km != null && km.isKeyguardLocked) km.requestDismissKeyguard(this, null)
        }
        Handler(Looper.getMainLooper()).postDelayed({ runCatching { finish() } }, 2_000)
    }
}
