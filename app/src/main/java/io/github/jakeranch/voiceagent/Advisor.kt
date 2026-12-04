package io.github.jakeranch.voiceagent

/**
 * 秘书式提醒：只在"明显容易漏买"或"买法更划算"的时候提醒一句，绝不啰嗦。
 */
object Advisor {

    private data class Rule(
        val match: (String) -> Boolean,
        val advice: String,
    )

    private val rules = listOf(
        Rule({ q -> q.contains("螺丝") && !q.contains("螺母") && !q.contains("螺丝盒") && !q.contains("套装") },
            "要不要顺手把配套的螺母也加上？很多人只买螺丝，装的时候才发现没有螺母。"),
        Rule({ q -> (q.contains("电线") || q.contains("导线")) && !q.contains("剥线") },
            "要不要一起买把剥线钳？买了线没有剥线工具会很别扭。"),
        Rule({ q -> (q.contains("焊枪") || q.contains("电烙铁") || q.contains("烙铁")) && !q.contains("焊锡") },
            "要不要把焊锡丝也加上？光有烙铁焊不了。"),
        Rule({ q -> q.contains("螺丝") && Regex("\\bM\\d").findAll(q).count() + Regex("\\d+\\s*(cm|mm|厘米|毫米)").findAll(q).count() >= 2 },
            "你要的尺寸不止一种，要不要直接看「螺丝套装盒」？通常比分着买便宜也更全。"),
    )

    /** 命中的建议，没有就返回 null。 */
    fun adviceFor(query: String, specs: String): String? {
        val q = (query + " " + specs).lowercase()
        return rules.firstOrNull { it.match(q) }?.advice
    }
}
