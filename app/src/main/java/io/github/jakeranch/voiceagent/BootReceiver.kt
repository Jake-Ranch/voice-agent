package io.github.jakeranch.voiceagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机 / 升级后自动把“小悉”拉起来，用户不用碰手机。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            LogBus.log("开机自启：${action}")
            AgentService.start(context)
        }
    }
}
