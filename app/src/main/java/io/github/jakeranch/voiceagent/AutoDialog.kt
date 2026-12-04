package io.github.jakeranch.voiceagent

/**
 * 自动处置系统弹窗：定位/相机/麦克风这类权限框，还有「我知道了」「同意并继续」。
 * 原则：只点"允许/继续"这一类，绝不替主人点支付、密码、验证码相关的任何按钮。
 */
object AutoDialog {

    /** 允许类按钮，按优先级从具体到通用。 */
    private val allowButtons = listOf(
        "仅在使用中允许",
        "本次运行允许",
        "使用时允许",
        "始终允许",
        "允许",
    )

    /** 说明类确认按钮。 */
    private val confirmButtons = listOf(
        "我知道了",
        "知道了",
        "同意并继续",
        "同意并允许",
        "同意",
        "继续",
    )

    /** 这是不是一个权限/授权类弹窗（避免误点普通页面的"允许"）。 */
    private fun looksLikePermission(dump: String): Boolean {
        val hits = listOf(
            "获取位置信息", "获取位置", "位置权限", "申请获取", "精确位置",
            "获取相机", "拍摄照片", "录制音频", "录音权限", "通话权限",
            "是否允许", "权限申请",
        )
        return hits.any { dump.contains(it) }
    }

    /** 命中就点掉，返回做了什么；没命中返回 null。 */
    fun handle(h: HandsService?): String? {
        val hands = h ?: return null
        val dump = runCatching { hands.dumpText() }.getOrNull().orEmpty()
        if (dump.isBlank()) return null
        if (!looksLikePermission(dump)) return null
        // 先点"允许"类
        for (w in allowButtons) {
            if (runCatching { hands.tapByText(w) }.getOrDefault(false)) {
                LogBus.log("自动处理权限弹窗：点「" + w + "」")
                return "已点「" + w + "」"
            }
        }
        // 再点"我知道了"类
        for (w in confirmButtons) {
            if (runCatching { hands.tapByText(w) }.getOrDefault(false)) {
                LogBus.log("自动处理说明弹窗：点「" + w + "」")
                return "已点「" + w + "」"
            }
        }
        return null
    }
}
