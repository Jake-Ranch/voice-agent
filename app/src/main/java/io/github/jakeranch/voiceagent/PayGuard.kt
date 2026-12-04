package io.github.jakeranch.voiceagent

/**
 * 付款红线：这些按钮永远不替主人点，必须本人在场确认。
 */
object PayGuard {

    private val danger = listOf(
        "立即购买", "提交订单", "确认订单", "去结算", "结算", "付款", "支付",
        "确认支付", "免密支付", "输入密码", "指纹支付", "刷脸", "验证码",
        "开通会员", "自动续费",
    )

    fun isDangerous(text: String): Boolean {
        if (text.isBlank()) return false
        return danger.any { text.contains(it) }
    }

    fun refusal(text: String): String =
        "「" + text.take(12) + "」这一步要你本人确认，我不代付、也不代下单"
}
