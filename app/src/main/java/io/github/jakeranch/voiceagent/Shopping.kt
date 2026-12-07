package io.github.jakeranch.voiceagent

import android.content.Context

/**
 * 购物：淘宝/天猫/京东/拼多多。
 * 只负责"打开 + 搜到结果页"，挑款、选型号、加购物车交给大脑去做；
 * 付款、提交订单永远不代点（PayGuard）。
 */
object Shopping {

    data class Intent(
        val appName: String,
        val pkg: String,
        val query: String,
        val cameraFirst: Boolean,
        val specs: String,
        val budget: String,
    )

    private val apps = listOf(
        Triple("淘宝", "com.taobao.taobao", "com.taobao.taobao"),
        Triple("天猫", "com.tmall.wireless", "com.tmall.wireless"),
        Triple("京东", "com.jingdong.app.mall", "com.jingdong.app.mall"),
        Triple("拼多多", "com.xunmeng.pinduoduo", "com.xunmeng.pinduoduo"),
    )

    fun looksLikeShopping(cmd: String): Boolean =
        (cmd.contains("买") || cmd.contains("下单") || cmd.contains("购物车") ||
            cmd.contains("找同款") || cmd.contains("搜同款")) &&
            (cmd.contains("淘宝") || cmd.contains("天猫") || cmd.contains("京东") ||
                cmd.contains("拼多多") || cmd.contains("购物车") || cmd.contains("买"))

    fun appOf(cmd: String): Triple<String, String, String> {
        apps.firstOrNull { cmd.contains(it.first) }?.let { return it }
        return apps.first()
    }

    /** 用大脑把"买什么、什么规格、要不要拍照搜"抽出来。 */
    fun parse(cmd: String, key: String): Intent? {
        val app = appOf(cmd)
        val cameraFirst = cmd.contains("拍照") || cmd.contains("同款") || cmd.contains("扫一扫")
        val schema = "从购物指令里抽取要素，输出 JSON：" +
            "{\"query\":\"要搜的关键词（如 M3螺丝、螺丝盒）\"," +
            "\"specs\":\"规格要求（如 15厘米、M3、包邮）或 null\"," +
            "\"budget\":\"预算或 null\"}"
        val raw = if (key.isNotBlank()) Brain.extract(key, schema, cmd) else null
        val json = raw?.let { extractJson(it) }
        val obj = json?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
        var q = obj?.optString("query")?.trim().orEmpty().let { if (it == "null") "" else it }
        var specs = obj?.optString("specs")?.trim().orEmpty().let { if (it == "null") "" else it }
        val budget = obj?.optString("budget")?.trim().orEmpty().let { if (it == "null") "" else it }
        // 大模型没抽出关键词时，本地规则兜底：别让"说得很清楚"变成"没听清"
        if (q.isBlank()) {
            q = localQuery(cmd)
            LogBus.log("购物：大模型没抽出关键词，本地兜底 -> " + q)
        }
        if (specs.isBlank()) specs = cmd
        if (q.isBlank()) return null
        return Intent(app.first, app.second, q, cameraFirst, specs, budget)
    }

    /** 从模型回复里抠出 JSON（它有时会带解释文字）。 */
    private fun extractJson(s: String): String? {
        val i = s.indexOf('{')
        val j = s.lastIndexOf('}')
        return if (i >= 0 && j > i) s.substring(i, j + 1) else null
    }

    /** 本地兜底：去掉 App 名和"帮我买/搜"这类词，剩下的就是商品词。 */
    private fun localQuery(cmd: String): String {
        var s = cmd
        s = s.replace(Regex("帮我在|帮我|给我|麻烦|在淘宝上|在淘宝|淘宝|天猫|京东|拼多多"), " ")
        s = s.replace(Regex("买|购买|下单|搜一下|搜索|搜|找一下|找"), " ")
        s = s.replace(Regex("一套|一个|一件|一些|一下|吧"), " ")
        s = s.replace(Regex("[，。！？,.!?]"), " ")
        return s.trim().replace(Regex("\\s+"), " ")
    }

    /** 打开购物 App，处理首启弹窗，然后搜索（或进入拍照搜同款）。 */
    suspend fun openAndSearch(ctx: Context, it: Intent): String? {
        val h = HandsService.instance ?: return "无障碍没开"
        val launch = ctx.packageManager.getLaunchIntentForPackage(it.pkg)
            ?: return "手机上没装" + it.appName
        runCatching { ctx.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        kotlinx.coroutines.delay(6_000)
        AutoDialog.handle(h)?.let {
            LogBus.log("购物：处理首启弹窗 " + it)
            kotlinx.coroutines.delay(1_500)
        }
        // 淘宝/天猫一进来会连环弹广告、优惠券、升级、登录引导：连续清几轮
        val closed = PopupDismisser.sweep(h, rounds = 4, gapMs = 1_300L)
        if (closed > 0) {
            LogBus.log("购物：清了 " + closed + " 个弹窗")
            kotlinx.coroutines.delay(1_000)
        }

        if (it.cameraFirst) {
            LogBus.log("购物：走拍照搜同款")
            val ok = h.tapByTextContains("拍照") || h.tapByTextContains("相机") ||
                h.tapById("search_camera") || h.tapByFraction(0.92f, 0.10f)
            if (!ok) return "没找到拍照搜同款的入口"
            kotlinx.coroutines.delay(4_000)
            AutoDialog.handle(h)?.let { kotlinx.coroutines.delay(1_000) }
            // 快门：优先文字/id，兜底底部中间
            if (!(h.tapById("shutter") || h.tapByTextContains("拍摄") || h.tapByTextContains("拍照"))) {
                h.tapByFraction(0.5f, 0.93f)
            }
            kotlinx.coroutines.delay(7_000)
            return null
        }

        // 普通文字搜索：点的是"搜索输入框"，不是右边那个橙色"搜索"按钮
        h.tapByFraction(0.40f, 0.088f)
        kotlinx.coroutines.delay(1_500)
        var typed = h.typeText(it.query) || h.typeWithoutNode(it.query)
        if (!typed) {
            // 淘宝搜索框是自绘控件，控件树里没有 EditText：改用剪贴板+长按粘贴
            LogBus.log("购物：控件树输入不了，改长按粘贴")
            typed = h.pasteViaMenu(it.query, 0.40f, 0.088f)
        }
        if (!typed) {
            LogBus.log("购物：再试一次，点输入框左半部分")
            h.tapByFraction(0.28f, 0.088f)
            kotlinx.coroutines.delay(1_200)
            typed = h.typeText(it.query) || h.pasteViaMenu(it.query, 0.28f, 0.088f)
        }
        if (!typed) return "搜索词没输进去（淘宝搜索框没拿到焦点，或需要启用小悉输入法）"
        h.pressImeEnter()
        kotlinx.coroutines.delay(5_000)
        return null
    }
}
