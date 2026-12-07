package io.github.jakeranch.voiceagent

/**
 * 一次模型调用，把"买什么"理解成结构化任务，替代散落各处的关键词硬编码。
 * 例子只是例子，语义由模型判断，代码不再枚举商品种类。
 */
object Understand {

    data class Brief(
        val query: String,
        val select: List<String>,
        val ask: String?,
        val suggest: String?,
    )

    fun brief(apiKey: String, cmd: String, appName: String, known: String): Brief? {
        if (apiKey.isBlank()) return null
        val prompt = "主人想在" + appName + "买点东西。原话：「" + cmd + "」。\n" +
            "已知的主人信息：" + known.ifBlank { "无" } + "\n" +
            "请理解需求，只输出 JSON（不要解释）：\n" +
            "{\"query\":\"搜索框里该打的完整词（保留所有定语：颜色、型号、尺寸、容量）\",\n" +
            " \"select\": [\"下单前必须在商品页点选的选项值，如 iPhone 12 Pro、黑色、128G；没有就空数组\"],\n" +
            " \"ask\": \"缺少会买错的关键信息时，要问主人的一句话；信息够了就 null\",\n" +
            " \"suggest\": \"不买就会影响使用的配套件（如充电头）；不需要或成品自带配件就 null\"}"
        val raw = runCatching { Brain.ask(apiKey, prompt) }.getOrNull()?.trim().orEmpty()
        if (raw.isBlank()) return null
        val i = raw.indexOf('{')
        val j = raw.lastIndexOf('}')
        if (i < 0 || j <= i) return null
        val obj = runCatching { org.json.JSONObject(raw.substring(i, j + 1)) }.getOrNull() ?: return null
        val q = obj.optString("query").trim().let { if (it == "null") "" else it }
        if (q.isBlank()) return null
        val sel = ArrayList<String>()
        obj.optJSONArray("select")?.let { arr ->
            for (k in 0 until arr.length()) {
                val v = arr.optString(k).trim()
                if (v.isNotBlank() && v != "null") sel.add(v)
            }
        }
        val ask = obj.optString("ask").trim().let { if (it.isBlank() || it == "null") null else it }
        val sug = obj.optString("suggest").trim().let { if (it.isBlank() || it == "null") null else it }
        LogBus.log("理解：query=" + q + " select=" + sel.joinToString("/") + " ask=" + (ask ?: "-") + " suggest=" + (sug ?: "-"))
        return Brief(q, sel, ask, sug)
    }
}
