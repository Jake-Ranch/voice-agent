package io.github.jakeranch.voiceagent

import android.content.Context
import kotlinx.coroutines.delay

/**
 * 示教回放：按录下来的语义动作（开 App / 点文字 / 点坐标 / 输入 / 滑动）重做一遍。
 * 用无障碍执行，不依赖录屏，也不碰支付类操作。
 */
object TeachPlayer {

    suspend fun play(ctx: Context, seq: TeachStore.Seq): String {
        val h = HandsService.instance ?: return "无障碍没开，回放不了"
        if (seq.steps.isEmpty()) return "「" + seq.name + "」里面没有录到动作"
        val (w, hh) = h.screenSize()
        LogBus.log("示教回放：" + seq.name + "，共 " + seq.steps.size + " 步")
        for ((i, s) in seq.steps.withIndex()) {
            if (HandsService.instance == null) return "无障碍断开了，回放停在 第" + (i + 1) + "步"
            when (s.action) {
                "open_app" -> {
                    var err = h.openApp(s.text)
                    // 有些应用的 label 拿不到（比如输入法），录到的是包名：直接按包名拉起来
                    if (err != null && s.pkg.isNotBlank()) {
                        val launch = runCatching {
                            ctx.packageManager.getLaunchIntentForPackage(s.pkg)
                        }.getOrNull()
                        if (launch != null) {
                            launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { ctx.startActivity(launch) }
                            err = null
                        }
                    }
                    LogBus.log("回放第" + (i + 1) + "步：打开 " + s.text + " -> " + (err ?: "ok"))
                    delay(1800)
                }
                "tap_text" -> {
                    val ok = h.tapByText(s.text) || h.tapByTextContains(s.text) ||
                        (s.fx > 0f && h.tapByFraction(s.fx, s.fy))
                    LogBus.log("回放第" + (i + 1) + "步：点「" + s.text + "」 -> " + ok)
                }
                "tap_point" -> {
                    h.tapByFraction(s.fx, s.fy)
                    LogBus.log("回放第" + (i + 1) + "步：点坐标 " + s.fx + "," + s.fy)
                }
                "long_press" -> {
                    h.longPressFraction(s.fx, s.fy)
                    LogBus.log("回放第" + (i + 1) + "步：长按 " + s.fx + "," + s.fy)
                }
                "type" -> {
                    val ok = h.typeText(s.text) || h.typeWithoutNode(s.text)
                    LogBus.log("回放第" + (i + 1) + "步：输入 " + s.text.take(12) + " -> " + ok)
                }
                "scroll" -> {
                    if (s.text == "up") h.scrollBackward() else h.scrollForward()
                    LogBus.log("回放第" + (i + 1) + "步：滑动 " + s.text)
                }
                "back" -> h.back()
            }
            delay(s.delayMs.coerceIn(400L, 2000L))
        }
        return "「" + seq.name + "」做完了"
    }
}
