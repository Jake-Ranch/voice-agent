package io.github.jakeranch.voiceagent

import org.json.JSONObject

/**
 * 任务完成核验：模型嘴上说 done 不算数，要看屏幕证据。
 *
 * 两级：
 * 1) 有视觉密钥 → 截图交给视觉模型，只看像素上是否出现目标最终状态；
 * 2) 没有视觉密钥 / 视觉没回应 → 用文本模型读屏幕文字树兜底。
 *
 * 典型拦截：点了「加入购物车」但弹出选规格浮层、输入框里还有没发出去的字、
 * 停在订单确认页——这些都不算完成，会带着「下一步」回到 ReAct 循环继续做。
 */
object Verify {

    data class Verdict(
        val done: Boolean,
        val why: String,
        val next: String,
        val byVision: Boolean,
    )

    private fun parse(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        val i = raw.indexOf('{')
        val j = raw.lastIndexOf('}')
        if (i < 0 || j <= i) return null
        return runCatching { JSONObject(raw.substring(i, j + 1)) }.getOrNull()
    }

    /**
     * 视觉核验：截图 + 目标 + 模型声称 + 最近动作。
     * 返回 null 表示视觉模型没给出可用答复（调用方会降级到文本核验）。
     */
    fun byVision(
        visionKey: String,
        hands: HandsService,
        goal: String,
        claim: String,
        history: String,
    ): Verdict? {
        if (visionKey.isBlank()) return null
        val jpeg = hands.screenshotJpeg(1080, 70) ?: return null
        val prompt = "这是手机当前屏幕的截图。你是验收员，请只根据屏幕上的可见证据判断任务是否真的完成。\n" +
            "任务目标：" + goal + "\n" +
            "执行者声称：「" + claim.ifBlank { "已完成" } + "」\n" +
            "刚做过的事：" + trimmed(history, 700) + "\n" +
            "判定规则：\n" +
            "- 屏幕上还有没处理的弹窗/选规格浮层/确认框、输入框里还有没发出去的字、停在中间步骤 → 没完成。\n" +
            "- 只有目标的最终状态已经出现在屏幕上（如“已加入购物车”提示、购物车里确有该商品、消息已出现在聊天里、闹钟时间已显示）才算完成。\n" +
            "- 不要相信声称，只相信屏幕。\n" +
            "只输出 JSON：{\"done\":true 或 false,\"evidence\":\"屏幕上看到的证据（10~40字）\",\"next\":\"没完成时下一步该做什么（一句话）\"}"
        val obj = parse(Vision.ask(visionKey, jpeg, prompt)) ?: return null
        val done = obj.optBoolean("done", false)
        val ev = obj.optString("evidence").trim().take(80)
        val next = obj.optString("next").trim().take(80)
        LogBus.log("视觉核验：" + (if (done) "通过" else "未通过") + " · " + ev.ifBlank { "-" })
        return Verdict(done, ev.ifBlank { if (done) "屏幕上已出现目标状态" else "屏幕上没看到目标状态" }, next, true)
    }

    /** 文本核验：没有视觉密钥时的退路，看屏幕文字树。 */
    fun byText(
        brainKey: String,
        goal: String,
        claim: String,
        screen: String,
        history: String,
    ): Verdict? {
        if (brainKey.isBlank()) return null
        val prompt = "你是严格的验收员。根据手机屏幕文字树判断任务是否真的完成。\n" +
            "任务目标：" + goal + "\n" +
            "执行者声称：「" + claim.ifBlank { "已完成" } + "」\n" +
            "刚做过的事：" + trimmed(history, 900) + "\n" +
            "当前屏幕文字树（括号里是 0~1 比例坐标）：\n" + trimmed(screen, 2600) + "\n" +
            "判定规则：只认屏幕证据，不信声称；有未处理的弹窗/待选规格/未发送的输入框就不算完成。\n" +
            "只输出 JSON：{\"done\":true 或 false,\"evidence\":\"证据\",\"next\":\"下一步\"}"
        val obj = parse(Brain.judge(brainKey, prompt)) ?: return null
        val done = obj.optBoolean("done", false)
        val ev = obj.optString("evidence").trim().take(80)
        val next = obj.optString("next").trim().take(80)
        LogBus.log("文本核验：" + (if (done) "通过" else "未通过") + " · " + ev.ifBlank { "-" })
        return Verdict(done, ev.ifBlank { if (done) "屏幕文字已显示目标状态" else "屏幕文字里没有目标状态" }, next, false)
    }

    private fun trimmed(s: String, max: Int): String {
        val t = s.trim()
        if (t.isEmpty()) return "无"
        if (t.length <= max) return t
        return t.take(max / 2) + "\n……（省略）……\n" + t.takeLast(max / 2)
    }
}
