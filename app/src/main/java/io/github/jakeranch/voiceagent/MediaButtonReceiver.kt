package io.github.jakeranch.voiceagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.view.KeyEvent

/**
 * 耳机键兜底通道：
 * 当系统没有把我们的 MediaSession 选成"媒体按键会话"时，
 * 播放键会以 ACTION_MEDIA_BUTTON 广播的形式下来，这里接住它，同样是"直接开始听"。
 */
class MediaButtonReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
        val ev = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (ev.action != KeyEvent.ACTION_DOWN) return
        LogBus.log("耳机键广播：" + ev.keyCode)
        runCatching { abortBroadcast() }
        AgentService.requestTrigger()
        AgentService.start(context)
    }
}
