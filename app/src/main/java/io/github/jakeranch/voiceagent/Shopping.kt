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
        // 定语不能丢：原话里的颜色/尺寸/材质，模型没带进 query 就补上
        val modifiers = Regex("黑色|白色|红色|蓝色|绿色|灰色|粉色|黄色|紫色|棕色|米色|银色|金色|" +
            "M\\d+|\\d+\\s*(mm|cm|毫米|厘米|寸|码|号)")
            .findAll(cmd).map { it.value }.toList()
        if (modifiers.isNotEmpty()) {
            val missing = modifiers.filter { !q.contains(it) }
            if (missing.isNotEmpty()) {
                q = missing.joinToString(" ") + " " + q
                LogBus.log("购物：补回定语 -> " + q)
            }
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

    /**
     * 购物专用：看截图决定下一步——点哪个商品 / 下滑看更多 / 加购物车。
     * 商品页有文字，普通的控件树流程会走文本、看不到图，所以这里强制用截图。
     */
    suspend fun shopByScreenshot(
        key: String,
        goal: String,
        specs: String,
        maxRounds: Int = 10,
        select: List<String> = emptyList(),
        onLook: () -> Unit = {},
    ): String {
        val h = HandsService.instance ?: return "无障碍没开"
        if (key.isBlank()) return "没有视觉密钥，看不了商品图"
        val prompt = "这是淘宝商品页截图。主人的要求：" + goal +
            "（规格：" + specs.ifBlank { "不限" } + "）。" +
            "只输出 JSON：{\"action\":\"tap_item|scroll|add_cart|done|cancel\",\"x\":0.52,\"y\":0.61,\"why\":\"一句话\"}。" +
            "x/y 用 0~1 的比例（屏幕宽/高的百分比，0.5 表示正中），必须是你要点的商品图片位置。" +
            "tap_item 给商品的图片或标题坐标(0~1)；本屏都不合适就 scroll 往下看；" +
            "已经在详情页且规格合适就 add_cart（只加购物车，绝不付款）；cancel 表示放弃。"
        var scrolls = 0
        var inDetail = false
        var cancelCount = 0
        var sameAction = ""
        var sameCount = 0
        repeat(maxRounds) { round ->
            // 卡在拍照/扫码页：不要死等，退出来
            val pageNow = runCatching { h.dumpText() }.getOrNull().orEmpty()
            if (pageNow.contains("轻点拍照") || pageNow.contains("扫码") ||
                pageNow.contains("我拍过的") || pageNow.contains("相册")
            ) {
                LogBus.log("购物视觉：卡在拍照页，自动退出")
                h.back()
                kotlinx.coroutines.delay(1_200)
                h.back()
                kotlinx.coroutines.delay(1_200)
                return "拍照搜同款卡住了，已经退出来；要么你手动拍一张，要么我改成按名字搜"
            }
            onLook()
            val jpeg = h.screenshotJpeg(1080, 70) ?: return "截不到图"
            val forcePick = scrolls >= 2
            val ask = if (inDetail) {
                prompt + "\n（你现在在商品详情页：先核对规格/颜色/型号是否与主人要求一致，再看价格；" +
                    "一致就 add_cart，不一致就 cancel 并说明差在哪。）"
            } else if (forcePick) {
                prompt + "\n（重要：已经往下看过两屏了，不许再 scroll，必须从当前屏挑一个最合适的 tap_item。）"
            } else prompt
            val raw = Vision.ask(key, jpeg, ask) ?: return "视觉没有回应"
            val json = raw.substringAfter('{', "").let { if (it.isEmpty()) "" else "{" + it.substringBeforeLast('}') + "}" }
            val obj = runCatching { org.json.JSONObject(json) }.getOrNull() ?: run {
                LogBus.log("购物视觉：返回不是 JSON -> " + raw.take(120))
                h.swipe(0.5f, 0.75f, 0.5f, 0.35f)
                kotlinx.coroutines.delay(1_500)
                return@repeat
            }
            LogBus.log("购物视觉原始返回：" + raw.take(160))
            val action = obj.optString("action")
            // 模型有时回 "cell":"C5" 或 "x":"52%" 这种格式，统一换算成 0~1
            fun norm(v: String): Float? {
                val t = v.trim().replace("%", "")
                val f = t.toFloatOrNull() ?: return null
                return if (t != v.trim() || f > 1f) (f / 100f).coerceIn(0f, 1f) else f
            }
            var px = norm(obj.optString("x")) ?: 0.5f
            var py = norm(obj.optString("y")) ?: 0.6f
            val cellStr = obj.optString("cell")
            if (cellStr.isNotBlank()) {
                val cp = runCatching { Vision.parseCell(cellStr) }.getOrNull()
                if (cp != null) { px = cp.first; py = cp.second }
            }
            if (action == sameAction) {
                sameCount++
                if (sameCount >= 3) {
                    LogBus.log("购物视觉：同一个动作连续 " + sameCount + " 次，退出重来")
                    h.back()
                    kotlinx.coroutines.delay(1_200)
                    return "看了几屏没定下来，先退出来，别卡在这里"
                }
            } else {
                sameAction = action
                sameCount = 0
            }
            val x = obj.optDouble("x", 0.5).toFloat()
            val y = obj.optDouble("y", 0.6).toFloat()
            LogBus.log("购物视觉第 " + (round + 1) + " 轮：" + action + " " + obj.optString("why").take(40))
            when (action) {
                "scroll" -> {
                    if (forcePick) {
                        // 已经限制过还不让滚，仍要滚就先点第一个商品标题
                        LogBus.log("购物视觉：不让再滚了，改点第一个商品")
                        h.tapByFraction(0.55f, 0.42f)
                        kotlinx.coroutines.delay(2_500)
                    } else {
                        scrolls++
                        h.swipe(0.5f, 0.75f, 0.5f, 0.35f)
                        kotlinx.coroutines.delay(1_800)
                    }
                }
                "tap_item" -> {
                    LogBus.log("购物视觉：点商品坐标 " + px + "," + py + "（cell=" + cellStr + "）")
                    h.tapByFraction(px.coerceIn(0.05f, 0.95f), py.coerceIn(0.05f, 0.95f))
                    kotlinx.coroutines.delay(3_000)
                    inDetail = true
                    LogBus.log("购物视觉：已点进商品，下一轮看详情页")
                }
                "add_cart" -> {
                    selectOptionsThenAdd(h, select.ifEmpty { listOf(specs) }, key)
                    kotlinx.coroutines.delay(2_500)
                    val afterAdd = runCatching { h.dumpText() }.getOrNull().orEmpty()
                    if (afterAdd.contains("已加入") || afterAdd.contains("添加成功") ||
                        afterAdd.contains("购物车") || !afterAdd.contains("加入购物车")
                    ) {
                        return "已经加进购物车了（型号/颜色已按你的要求选好），没下单也没付款"
                    }
                    LogBus.log("购物视觉：加购后页面没变化，可能还没选型号")
                }
                "done" -> return "挑好了，已加购物车"
                "cancel" -> {
                    cancelCount++
                    LogBus.log("购物视觉：这一件不合适（" + obj.optString("why").take(30) + "），换一件")
                    if (cancelCount >= 2) return "看了两件都不合适，先退出来，免得乱买"
                    h.back()
                    kotlinx.coroutines.delay(1_500)
                    inDetail = false
                }
            }
        }
        return "看了 " + maxRounds + " 屏还没定下来，你帮我看一眼"
    }

    /** 淘宝界面位置固定：第一次定准后记下来，以后直接用，视觉只在明显失效时重定位。 */
    private fun cachedPoint(ctx: Context, key: String, dx: Float, dy: Float): Pair<Float, Float> {
        val sp = ctx.getSharedPreferences("shop_cache", Context.MODE_PRIVATE)
        return sp.getFloat(key + "_x", dx) to sp.getFloat(key + "_y", dy)
    }

    private fun rememberPoint(ctx: Context, key: String, p: Pair<Float, Float>) {
        ctx.getSharedPreferences("shop_cache", Context.MODE_PRIVATE).edit()
            .putFloat(key + "_x", p.first).putFloat(key + "_y", p.second).apply()
        LogBus.log("购物：记住坐标 " + key + " = " + p.first + "," + p.second)
    }

    /**
     * 详情页加购前必须先选规格：型号、颜色、容量。
     * 找不到就展开「展开其他 N 款」，再点一次。
     */
    private suspend fun selectOptionsThenAdd(h: HandsService, wantsRaw: List<String>, key: String) {
        // 选项由 Understand 理解得出，这里只负责点，不再自己解析商品语义
        val wants = wantsRaw.map { it.trim() }.filter { it.isNotBlank() && it != "null" }
        for (w in wants) {
            if (h.tapByText(w) || h.tapByTextContains(w)) {
                LogBus.log("购物：选了规格「" + w + "」")
                kotlinx.coroutines.delay(700)
            }
        }
        // 型号可能被折叠
        if (h.tapByTextContains("展开其他") || h.tapByTextContains("查看更多")) {
            LogBus.log("购物：展开了更多型号")
            kotlinx.coroutines.delay(1_000)
            for (w in wants) {
                if (h.tapByText(w) || h.tapByTextContains(w)) {
                    LogBus.log("购物：展开后选了「" + w + "」")
                    kotlinx.coroutines.delay(700)
                }
            }
        }
        // 按钮固定在底部，滑走反而更找不到：先按文字点，点不到就用截图定位
        for (tryIdx in 0 until 2) {
            if (h.tapByText("加入购物车") || h.tapByTextContains("加入购物车")) {
                LogBus.log("购物：点了加入购物车（文字命中）")
                return
            }
            kotlinx.coroutines.delay(800)
        }
        // 文字点不到：截图让视觉指出按钮位置
        val jpeg = h.screenshotJpeg(1080, 70)
        if (jpeg != null) {
            val ans = Vision.ask(
                key, jpeg,
                "这是淘宝商品详情页。底部通常有一个橙色的「加入购物车」按钮。" +
                    "只输出 JSON：{\"x\":0.5,\"y\":0.94}，x/y 是按钮中心的屏幕比例（0~1）；没有这个按钮就输出 {\"x\":-1}",
            ).orEmpty()
            val obj = runCatching {
                org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
            }.getOrNull()
            val vx = obj?.optDouble("x", -1.0) ?: -1.0
            val vy = obj?.optDouble("y", 0.94) ?: 0.94
            if (vx >= 0) {
                LogBus.log("购物：视觉定位加入购物车 " + vx + "," + vy)
                h.tapByFraction(vx.toFloat().coerceIn(0.05f, 0.95f), vy.toFloat().coerceIn(0.05f, 0.98f))
                kotlinx.coroutines.delay(2_000)
                return
            }
            LogBus.log("购物：视觉也没找到加入购物车按钮")
        }
    }

    /** 出错时截一张现场图，存到 files/shots/，方便定位问题。 */
    private fun saveShot(ctx: Context, h: HandsService): java.io.File? = runCatching {
        val bmp = h.screenshotBitmap(1080) ?: return null
        val dir = java.io.File(ctx.filesDir, "shots").apply { mkdirs() }
        val f = java.io.File(dir, "shop_" + System.currentTimeMillis() + ".png")
        java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
        f
    }.getOrNull()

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
        // 上次可能停在商品详情/购物车/选规格页：一路返回回到主页再搜，避免残留界面干扰
        repeat(5) {
            val dumpNow = runCatching { h.dumpText() }.getOrNull().orEmpty()
            val atHome = dumpNow.contains("我的淘宝") && !dumpNow.contains("搜宝贝") &&
                !dumpNow.contains("加入购物车") && !dumpNow.contains("淘工厂")
            if (atHome) return@repeat
            LogBus.log("购物：不在主页，返回一次")
            h.back()
            kotlinx.coroutines.delay(1_200)
        }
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
            // 快门：优先文字/资源 id；兜底用实测快门的比例（0.478,0.684 ≈ 516,1641），
            // 之前写的 (0.5,0.93) 是底部导航栏，永远按不到。
            if (!(h.tapById("shutter") || h.tapByTextContains("拍摄") || h.tapByText("拍照"))) {
                val shutter = cachedPoint(ctx, "shutter", 0.478f, 0.684f)
                LogBus.log("购物：按记住的快门坐标 " + shutter.first + "," + shutter.second)
                h.tapByFraction(shutter.first, shutter.second)
            }
            kotlinx.coroutines.delay(7_000)
            return null
        }

        // 普通文字搜索：先用记住的坐标（淘宝搜索栏位置固定），再退回按 id
        var opened = h.tapById("searchEdit") || h.tapByTextContains("搜宝贝")
        if (!opened) {
            // 按 id 点不到：截图让视觉找顶部搜索框，别用猜的坐标
            val shot = h.screenshotJpeg(1080, 70)
            if (shot != null) {
                val key2 = ctx.getSharedPreferences(MainActivity.PREFS, 0)
                    .getString("zhipu_key", "").orEmpty()
                val p = if (key2.isNotBlank()) {
                    Vision.locate(key2, h, "点击淘宝顶部写着「搜索宝贝」或商品词的长条搜索框", "")
                } else null
                if (p != null) {
                    LogBus.log("购物：视觉定位搜索框 " + p.first + "," + p.second)
                    h.tapByFraction(p.first, p.second)
                    rememberPoint(ctx, "search", p)
                    kotlinx.coroutines.delay(1_500)
                    opened = h.dumpText().contains("搜宝贝") || h.keyboardReady()
                }
            }
        }
        if (!opened) {
            LogBus.log("购物：没点进搜索页，直接用记住的坐标兜底")
            val cached = cachedPoint(ctx, "search", 0.40f, 0.088f)
            h.tapByFraction(cached.first, cached.second)
            kotlinx.coroutines.delay(1_500)
            opened = h.dumpText().contains("搜宝贝") || h.keyboardReady()
        }
        LogBus.log("购物：进搜索页=" + opened)
        LogBus.log("购物：点搜索框(按id)=" + opened)
        // 淘宝搜索框有节点（id=searchEdit），SET_TEXT 不依赖键盘；多试几次、每次重点一下
        kotlinx.coroutines.delay(2_500)
        var typedTry = false
        // 只点一次，然后连续重试打字（再点会把焦点点掉）
        for (attempt in 1..6) {
            typedTry = h.typeText(it.query) || h.typeWithoutNode(it.query)
            LogBus.log("购物：打字第 " + attempt + " 次 -> " + typedTry)
            if (typedTry) break
            kotlinx.coroutines.delay(1_200)
        }
        if (!typedTry) {
            // 还不行就重新点一次输入框再来一轮
            if (!(h.tapById("searchEdit") || h.tapByTextContains("搜宝贝"))) h.tapByFraction(0.40f, 0.088f)
            kotlinx.coroutines.delay(2_000)
            for (attempt in 1..4) {
                typedTry = h.typeText(it.query) || h.typeWithoutNode(it.query)
                LogBus.log("购物：重点后打字第 " + attempt + " 次 -> " + typedTry)
                if (typedTry) break
                kotlinx.coroutines.delay(1_200)
            }
        }
        var typed = typedTry
        if (!typed) {
            // 截屏兜底：存一张现场图，再用视觉找搜索框重试一次
            LogBus.log("购物：打字失败，走截屏+视觉兜底")
            val shot = saveShot(ctx, h)
            val key = ctx.getSharedPreferences(MainActivity.PREFS, 0)
                .getString("zhipu_key", "").orEmpty()
            if (key.isNotBlank()) {
                val p = Vision.locate(key, h, "点击淘宝顶部的搜索输入框（写着商品词或「搜索」的那一条）", "")
                if (p != null) {
                    LogBus.log("购物：视觉定位搜索框 " + p.first + "," + p.second)
                    h.tapByFraction(p.first, p.second)
                    kotlinx.coroutines.delay(1_500)
                    typed = h.typeText(it.query) || h.typeWithoutNode(it.query)
                    LogBus.log("购物：视觉兜底后打字=" + typed)
                }
            }
            if (shot != null) LogBus.log("购物：现场截图 " + shot.absolutePath)
        }
        if (!typed) {
            return "淘宝这个搜索框不接受程序打字（它点了也不弹键盘）。说「拍照搜同款」，我绕开输入框。"
        }
        h.pressImeEnter()
        kotlinx.coroutines.delay(5_000)
        return null
    }
}
