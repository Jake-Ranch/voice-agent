package io.github.jakeranch.voiceagent

/**
 * 配套建议：不再用关键词规则表（"电线"会误撞"充电线"），
 * 改成让大模型结合"买什么、干什么用"自己判断，避免硬匹配犯蠢。
 */
object Advisor {

    data class Advice(val key: String, val extra: String, val text: String)

    fun suggest(apiKey: String, query: String, specs: String, cmd: String): Advice? {
        if (apiKey.isBlank()) return null
        val prompt = "主人要买：${query}（规格：${specs.ifBlank { "不限" }}）。原话：「${cmd}」\n" +
            "请判断这类商品有没有『不买就会影响使用』的常见配套件（比如买裸线缺剥线钳、买相机缺存储卡）。\n" +
            "有就只回一行：建议：<配套商品>；<一句理由>\n" +
            "没有（含成品线材、充电线这类自带配件的）就只回：NONE"
        val ans = runCatching { Brain.ask(apiKey, prompt) }.getOrNull()?.trim().orEmpty()
        if (ans.isBlank() || ans.uppercase().contains("NONE")) return null
        val text = ans.substringAfter('：', ans).trim().replace("\n", " ")
        if (text.isBlank() || text.length > 60) return null
        val extra = text.substringBefore('；').substringBefore(",").trim()
        LogBus.log("配套建议（模型）：" + text)
        return Advice(key = "配套:" + query, extra = extra, text = text)
    }
}
