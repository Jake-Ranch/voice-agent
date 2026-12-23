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

    /** 最近一次进入并核对过的商品详情标题（给多轮「补充规格」判断已买的货是否已满足要求）。 */
    @Volatile
    var lastDetailTitle: String = ""

    /** 最近一次购物车核对成功时看到的商品摘要（标题/规格/店铺 + 详情标题）。 */
    @Volatile
    var lastAddedSummary: String = ""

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
        // 注意：specs 为空就保持为空。以前这里兜底成整句 cmd，会被并进搜索词（「帮我买一包M3螺丝」进 query）
        // 同义重复（20mm / 20毫米）只留一个，避免搜索词变成「M3螺丝 20mm 十字 20毫米」
        val mm = Regex("(\\d+)\\s*mm", RegexOption.IGNORE_CASE).find(q)?.groupValues?.get(1)
        if (mm != null) {
            q = q.replace(Regex("\\s*" + mm + "\\s*毫米"), "").trim()
            q = q.replace(Regex("\\s*" + mm + "\\s*cm", RegexOption.IGNORE_CASE), "").trim()
        }
        if (q.isBlank()) return null
        return Intent(app.first, app.second, q, cameraFirst, specs, budget)
    }

    /** 从模型回复里抠出 JSON（它有时会带解释文字）。 */
    private fun extractJson(s: String): String? {
        val i = s.indexOf('{')
        val j = s.lastIndexOf('}')
        return if (i >= 0 && j > i) s.substring(i, j + 1) else null
    }

    // ───────────── 搜索结果页：按标题用 SpecMatch 直接挑（比只靠视觉看图可靠） ─────────────

    private data class ResultCard(val label: String, val x: Float, val y: Float)

    /** 从无障碍 dump 里解析商品卡片（形如「标题 5.90元 7000+人付款 (0.50,0.35) [可点]」）。 */
    private fun parseResultCards(dump: String): List<ResultCard> {
        val out = ArrayList<ResultCard>()
        val re = Regex("^\\s*(.+?)\\s*\\((\\d+\\.\\d+),(\\d+\\.\\d+)\\)\\s*(?:#[^\\s]+\\s*)?\\[可点\\]\\s*$")
        for (line in dump.split("\n")) {
            val m = re.find(line) ?: continue
            val label = m.groupValues[1].trim()
            val x = m.groupValues[2].toFloatOrNull() ?: continue
            val y = m.groupValues[3].toFloatOrNull() ?: continue
            if (!label.contains("元") && !label.contains("¥")) continue
            if (label.length < 8 || y < 0.15f || y > 0.97f) continue
            if (label.contains("加入购物车") || label.contains("领券购买")) continue
            out.add(ResultCard(label, x, y))
        }
        return out
    }

    /** 选最符合主人规格的一张卡：严格命中 > 含十字 > 含 M 直径 > 含螺丝；明确不符（内六角/M4/长度不对）直接跳过。 */
    private fun pickBestCard(cards: List<ResultCard>, wants: List<String>, exclude: Set<String>): ResultCard? {
        var best: ResultCard? = null
        var bestScore = -1
        for (c in cards) {
            if (exclude.any { c.label.contains(it) }) continue
            val v = SpecMatch.titleVerdict(c.label, wants)
            if (!v.matched) {
                LogBus.log("购物：跳过标题不符「" + c.label.take(22) + "」（" + v.reason + "）")
                continue
            }
            val key = SpecMatch.parseSpecKey(wants.joinToString(" "))
            var score = if (v.strictMatch) 10 else 0
            // 只有主人明确要求头型（如十字）时，标题里明确命中头型才加分
            if (key.head != null && v.missing.none { it.contains("头型") }) score += 6
            if (Regex("(?i)M\\d+").containsMatchIn(c.label)) score += 3
            if (c.label.contains("螺丝") || c.label.contains("螺栓")) score += 2
            if (score > bestScore) { bestScore = score; best = c }
        }
        return best
    }

    /** 详情页标题与主人的要求核对：只对“明确写着的冲突”报错，多规格列举（M1M2M3…M8）不误判。 */
    private fun detailMismatch(title: String, wants: List<String>): String {
        val key = SpecMatch.parseSpecKey(wants.joinToString(" "))
        // 头型：要十字时标题写内六角/梅花/一字 → 明确不符
        if (key.head?.contains("十字") == true) {
            val bad = Regex("内六角|内六方|梅花|一字|米字|六角孔|星形|三角").find(title)?.value
            if (bad != null) return "要求十字但商品是" + bad
        }
        // 直径：要求 M3，标题只写了一个别的直径 → 明确不符（M1M2M3…M8 这种多规格列举里含 M3 就不算）
        val wantDia = key.diameter
        if (wantDia != null) {
            val dias = Regex("(?i)m\\s*\\d+(?:\\.\\d+)?").findAll(title).map { "M" + it.value.trim().trimStart('M', 'm') }.toSet()
            if (dias.isNotEmpty() && wantDia !in dias && dias.size == 1) return "要求" + wantDia + "但商品是" + dias.first()
        }
        // 长度：要求 20mm，标题明确写了 M3*18 这种
        key.length?.let { wantLen ->
            val got = Regex("(?i)m\\d+(?:\\.\\d+)?\\s*[*x]\\s*(\\d+(?:\\.\\d+)?)").find(title)?.groupValues?.get(1)
            if (got != null && got != wantLen) return "要求长度" + wantLen + "mm但商品是" + got + "mm"
        }
        return ""
    }

    /** 从详情页 dump 里取商品标题（最长的那条像标题的文字）。 */
    private fun detailTitle(dump: String): String {
        return dump.split("\n").map { raw ->
            raw.trim()
                .replace(Regex("\\s*\\(\\d+\\.\\d+,\\d+\\.\\d+\\)"), "")
                .replace(Regex("\\s*#[^\\s]+"), "")
                .replace("[可点]", "").replace("[可输入]", "").trim()
        }.filter {
            it.length in 8..90 && (it.contains("螺丝") || it.contains("螺栓") || it.contains("手机壳") ||
                it.contains("钢化膜") || it.contains("十字") || it.contains("内六角") || it.contains("螺母") ||
                it.contains("套装") || it.contains("配件"))
        }.maxByOrNull { it.length } ?: ""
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
        val wants = (select + specs.split(Regex("[\\s,，、;；/]+")) + listOf(goal))
            .map { it.trim() }.filter { it.isNotBlank() && it != "null" }
        val prompt = "这是淘宝商品页截图。主人的要求：" + goal +
            "（规格：" + specs.ifBlank { "不限" } + "）。" +
            "只输出 JSON：{\"action\":\"tap_item|scroll|add_cart|done|cancel\",\"name\":\"要点的商品标题关键字（照抄图上文字，10~20字）\",\"x\":0.52,\"y\":0.61,\"why\":\"一句话\"}。" +
            "name 必须给（我们优先按文字点，比坐标准）；实在没有可抄的文字再省略。" +
            "x/y 用 0~1 的比例（屏幕宽/高的百分比，0.5 表示正中），必须是你要点的商品图片位置。" +
            "tap_item 给商品的图片或标题坐标(0~1)；本屏都不合适就 scroll 往下看；" +
            "已经在详情页且规格合适就 add_cart（只加购物车，绝不付款）；cancel 表示放弃。" +
            "头型必须对：要十字的，绝不能选标题/图片写着「内六角」「梅花」「一字」的商品；优先选标题写有「十字」和 M3、20mm 的。"
        var scrolls = 0
        var inDetail = false
        var cancelCount = 0
        var sameAction = ""
        var sameCount = 0
        var addAttempts = 0
        val excluded = HashSet<String>()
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
            // 搜索结果页：先按标题用 SpecMatch 直接挑（比让视觉看图片靠谱；标题明确不符就不点）
            if (!inDetail && pageNow.contains("元") && !pageNow.contains("加入购物车")) {
                val cards = parseResultCards(pageNow)
                if (cards.isNotEmpty()) {
                    val pick = pickBestCard(cards, wants, excluded)
                    if (pick != null) {
                        LogBus.log("购物：按标题选中「" + pick.label.take(40) + "」@" + pick.x + "," + pick.y)
                        h.tapByFraction(pick.x, pick.y)
                        val ready = waitDetail(h, 8_000)
                        val dAfter = runCatching { h.dumpText() }.getOrNull().orEmpty()
                        val title = detailTitle(dAfter)
                        if (title.isNotBlank()) lastDetailTitle = title
                        val bad = if (title.isNotBlank()) detailMismatch(title, wants) else ""
                        LogBus.log("购物：详情页就绪=" + ready + " 标题=" + title.take(40) + " 不符=" + bad)
                        if (ready && bad.isBlank()) {
                            addAttempts++
                            LogBus.log("购物：进对详情页，直接执行加购")
                            val outcome = addToCartVerified(h, key, goal, wants)
                            if (outcome != null) return outcome
                            LogBus.log("购物：加购未确认成功，退出详情重新选")
                        } else {
                            LogBus.log("购物：这家不对/没进详情（" + bad.ifBlank { "详情未就绪" } + "），退回去换一家")
                        }
                        excluded.add(pick.label.take(16))
                        runCatching { h.back() }
                        kotlinx.coroutines.delay(1_200)
                        return@repeat
                    }
                }
            }
            onLook()
            val jpeg = h.screenshotJpeg(1080, 70) ?: return "截不到图"
            val forcePick = scrolls >= 2
            val cardsNow = if (inDetail) emptyList() else parseResultCards(pageNow)
            val candHint = if (cardsNow.isNotEmpty()) "\n（当前屏候选：" + cardsNow.take(4).joinToString("；") { it.label.take(28) } + "。优先选标题含「十字」和 M3、20mm 的，内六角/梅花/一字的不选。）" else ""
            val ask = if (inDetail) {
                prompt + "\n（你现在在商品详情页：先核对规格/颜色/型号是否与主人要求一致，再看价格；" +
                    "一致就 add_cart，不一致就 cancel 并说明差在哪。）"
            } else if (forcePick) {
                prompt + candHint + "\n（重要：已经往下看过两屏了，不许再 scroll，必须从当前屏挑一个最合适的 tap_item。）"
            } else prompt + candHint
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
                    // 优先按模型抄的商品标题点（坐标常常落在两列商品之间的缝里）
                    val nm = obj.optString("name").trim().let { if (it == "null") "" else it }
                    val why = obj.optString("why").trim()
                    val keyword = nm.ifBlank { why }
                    var tappedItem = false
                    if (keyword.isNotBlank() && keyword.length in 2..40) {
                        // 真手势点标题（ACTION_CLICK 对淘宝列表项常返回成功但没反应）
                        val r = h.boundsOfText(keyword.take(10))
                        if (r != null) {
                            h.tapAt(r.exactCenterX(), r.exactCenterY())
                            tappedItem = true
                            LogBus.log("购物视觉：按文字点商品「" + keyword.take(20) + "」 " + r.exactCenterX() + "," + r.exactCenterY())
                        }
                        if (!tappedItem) tappedItem = h.tapByText(keyword) || h.tapByTextContains(keyword.take(12))
                    }
                    if (!tappedItem) {
                        LogBus.log("购物视觉：点商品坐标 " + px + "," + py + "（cell=" + cellStr + "）")
                        h.tapByFraction(px.coerceIn(0.05f, 0.95f), py.coerceIn(0.05f, 0.95f))
                    }
                    inDetail = waitDetail(h, 6_000)
                    val afterTapNow = runCatching { h.dumpText() }.getOrNull().orEmpty()
                    if (!inDetail && afterTapNow.contains("加入购物车") && afterTapNow.contains("宝贝详情")) inDetail = true
                    LogBus.log("购物视觉：点完是否进了详情页=" + inDetail)
                    if (inDetail) {
                        val title = detailTitle(afterTapNow)
                        if (title.isNotBlank()) lastDetailTitle = title
                        val bad = if (title.isNotBlank()) detailMismatch(title, wants) else ""
                        LogBus.log("购物：详情标题=" + title.take(40) + " 不符=" + bad)
                        if (bad.isNotBlank()) {
                            LogBus.log("购物：这家不符（" + bad + "），退回去换一家")
                            excluded.add(keyword.take(12))
                            runCatching { h.back() }
                            kotlinx.coroutines.delay(1_200)
                            inDetail = false
                            return@repeat
                        }
                        // 进了详情页就别再等视觉下指令了：直接按流程选规格 + 加购 + 核实
                        LogBus.log("购物：已进详情页，直接执行加购")
                        addAttempts++
                        val outcome = addToCartVerified(h, key, goal, wants)
                        if (outcome != null) return outcome
                        LogBus.log("购物：加购未确认成功，继续看页面")
                    }
                }
                "add_cart" -> {
                    addAttempts++
                    LogBus.log("购物：第 " + addAttempts + " 次尝试加入购物车")
                    val outcome = addToCartVerified(h, key, goal, wants)
                    if (outcome != null) return outcome
                    if (addAttempts >= 2) {
                        return "我点了加入购物车，但没能确认真的加进去了（没看到成功提示）。先停下，不再重复点，你看一眼购物车"
                    }
                    LogBus.log("购物：加购未确认成功，继续看当前页面")
                }
                "done" -> {
                    // 视觉说"挑好了"不等于已经加进购物车：走同一条核实过的加购流程
                    addAttempts++
                    val outcome = addToCartVerified(h, key, goal, wants)
                    if (outcome != null) return outcome
                    if (addAttempts >= 2) {
                        return "挑好了，但没能确认加进购物车。先停下，你看一眼购物车"
                    }
                }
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

    // 淘宝的成功提示有时是 toast（一两秒就消失），轮询抓它，别用页面文字猜
    private val CART_SUCCESS = listOf(
        "已加入购物车", "已添加到购物车", "成功加入购物车", "添加成功", "加入成功", "已在购物车",
        "加购成功", "加入购物车成功", "已加购", "已加入",
    )

    private val SPEC_NOISE = setOf("包邮", "旗舰店", "好评", "7天无理由", "大厂", "正品", "官方")

    /** 选规格浮层：既有「请选择/选择规格」标题，又有确定类按钮。 */
    private fun skuSheetOpen(h: HandsService): Boolean {
        val d = runCatching { h.dumpText() }.getOrNull().orEmpty()
        if (d.isBlank()) return false
        // 淘宝的选规格弹窗是独立窗口 #fm_sku_content：窗口里只有无文字节点，没有「确定/加入购物车」文字，
        // 所以看到这个窗口 id 就直接判定“弹窗开着”（不能再去要求 actionable）
        if (d.contains("fm_sku_content")) return true
        val titled = d.contains("fm_sku_content") ||
            d.contains("请选择") || d.contains("选择规格") || d.contains("选择 规格") ||
            d.contains("颜色分类") || d.contains("商品规格") || d.contains("尺码") || d.contains("规格分类") ||
            Regex("\\d+\\s*[*x×]\\s*\\d+\\s*[\\(\\[（]\\d+\\s*[个只]").containsMatchIn(d)
        val actionable = h.hasExactText("确定") || h.hasExactText("完成") ||
            h.hasExactText("加入购物车")
        return titled && actionable
    }

    /** 把模型给的规格拆成可点的候选词（整串 + 单词都试）。 */
    private fun specCandidates(wants: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in wants) {
            val s = raw.trim()
            if (s.isBlank() || s == "null") continue
            out.add(s)
            s.split(Regex("[\\s,，、;；/]+")).forEach { t ->
                if (t.length >= 2 && t !in SPEC_NOISE) out.add(t)
            }
        }
        return out.toList()
    }

    private fun specNote(wants: List<String>): String {
        val v = wants.map { it.trim() }.filter { it.isNotBlank() && it != "null" }
        return if (v.isEmpty()) "没下单也没付款" else "你说的规格：" + v.joinToString("/") + "；没下单也没付款"
    }

    /** 等详情页就绪：出现「加入购物车」按钮（之前固定只等 3 秒，详情还没加载完就点会点空）。 */
    private suspend fun waitDetail(h: HandsService, timeoutMs: Long = 8_000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val d = runCatching { h.dumpText() }.getOrNull().orEmpty()
            if (d.contains("加入购物车") && (d.contains("领券购买") || d.contains("立即购买") || d.contains("宝贝详情"))) return true
            kotlinx.coroutines.delay(400)
        }
        return false
    }

    /** 点详情页底部「加入购物车」：按无障碍节点中心点（实测文字节点 (561,2251) / 按钮中心 (562,2225) 都有效）。 */
    private suspend fun tapAddToCart(h: HandsService, key: String): Boolean {
        val r = h.boundsOfText("加入购物车")
        if (r != null && r.top > 1800) {
            h.tapAt(r.exactCenterX(), r.exactCenterY())
            LogBus.log("购物：点「加入购物车」节点中心 " + r.exactCenterX() + "," + r.exactCenterY())
            return true
        }
        val rd = h.boundsOfDescContains("加入购物车")
        if (rd != null && rd.top > 1800) {
            h.tapAt(rd.exactCenterX(), rd.exactCenterY())
            LogBus.log("购物：点「加入购物车」按钮中心 " + rd.exactCenterX() + "," + rd.exactCenterY())
            return true
        }
        if (h.tapExactText("加入购物车")) {
            LogBus.log("购物：点了加入购物车（文字精确命中）")
            return true
        }
        if (h.tapByTextContains("加入购物车")) {
            LogBus.log("购物：点了加入购物车（文字包含）")
            return true
        }
        // 兜底：截图让视觉指出按钮位置（不写默认坐标，避免模型照抄示例）
        val jpeg = h.screenshotJpeg(1080, 70)
        if (jpeg != null && key.isNotBlank()) {
            val ans = Vision.ask(
                key, jpeg,
                "这是淘宝商品详情页。请找到底部橙色的「加入购物车」按钮（不要选右边的「领券购买」）。" +
                    "只输出 JSON：{\"x\":按钮中心横向比例0~1,\"y\":按钮中心纵向比例0~1}；没有这个按钮就输出 {\"x\":-1}",
            ).orEmpty()
            val obj = runCatching {
                org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
            }.getOrNull()
            val vx = obj?.optDouble("x", -1.0) ?: -1.0
            val vy = obj?.optDouble("y", -1.0) ?: -1.0
            if (vx >= 0 && vy >= 0) {
                LogBus.log("购物：视觉定位加入购物车 " + vx + "," + vy)
                h.tapByFraction(vx.toFloat().coerceIn(0.05f, 0.95f), vy.toFloat().coerceIn(0.05f, 0.98f))
                return true
            }
            LogBus.log("购物：视觉也没找到加入购物车按钮")
        }
        return false
    }

    /**
     * 点“加入购物车”并核实真进去了。
     * 淘宝常见套路：点加购 → 弹出选规格浮层 → 选完再点一次加购 → 才真的进购物车。
     * 返回 null 表示还不确定、值得再来一轮；返回非空就是给主人的最终答复。
     */
    private suspend fun addToCartVerified(
        h: HandsService,
        key: String,
        goal: String,
        wantsRaw: List<String>,
    ): String? {
        val wants = wantsRaw.map { it.trim() }.filter { it.isNotBlank() && it != "null" }
        // 屏幕上已经有"已加入购物车"的证据：直接如实说，不再重复点（避免加两件）
        if (h.waitForAnyText(CART_SUCCESS, 300)) {
            return "已经加进购物车了（" + specNote(wants) + "）"
        }
        // 0) 浮层已经开着（有的商品点规格就会弹）：先选完再确认
        if (skuSheetOpen(h)) return resolveSkuSheet(h, key, goal, wants)
        // 等详情页真正就绪（出现「加入购物车」按钮）再点，否则点击可能落空
        if (!waitDetail(h, 8_000)) LogBus.log("购物：等详情页「加入购物车」出现超时，仍尝试点击")
        if (skuSheetOpen(h)) return resolveSkuSheet(h, key, goal, wants)
        if (!tapAddToCart(h, key)) {
            return "没找到「加入购物车」按钮，先停在这，你看一下是不是没进商品详情页"
        }
        // 等结果：成功提示(一闪而过) 或 规格浮层。实测弹窗约 1~2 秒出来；偶尔慢，给两轮共约 16 秒。
        var sheetUp = false
        var success = false
        for (tryTap in 0 until 2) {
            if (tryTap > 0) {
                if (skuSheetOpen(h)) { sheetUp = true; break }
                LogBus.log("购物：等了约 8 秒还没弹出规格窗或成功提示，再点一次加入购物车")
                kotlinx.coroutines.delay(300)
                tapAddToCart(h, key)
            }
            for (i in 0 until 20) {
                kotlinx.coroutines.delay(400)
                if (skuSheetOpen(h)) { sheetUp = true; break }
                if (h.waitForAnyText(CART_SUCCESS, 10)) { success = true; break }
            }
            if (success || sheetUp) break
        }
        if (success) return "已经加进购物车了（" + specNote(wants) + "）"
        if (sheetUp) return resolveSkuSheet(h, key, goal, wants)
        // 没有成功提示也没有规格浮层：打开购物车做实证核对，绝不凭感觉说加好了
        LogBus.log("购物：加购后没抓到成功提示")
        return verifyInCart(h, key, goal, wants)
    }

    /** 从 wants 拼出规格目标词：M3 + 20mm → "M3*20"（用 SpecMatch 统一解析，兼容 20毫米/M3×20 等写法）。 */
    private fun skuTargetText(wants: List<String>): String {
        SpecMatch.skuTargets(wants).firstOrNull()?.let { if (it.isNotBlank()) return it }
        val all = wants.joinToString(" ")
        val dia = Regex("(?i)(M\\d+(?:\\.\\d+)?)").find(all)?.groupValues?.get(1)?.uppercase()
        val len = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:mm|毫米)", RegexOption.IGNORE_CASE).find(all)?.groupValues?.get(1)
        if (dia != null && len != null) return dia + "*" + len
        // 没有 M 直径/长度这类数字规格时（手机壳/衣物常见）：颜色优先做目标
        Regex("黑色|白色|红色|蓝色|绿色|灰色|粉色|黄色|紫色|银色|金色|透明|米色|棕色").find(all)?.let { return it.value }
        val cand = wants.map { it.trim() }.filter { it.length in 2..20 && it != "null" && it !in SPEC_NOISE }
        return cand.maxByOrNull { it.length } ?: ""
    }

    private fun normSku(s: String): String = s.replace(" ", "").replace("×", "*").replace("x", "*").replace("X", "*")
        .replace("（", "(").replace("）", ")").uppercase()

    private fun sameSku(a: String, b: String): Boolean {
        val na = normSku(a); val nb = normSku(b)
        if (na.isBlank() || nb.isBlank()) return false
        return na == nb || na.contains(nb) || nb.contains(na)
    }

    /** 像不像一个规格词（M3*20 / M3x20 / M3×20 / M3）。 */
    private fun isSpecLike(s: String): Boolean =
        Regex("(?i)M\\d+(?:\\.\\d+)?\\s*[*x×]\\s*\\d+(?:\\.\\d+)?").containsMatchIn(s) ||
            Regex("(?i)^M\\d+(?:\\.\\d+)?$").matches(s.trim())

    /** 看规格弹窗顶部当前已选的规格是什么（视觉读图，如 M3*20）。读不准会重试一次；返回空串=未知。 */
    private suspend fun askCurrentSku(key: String, h: HandsService): String {
        for (tryIdx in 0 until 2) {
            val jpeg = h.screenshotJpeg(1080, 75) ?: return ""
            val prompt = if (tryIdx == 0)
                "这是淘宝的规格选择弹窗截图。请看弹窗最上方已经选中的规格：左侧商品图上有印着的大字规格（例如 M3*20），价格旁边有数量（如 50套）。" +
                    "只输出图上印的规格字样，不要输出商品标题、不要解释。只输出 JSON：{\"current\":\"M3*20\"}；看不出就 {\"current\":\"\"}。"
            else
                "只看截图最上方那个大号规格字样（例如 M3*20、1.6M3 这种），照抄出来，别抄标题。只输出 JSON：{\"current\":\"\"}。"
            val ans = Vision.ask(key, jpeg, prompt).orEmpty()
            val obj = runCatching {
                org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
            }.getOrNull()
            val cur = obj?.optString("current", "").orEmpty().trim()
            if (isSpecLike(cur)) return cur
            LogBus.log("购物：读当前规格第 " + (tryIdx + 1) + " 次没读准：" + cur.take(30))
        }
        return ""
    }

    /** 在规格弹窗里找底部「加入购物车」按钮（不同商品弹窗高度/布局不同，靠视觉定位更稳）。 */
    private suspend fun locateSheetAddButton(key: String, h: HandsService): Pair<Float, Float>? {
        if (key.isBlank()) return null
        val jpeg = h.screenshotJpeg(1080, 75) ?: return null
        val ans = Vision.ask(
            key, jpeg,
            "这是淘宝的选规格弹窗截图。弹窗最底部有一条橙色按钮，通常写着「加入购物车」（有的写「确定」）。" +
                "请给出这个底部橙色按钮中心的屏幕比例坐标：只输出 JSON：{\"x\":0.5,\"y\":0.94}；找不到就输出 {\"x\":-1}。",
        ).orEmpty()
        LogBus.log("视觉找规格窗加购按钮：" + ans.replace("\n", " ").take(80))
        val obj = runCatching {
            org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
        }.getOrNull() ?: return null
        val x = obj.optDouble("x", -1.0); val y = obj.optDouble("y", -1.0)
        if (x < 0 || y < 0 || x > 1 || y > 1) return null
        return x.toFloat() to y.toFloat()
    }

    /** 在当前屏的规格选项列表里找目标（只找列表选项，不点顶部当前已选大图）。 */
    private suspend fun locateSkuOption(key: String, h: HandsService, target: String): Pair<Float, Float>? {
        val jpeg = h.screenshotJpeg(1080, 75) ?: return null
        val ans = Vision.ask(
            key, jpeg,
            "这是淘宝的规格选择弹窗截图。弹窗下半部分是规格选项列表，两列布局：左列选项中心 x≈0.26，右列选项中心 x≈0.74；" +
                "每个选项由左边小图 + 右边文字（如 M1.6*4 (50个)）组成；顶部大图和价格是当前已选规格，不算选项。" +
                "请判断选项列表中是否有「" + target + "」这一项（写法可能是 M3*20、M3x20、M3×20、M3*20(200个)）。" +
                "有就输出 JSON：{\"found\":true,\"x\":0.26,\"y\":0.6}（x/y 是该选项中心点屏幕比例：左列填约 0.26、右列填约 0.74）；没有就只输出 {\"found\":false}。",
        ).orEmpty()
        LogBus.log("视觉找规格「" + target + "」：" + ans.replace("\n", " ").take(100))
        val obj = runCatching {
            org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
        }.getOrNull() ?: return null
        if (!obj.optBoolean("found", false)) return null
        val x = obj.optDouble("x", -1.0); val y = obj.optDouble("y", -1.0)
        if (x < 0 || y < 0 || x > 1 || y > 1) return null
        return x.toFloat() to y.toFloat()
    }

    /**
     * 处理选规格浮层：选规格 → 点加入购物车 → 核实。
     * 淘宝的规格弹窗（#fm_sku_content）文字不进无障碍树，只能截图让视觉找目标规格并滚动。
     */
    private suspend fun resolveSkuSheet(
        h: HandsService,
        key: String,
        goal: String,
        wants: List<String>,
    ): String? {
        LogBus.log("购物：处理选规格浮层（#fm_sku_content）")
        val target = skuTargetText(wants)
        // 1) 先核对「弹窗顶部当前已选规格」是不是就是目标：搜索词带规格时淘宝常已默认选中目标规格
        //    （如搜 M3螺丝 20mm 十字 → 弹窗顶部就是 M3*20），这时不用滚动找、更不会点错
        var selected = false
        if (target.isNotBlank() && key.isNotBlank()) {
            val cur = askCurrentSku(key, h)
            LogBus.log("购物：规格弹窗当前已选=" + cur + " 目标=" + target)
            if (sameSku(cur, target)) selected = true
        }
        // 2) 当前不是目标（或读不出来）：视觉滚动找选项→点→再读顶部已选复核，确认是目标才去加购
        //    （只点列表选项；点错规格时只改选中项、不提交，复核不通过就继续找，绝不带错规格加购）
        if (!selected && target.isNotBlank() && key.isNotBlank()) {
            for (round in 0..9) {
                val p = locateSkuOption(key, h, target)
                if (p != null) {
                    // 模型给的 x 偶尔落在两列中间的空隙：同一行再试左/右列中心各一次（每次都用顶部已选复核）
                    val tries = LinkedHashSet<Pair<Float, Float>>()
                    tries.add(p.first to p.second)
                    when {
                        p.first in 0.38f..0.62f -> { tries.add(0.26f to p.second); tries.add(0.74f to p.second) }
                        p.first < 0.5f -> tries.add(0.74f to p.second)
                        else -> tries.add(0.26f to p.second)
                    }
                    for ((tx, ty) in tries) {
                        h.tapByFraction(tx, ty)
                        LogBus.log("购物：点了候选规格坐标 " + tx + "," + ty + "，复核当前已选…")
                        kotlinx.coroutines.delay(900)
                        val cur2 = askCurrentSku(key, h)
                        LogBus.log("购物：点完复核当前已选=" + cur2)
                        if (sameSku(cur2, target)) { selected = true; break }
                        if (isSpecLike(cur2)) LogBus.log("购物：点到的是「" + cur2 + "」不是目标，继续找")
                        else LogBus.log("购物：复核没读准，继续找（不会带未确认的规格加购）")
                    }
                    if (selected) break
                }
                LogBus.log("购物：当前屏没看到规格选项「" + target + "」，往下滚（第 " + (round + 1) + " 次）")
                h.swipe(0.5f, 0.66f, 0.5f, 0.30f)
                kotlinx.coroutines.delay(1_100)
            }
            if (!selected) {
                LogBus.log("购物：滚了 9 屏视觉也没看到规格「" + target + "」")
                val still = wants.joinToString("/").ifBlank { "还没给" }
                // 没选到目标就点加购会买错规格：退出来问主人，不瞎买
                runCatching { h.back() }
                kotlinx.coroutines.delay(800)
                return "规格弹窗里没找到「" + target + "」这个规格，我没乱加。你说的规格：" + still + "，要不要换一家或换个说法？"
            }
        }
        // 3) 点弹窗底部「加入购物车」：不同商品弹窗高度/布局不一样，(0.5,0.925) 只当第一选择。
        //    没关就先复核当前已选仍是目标（防误触改规格），再用视觉定位底部橙色按钮点第二次。
        var added = false
        for (tryAdd in 0 until 2) {
            if (tryAdd == 1) {
                if (!skuSheetOpen(h)) { added = true; break }
                val curNow = askCurrentSku(key, h)
                if (!sameSku(curNow, target)) {
                    LogBus.log("购物：第一次没点中加购，且当前已选不是目标了（" + curNow + "），不再盲点")
                    return "规格弹窗还开着，加购没确认成功（第一次点偏了，当前已选：" + curNow.ifBlank { "读不准" } + "）。先停在这，你看一眼"
                }
                val p = locateSheetAddButton(key, h)
                if (p != null) {
                    h.tapByFraction(p.first, p.second)
                    LogBus.log("购物：视觉定位规格窗「加入购物车」按钮 " + p.first + "," + p.second)
                } else {
                    h.tapByFraction(0.5f, 0.94f)
                    LogBus.log("购物：视觉没定位到按钮，试 (0.5,0.94)")
                }
            } else {
                h.tapByFraction(0.5f, 0.925f)
                LogBus.log("购物：点规格窗底部「加入购物车」（0.5,0.925）")
            }
            for (i in 0 until 12) {
                kotlinx.coroutines.delay(400)
                if (h.waitForAnyText(CART_SUCCESS, 10)) { added = true; LogBus.log("购物：看到加购成功提示"); break }
                if (!skuSheetOpen(h)) { added = true; LogBus.log("购物：规格弹窗已关闭（加购已提交）"); break }
            }
            if (added) break
        }
        if (!added) {
            val still = wants.joinToString("/").ifBlank { "还没给" }
            return "规格弹窗还开着，加购没确认成功。先停在这，你看一眼（规格：" + still + "）"
        }
        LogBus.log("购物：加购已提交，去购物车核对是否真的加进去了")
        return verifyInCart(h, key, goal, wants)
    }

    /** 在选规格浮层里逐个点主人要的规格；文字点不到就用带网格的截图让视觉找。 */
    private suspend fun selectSkuSheet(h: HandsService, key: String, wants: List<String>) {
        // 先按「型号+长度」这种组合去匹配（如 M3*20(200个)），别让候选词 "M3" 误点到 M3*18
        if (scrollPickSkuByTokens(h, wants)) return
        for (v in specCandidates(wants)) {
            if (h.tapExactText(v)) {
                LogBus.log("购物：浮层选「" + v + "」")
                kotlinx.coroutines.delay(600)
                continue
            }
            if (h.tapByTextContains(v)) {
                LogBus.log("购物：浮层选含「" + v + "」的选项")
                kotlinx.coroutines.delay(600)
                continue
            }
            val p = Vision.locateText(key, h, v, "淘宝选规格弹窗")
            if (p != null) {
                h.tapByFraction(p.first, p.second)
                LogBus.log("购物：视觉选「" + v + "」 " + p.first + "," + p.second)
                kotlinx.coroutines.delay(600)
            } else {
                LogBus.log("购物：浮层里没找到规格「" + v + "」")
            }
        }
    }

    /**
     * 规格很多（例如 282 个 M1~M8 螺丝选项）时：按「M3 + 20mm」组合出「M3*20」，
     * 在浮层里向下滚动查找并点选；找不到返回 false 交给其他方式。
     */
    private suspend fun scrollPickSkuByTokens(h: HandsService, wants: List<String>): Boolean {
        val all = wants.joinToString(" ")
        val dia = Regex("(?i)(M\\d+(?:\\.\\d+)?)").find(all)?.groupValues?.get(1)?.uppercase() ?: return false
        val len = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:mm|毫米)", RegexOption.IGNORE_CASE).find(all)?.groupValues?.get(1)
            ?: Regex("(?i)" + Regex.escape(dia) + "\\s*[*x×]\\s*(\\d+(?:\\.\\d+)?)").find(all)?.groupValues?.get(1)
        val pat = if (len != null) Regex("(?i)" + Regex.escape(dia) + "\\s*[*x×]\\s*" + Regex.escape(len) + "(?![0-9.])")
        else Regex("(?i)" + Regex.escape(dia) + "\\s*[*x×]")
        LogBus.log("购物：按规格组合查找 " + dia + (len?.let { "*" + it } ?: "") + "（向下滚动浮层）")
        for (i in 0..10) {
            val d = runCatching { h.dumpText() }.getOrNull().orEmpty()
            if (!skuSheetOpen(h)) {
                LogBus.log("购物：规格浮层已经不在，停止滚动查找")
                return false
            }
            val m = pat.find(d)
            if (m != null) {
                // 取出这一行完整的选项文字（去掉后面的坐标/标记）
                val line = d.split("\n").firstOrNull { pat.containsMatchIn(it) }.orEmpty()
                val label = line.trim()
                    .replace(Regex("\\s*\\(\\d+\\.\\d+,\\d+\\.\\d+\\)\\s*$"), "")
                    .replace(Regex("\\s*#[^\\s]+"), "")
                    .replace("[可点]", "").trim()
                val hit = m.value.trimEnd('(').trim()
                LogBus.log("购物：找到规格选项「" + label + "」（第 " + (i + 1) + " 屏）")
                val r = h.boundsOfText(hit)
                if (r != null) {
                    h.tapAt(r.exactCenterX(), r.exactCenterY())
                    LogBus.log("购物：点选规格坐标 " + r.exactCenterX() + "," + r.exactCenterY())
                    kotlinx.coroutines.delay(900)
                    return true
                }
                if (h.tapByText(label) || h.tapByText(hit)) {
                    LogBus.log("购物：点选规格文字「" + label + "」")
                    kotlinx.coroutines.delay(900)
                    return true
                }
                LogBus.log("购物：找到文字但点不到「" + label + "」")
            }
            h.swipe(0.5f, 0.68f, 0.5f, 0.32f)
            kotlinx.coroutines.delay(1_300)
        }
        LogBus.log("购物：滚动 10 屏没找到规格 " + dia + (len?.let { "*" + it } ?: ""))
        return false
    }

    /**
     * 打开购物车，用「文本关键词 + 视觉看列表」核对商品是否真的在里面。
     * 返回最终答复（成功/失败都如实说），页面停在购物车方便主人自己确认。
     */
    /** 打开购物车入口：详情页右上角购物车图标（contentDescription 含「购物车」）→ 首页底部「购物车」标签 → 视觉兜底。 */
    private suspend fun tapCartEntry(h: HandsService, key: String): Boolean {
        // ① 详情页右上角：desc 形如「购物车，按钮」，范围在屏幕上部；底部「加入购物车」按钮排除
        val rd = h.boundsOfDescContains("购物车")
        if (rd != null && rd.top < 600 && rd.width() > 0) {
            h.tapAt(rd.exactCenterX(), rd.exactCenterY())
            LogBus.log("购物：点右上角购物车图标 " + rd.exactCenterX() + "," + rd.exactCenterY())
            return true
        }
        // ② 首页/购物车页底部「购物车」标签（在屏幕底部）
        val rt = h.boundsOfText("购物车")
        if (rt != null && rt.top > 2000) {
            h.tapAt(rt.exactCenterX(), rt.exactCenterY())
            LogBus.log("购物：点底部「购物车」标签 " + rt.exactCenterX() + "," + rt.exactCenterY())
            return true
        }
        // ③ 详情页按实测位置：右上角图标中心 (928,156) ≈ (0.86, 0.065)
        val d = runCatching { h.dumpText() }.getOrNull().orEmpty()
        if (d.contains("加入购物车")) {
            h.tapByFraction(0.86f, 0.065f)
            LogBus.log("购物：按坐标点右上角购物车图标（0.86,0.065）")
            return true
        }
        if (h.tapByDescContains("购物车", excludeText = "加入购物车")) return true
        if (h.tapExactText("购物车")) return true
        // ④ 视觉兜底
        val p = Vision.locateText(key, h, "购物车", "淘宝页面顶部右侧的购物车图标（不是加入购物车按钮）")
        if (p != null) {
            h.tapByFraction(p.first, p.second)
            LogBus.log("购物：视觉定位购物车入口 " + p.first + "," + p.second)
            return true
        }
        return false
    }

    private suspend fun verifyInCart(
        h: HandsService,
        key: String,
        goal: String,
        wants: List<String>,
    ): String? {
        LogBus.log("购物：去购物车核对是否真的加进去了")
        val opened = tapCartEntry(h, key)
        if (!opened) {
            return "我点了加入购物车，但没抓到成功提示，也没找到购物车入口。先停在这，你确认一下"
        }
        kotlinx.coroutines.delay(2_800)
        val cart = runCatching { h.dumpText() }.getOrNull().orEmpty()
        // 淘宝购物车是 weex 自绘页（#icart_weex_root_view），商品文字不进无障碍树；认页面结构而不是商品文字
        val looksCart = cart.contains("icart_weex_root_view") || cart.contains("购物车 (") ||
            cart.contains("购物车(") || cart.contains("全选") || cart.contains("合计") || cart.contains("结算") ||
            (cart.contains("购物车") && cart.contains("开店") )
        LogBus.log("购物：购物车页面=" + looksCart)
        if (!looksCart) {
            // 没进购物车（可能点歪了）：别再乱点，如实说
            return "我点了加入购物车，但没确认成功（购物车页面没打开）。先停在这，你看一眼"
        }
        // 购物车页文字读不到：截图让视觉按商品/规格/店铺核对
        var visionHit: Boolean? = null
        var evidence = ""
        var visionTried = false
        if (key.isNotBlank()) {
            val jpeg = h.screenshotJpeg(1080, 70)
            if (jpeg != null) {
                visionTried = true
                val spec = wants.joinToString(" ").trim()
                val wantLine = if (spec.isNotBlank()) "目标规格：" + spec + "。" else ""
                val ans = Vision.ask(
                    key, jpeg,
                    "这是淘宝购物车页面截图。目标商品：" + goal + "。" + wantLine + "\n" +
                        "只看购物车列表最上面第一件商品（最新加入的那件，通常在第一个店铺分组里的第一行）。" +
                        "它的标题/规格行/店铺是否与目标一致（规格要对得上）？\n" +
                        "只输出 JSON：{\"in_cart\":true 或 false,\"evidence\":\"最上面第一件商品的标题+规格+店铺（照抄）\"}",
                ).orEmpty()
                val obj = runCatching {
                    org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
                }.getOrNull()
                if (obj != null) {
                    visionHit = obj.optBoolean("in_cart", false)
                    evidence = obj.optString("evidence").take(80)
                }
                LogBus.log("购物：购物车视觉核对 -> " + visionHit + " " + evidence)
            }
        }
        if (visionHit == true) {
            lastAddedSummary = (evidence + " " + lastDetailTitle).trim()
            LogBus.log("购物：购物车核对通过，商品摘要 -> " + lastAddedSummary.take(80))
            return "已经加进购物车了，我在购物车里核对到了（" + evidence + "；" + specNote(wants) + "）"
        }
        if (visionHit == false) {
            return "购物车里没看到这件商品，等于没加成功。我先停下，别重复点，你确认一下规格"
        }
        if (!visionTried) return "加购提交了，但购物车画面核对不了（没有视觉密钥）。先停在这，你看一眼"
        return "购物车打开了，但视觉没给出明确结果。先停在这，你看一眼购物车确认一下"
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
        // 注意：淘宝主页本身就有「淘工厂」，不能用它来判断“不在主页”（之前就是这个 bug 导致连按 5 次返回）
        var homeTries = 0
        while (homeTries < 6) {
            if (h.currentPackage() != it.pkg) {
                LogBus.log("购物：当前不在目标 App（" + h.currentPackage() + "），重新拉起")
                runCatching { ctx.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                kotlinx.coroutines.delay(2_500)
            }
            val dumpNow = runCatching { h.dumpText() }.getOrNull().orEmpty()
            // 「淘工厂」是淘宝主页才有的图标（不是“不在主页”的标志，之前写反过一次）；
            // 搜索结果页、详情页底部也有「我的淘宝」，所以必须同时认主页专属标志
            val homeMark = dumpNow.contains("淘工厂") || (dumpNow.contains("推荐") && dumpNow.contains("关注"))
            val atHome = dumpNow.contains("我的淘宝") && homeMark && !dumpNow.contains("搜宝贝") &&
                !dumpNow.contains("加入购物车") && !dumpNow.contains("立即购买") &&
                !dumpNow.contains("确认订单")
            if (atHome) break
            LogBus.log("购物：不在主页，返回一次")
            h.back()
            kotlinx.coroutines.delay(1_200)
            homeTries++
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

        // 普通文字搜索：按主页搜索栏的真实 id 点击（home 页是 search_bar_container / search_view，
        // 搜索页里才是 searchEdit），逐个试，点完立刻验证有没有进搜索页
        var opened = false
        for (barId in listOf("search_bar_container", "search_view", "searchEdit")) {
            // 先取节点中心做坐标点击（ACTION_CLICK 对淘宝自绘搜索栏有时无效）
            val c = h.centerOfId(barId)
            if (c != null) {
                h.tapAt(c.first, c.second)
                LogBus.log("购物：点搜索栏 " + barId + " 中心 " + c.first + "," + c.second)
                kotlinx.coroutines.delay(1_500)
                if (h.dumpText().contains("搜宝贝") || h.keyboardReady()) {
                    opened = true
                    val (sw0, sh0) = h.screenSize()
                    rememberPoint(ctx, "search", (c.first / sw0) to (c.second / sh0))
                    break
                }
            }
            if (h.tapById(barId)) {
                kotlinx.coroutines.delay(1_500)
                if (h.dumpText().contains("搜宝贝") || h.keyboardReady()) {
                    opened = true
                    LogBus.log("购物：点搜索框命中 id " + barId)
                    break
                }
            }
        }
        if (!opened) opened = h.tapByTextContains("搜宝贝")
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
            // 实测：搜索栏中心大约 (0.46, 0.113)（1080 宽屏 = 497,271）；0.40/0.088 偏高，点在边缘上打不开
            val cached = cachedPoint(ctx, "search", 0.46f, 0.113f)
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
