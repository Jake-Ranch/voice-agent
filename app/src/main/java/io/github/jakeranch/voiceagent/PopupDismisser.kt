package io.github.jakeranch.voiceagent

/**
 * 弹窗清道夫：购物 App（淘宝/天猫/京东/拼多多）一进来经常有
 * 广告、优惠券、升级、登录引导、活动页……先把它们关掉再干活。
 *
 * 只在"刚打开 App"这种时机调用，避免误关正在操作的型号选择框。
 */
object PopupDismisser {

    private val closeButtons = listOf(
        "关闭",
        "跳过",
        "以后再说",
        "暂不",
        "暂不更新",
        "稍后再说",
        "下次再说",
        "不再提示",
        "残忍拒绝",
        "狠心离开",
        "我知道了",
        "知道了",
    )

    /** 这些字样出现，说明屏幕上大概率有广告/活动弹层。 */
    private val adWords = listOf(
        "优惠券", "红包", "立即领取", "新人", "首单", "活动", "升级", "更新",
        "广告", "会员", "专享", "福利", "抽奖", "签到",
    )

    /**
     * 清一轮弹窗。返回做了什么，没做返回 null。
     * aggressive=true 时，只要看到关闭类按钮就点（用于刚进 App 的几秒）。
     */
    fun dismissOne(h: HandsService?, aggressive: Boolean = false): String? {
        val hands = h ?: return null
        val dump = runCatching { hands.dumpText() }.getOrNull().orEmpty()
        if (dump.isBlank()) return null
        val looksAd = adWords.any { dump.contains(it) }
        // 不激进时，只清理明显是广告/活动的弹层
        if (!aggressive && !looksAd) return null
        for (w in closeButtons) {
            val ok = runCatching { hands.tapByText(w) || hands.tapByTextContains(w) }
                .getOrDefault(false)
            if (ok) {
                LogBus.log("清弹窗：点「" + w + "」")
                return "点了「" + w + "」"
            }
        }
        return null
    }

    /** 连续清几轮（刚进 App 时用）。 */
    suspend fun sweep(h: HandsService?, rounds: Int = 3, gapMs: Long = 1_200L): Int {
        var n = 0
        repeat(rounds) {
            val done = dismissOne(h, aggressive = true)
            if (done != null) n++
            kotlinx.coroutines.delay(gapMs)
        }
        return n
    }
}
