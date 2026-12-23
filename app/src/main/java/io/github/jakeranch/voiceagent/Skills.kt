package io.github.jakeranch.voiceagent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

/**
 * 固定套路技能：微信发消息 / 微信发文件 / 打车 / 地铁查询。
 * 走无障碍控件而不是让大模型瞎猜坐标，成功率高、速度快；
 * 任何一步失败都返回原因字符串，由 AgentService 决定是否退回大模型流程。
 */
object Skills {

    private fun hands(): HandsService? = HandsService.instance

    /** 在当前屏幕点“搜索”入口（微信首页 / 通讯录）。 */
    private fun tapSearch(h: HandsService): Boolean {
        if (h.tapById("search")) return true
        if (h.tapByText("搜索")) return true
        // 顶部右侧放大镜（无文字时按坐标兜底）
        return h.tapByFraction(0.90f, 0.06f)
    }

    /**
     * 打开微信并进入与某人的聊天窗口。
     * 成功返回 null，失败返回原因。
     */
    suspend fun openWeChatChat(contact: String): String? {
        val h = hands() ?: return "无障碍服务没开"
        if (h.currentPackage() != "com.tencent.mm") {
            h.openApp("微信")?.let { return "打不开微信：${it}" }
            delay(2500)
        }
        if (h.currentPackage() != "com.tencent.mm") return "微信没到前台"
        // 已经在某个聊天里（底部有输入框且标题含联系人）
        if (h.findInputBox() != null && h.hasText(contact)) return null
        // 回到微信首页
        repeat(3) {
            if (h.hasText("微信") && h.hasText("通讯录")) return@repeat
            h.back(); delay(600)
        }
        if (!tapSearch(h)) return "找不到微信搜索入口"
        delay(1200)
        if (h.findInputBox() == null) {
            // 有的版本要先点搜索框
            h.tapByFraction(0.4f, 0.09f); delay(600)
        }
        if (h.findInputBox() == null) return "搜索框没出现"
        if (!h.typeText(contact)) return "搜不到输入框"
        delay(1600)
        // 搜索结果里的联系人
        if (!h.tapByText(contact)) {
            // 再点一次搜索结果第一行
            if (!h.tapByFraction(0.5f, 0.22f)) return "没搜到联系人：${contact}"
        }
        delay(2200)
        if (h.findInputBox() == null) return "没进到聊天界面"
        return null
    }

    /** 给某人发一条消息（send=true 时自动点发送）。 */
    suspend fun wechatSendMessage(contact: String, message: String, send: Boolean): String? {
        val h = hands() ?: return "无障碍服务没开"
        val err = openWeChatChat(contact)
        if (err != null) return err
        if (!h.typeText(message)) return "消息输不进去"
        delay(700)
        if (!send) return null
        if (!h.pressSend()) return "找不到发送按钮"
        delay(1200)
        val probe = message.take(4)
        return if (probe.isNotEmpty() && h.hasText(probe)) null else "消息好像没发出去"
    }

    /** 把手机里的一个文件发给某人：聊天框“+”→ 文件 → 选文件 → 发送。 */
    suspend fun wechatSendFile(contact: String, fileName: String): String? {
        val h = hands() ?: return "无障碍服务没开"
        val err = openWeChatChat(contact)
        if (err != null) return err
        // 打开“+”面板
        var opened = h.tapById("plus")
        if (!opened) opened = h.tapByText("更多功能")
        if (!opened) opened = h.tapByFraction(0.955f, 0.115f) // 右上角 +
        delay(1200)
        if (!h.tapByText("文件")) {
            if (!h.tapByTextContains("文件")) return "聊天面板里找不到“文件”"
        }
        delay(2500)
        // 现在应该是系统文件选择器 / 微信文件选择器
        if (h.hasText(fileName)) {
            h.tapByText(fileName)
        } else {
            // 用选择器搜索
            if (h.tapById("search") || h.tapByText("搜索")) {
                delay(800)
                if (h.findInputBox() != null) {
                    h.typeText(fileName)
                    delay(1500)
                }
            }
            if (!h.tapByText(fileName) && !h.tapByTextContains("1129") && !h.tapByTextContains(fileName.take(4))) {
                return "文件选择器里找不到「${fileName}」"
            }
        }
        delay(1800)
        // 微信会弹“发送”确认
        if (h.findInputBox() == null) {
            if (!h.pressSend() && !h.tapByText("发送")) return "文件没发出去（找不到发送）"
        }
        delay(1500)
        return null
    }

    /** 视觉版：把微信拉到前台并进入和某人的聊天。 */
    private suspend fun openChatVision(key: String, h: HandsService, contact: String): Boolean {
        if (h.currentPackage() != "com.tencent.mm") {
            h.openApp("微信")
            delay(3_000)
        }
        h.resetWeChat()
        delay(1_500)
        // 兜底：resetWeChat 之后必须真的在微信里，否则后面会把别的 App 当成微信（曾把短信当成聊天）
        if (h.currentPackage() != "com.tencent.mm") {
            LogBus.log("resetWeChat 后不在微信，强制重开：" + h.currentPackage())
            h.openApp("微信")
            delay(3_000)
            if (h.currentPackage() != "com.tencent.mm") {
                LogBus.log("打不开微信，放弃这次操作")
                return false
            }
        }
        var backTries = 0
        while (backTries < 4) {
            val home = Vision.decide(key, h, "判断当前是不是微信的主界面（底部有 微信/通讯录/发现/我 四个标签）", "")
            if (home?.optString("action") == "done") break
            LogBus.log("不在微信主界面，返回一次（" + (backTries + 1) + "）")
            h.back()
            backTries++
            delay(1_300)
        }
        delay(600)
        var ctx = ""
        for (i in 0 until 3) {
            if (aborted()) return false
            val obj = Vision.decide(key, h, "在微信里找到并点开和“" + contact + "”的聊天", ctx) ?: break
            if (obj.optString("action") == "done") return true
            val cell = obj.optString("cell")
            if (cell.isBlank()) break
            val pos = Vision.parseCell(cell) ?: break
            h.tapByFraction(pos.first, pos.second)
            ctx += "点了" + cell + "；"
            delay(2_000)
            if (h.currentPackage() != "com.tencent.mm") {
                LogBus.log("点完跑出微信了（" + h.currentPackage() + "），退回")
                h.back()
                delay(1_200)
                continue
            }
            val chk = Vision.decide(key, h, "判断现在是不是在聊天窗口里（底部有输入框和发送按钮；如果显示的是资料页、朋友圈或通讯录就算不是）", ctx)
            if (chk?.optString("action") == "done") return true
        }
        return false
    }

    private fun visionKey(h: HandsService): String =
        h.getSharedPreferences(MainActivity.PREFS, 0).getString("zhipu_key", "").orEmpty()

    /**
     * 微信发消息（视觉版）：找聊天 → 点输入框 → 打字（控件树/无障碍输入/长按粘贴三路）→ 发送。
     */
    suspend fun wechatSendVision(contact: String, message: String, send: Boolean): String? {
        val h = hands() ?: return "无障碍没开"
        val key = visionKey(h)
        if (key.isBlank()) return "没有视觉模型密钥"
        if (!openChatVision(key, h, contact)) return "没能打开和" + contact + "的聊天"
        delay(800)
        if (h.currentPackage() != "com.tencent.mm") return "不在微信里，停止发送"
        // 点输入框（键盘未弹出时输入行在 0.94）
        h.tapByFraction(0.38f, 0.940f)
        delay(1_600)
        // 长按前再确认一次：不在微信就绝不长按，否则长按会落到桌面上触发「编辑/卸载」弹窗
        if (h.currentPackage() != "com.tencent.mm") {
            LogBus.log("微信发送：输入前跑出了微信（" + h.currentPackage() + "），中止")
            return "聊天窗口没打开，我停手了"
        }
        // 剪贴板 + 长按 → 全选 → 粘贴（键盘弹出后输入行在 0.55）
        var typed = h.typeText(message) || h.typeWithoutNode(message)
        if (!typed) typed = h.pasteViaMenu(message, 0.38f, 0.550f)
        if (!typed) typed = h.pasteViaMenu(message, 0.38f, 0.930f)
        if (!typed) {
            h.back()
            delay(800)
            h.tapByFraction(0.38f, 0.940f)
            delay(1_200)
            typed = h.pasteViaMenu(message, 0.38f, 0.550f) || h.pasteViaMenu(message, 0.38f, 0.930f)
        }
        LogBus.log("微信输入：" + typed)
        if (!typed) return "消息没能输入到微信"
        delay(900)
        if (!send) return null
        var sent = h.sendViaIme()
        delay(800)
        if (!sent) {
            h.tapByFraction(0.915f, 0.548f)
            delay(1_200)
        }
        return null
    }

    /**
     * 微信发文件（视觉版）：聊天 → 「+」→「文件」→ 选择器里按名字点 → 发送。
     */
    suspend fun wechatSendFileVision(contact: String, fileName: String): String? {
        val h = hands() ?: return "无障碍没开"
        val key = visionKey(h)
        if (key.isBlank()) return "没有视觉模型密钥"
        if (!openChatVision(key, h, contact)) return "没能打开和" + contact + "的聊天"
        delay(800)
        h.tapByFraction(0.5f, 0.5f)
        delay(600)
        // 右下角「+」：没弹出面板就再点一次，绝不在别的界面乱找「文件」
        var panel = false
        for (t in 0 until 2) {
            h.tapByFraction(0.925f, 0.945f)
            delay(1_500)
            val jpeg = h.screenshotJpeg(1080, 70) ?: ByteArray(0)
            val ans = Vision.ask(
                key, jpeg,
                "这是微信聊天页。右下角的附件面板（有 图片、文件、位置 等圆图标）打开了吗？只回答 是 或 否。",
            )?.trim().orEmpty()
            LogBus.log("微信发文件：附件面板=" + ans)
            if (ans.contains("是")) { panel = true; break }
            h.back()
            delay(1_000)
        }
        if (!panel) return "微信附件面板没打开"
        val located = if (h.tapByText("文件")) null else Vision.locate(key, h, "在微信附件面板里点击『文件』", "")
        if (located != null) h.tapByFraction(located.first, located.second)
        delay(2_500)
        if (h.currentPackage() != "com.tencent.mm" && !h.currentPackage().contains("documentsui")) {
            LogBus.log("微信发文件：点完文件跑到了 " + h.currentPackage())
        }
        delay(2_500)
        if (!h.tapByText(fileName) && !h.tapByTextContains(fileName.take(6))) {
            if (h.tapById("search") || h.tapByText("搜索")) {
                delay(800)
                h.typeText(fileName)
                delay(1_500)
            }
            if (!h.tapByText(fileName) && !h.tapByTextContains(fileName.take(6))) {
                return "文件选择器里找不到「" + fileName + "」"
            }
        }
        delay(2_000)
        if (!h.pressSend()) h.tapByText("发送")
        delay(1_500)
        return null
    }

    /**
     * 打车（高德）：打开到目的地的路线页 → 点「打车」→ 停在叫车前，把预估价格/时间读给主人。
     * 绝不代替主人点「呼叫」。
     */
    suspend fun taxiPreview(destName: String): String? {
        val h = hands() ?: return "无障碍服务没开"
        val known = Place.lookup(destName)
        val canon = Place.canonical(destName)
        val uri = StringBuilder("androidamap://route/plan/?sourceApplication=voiceagent&dev=0&t=0")
        uri.append("&sname=").append(java.net.URLEncoder.encode("我的位置", "UTF-8"))
        if (known != null) {
            uri.append("&dlat=").append(known.first).append("&dlon=").append(known.second)
        }
        uri.append("&dname=").append(java.net.URLEncoder.encode(canon?.first ?: destName, "UTF-8"))
        if (!h.openUri(uri.toString())) return "高德没打开"
        // 等路线页真正加载出来（出现「驾车」「打车」标签）再点；页面没加载完就点，点了个空
        var pageReady = false
        var waited = 0
        while (waited < 15_000) {
            val d = runCatching { h.dumpText() }.getOrNull().orEmpty()
            if (d.contains("驾车") && d.contains("打车")) { pageReady = true; break }
            delay(600)
            waited += 600
        }
        LogBus.log("打车：路线页就绪=" + pageReady + "（等了 " + waited + "ms）")
        if (aborted()) return "已停止"
        val key = visionKey(h)

        fun onTaxiPage(): Boolean {
            val t = runCatching { h.dumpText() }.getOrNull().orEmpty()
            return t.contains("立即打车") || t.contains("特惠快车") || t.contains("快车") || t.contains("预估")
        }

        // 点「打车」标签：精确取「打车」二字的节点中心再点（tapByText 是模糊匹配，可能点到「立即打车」之类）
        var tapped = false
        var attempts = 0
        while (!tapped && attempts < 3) {
            val r = h.boundsOfExactText("打车")
            if (r != null) {
                h.tapAt(r.exactCenterX(), r.exactCenterY())
                LogBus.log("打车：点标签中心 " + r.exactCenterX() + "," + r.exactCenterY())
                delay(2_000)
                if (onTaxiPage()) {
                    tapped = true
                } else {
                    LogBus.log("打车：点了之后没切到打车页，重试")
                }
            } else {
                LogBus.log("打车：没看到「打车」标签，横向滑动标签栏找（第 " + (attempts + 1) + " 次）")
                h.swipe(0.85f, 0.30f, 0.15f, 0.30f)
                delay(1_200)
            }
            attempts++
        }
        if (!tapped && key.isNotBlank()) {
            // 还没切过去：截图让视觉找「打车」标签
            val shot = h.screenshotJpeg(1080, 70)
            if (shot != null) {
                val ans = Vision.ask(
                    key, shot,
                    "这是高德地图的页面。页面顶部有一排出行方式标签（驾车、打车、顺风车、公共交通等）。" +
                        "只输出 JSON：{\"x\":0.6,\"y\":0.3}（「打车」标签中心的屏幕比例，0~1）；" +
                        "如果当前屏幕没有「打车」标签，就输出 {\"x\":-1,\"y\":-1}",
                ).orEmpty()
                val obj = runCatching {
                    org.json.JSONObject(ans.substringAfter('{').let { "{" + it.substringBeforeLast('}') + "}" })
                }.getOrNull()
                val vx = obj?.optDouble("x", -1.0) ?: -1.0
                val vy = obj?.optDouble("y", -1.0) ?: -1.0
                if (vx >= 0 && vy >= 0) {
                    LogBus.log("打车：视觉定位「打车」标签 " + vx + "," + vy)
                    h.tapByFraction(vx.toFloat().coerceIn(0.05f, 0.95f), vy.toFloat().coerceIn(0.05f, 0.95f))
                    delay(2_000)
                    tapped = onTaxiPage()
                }
            }
        }
        if (!tapped) {
            return "没切到打车页（可能还在路线页），你手动点一下打车标签我再读数"
        }
        delay(2_000)
        var price: String? = null
        var mins: String? = null
        val dump = h.dumpText()
        // 高德把预估价拆成多个文字节点：「预估 / 0 / .01 / - / 2 / .5 / 元」→ 拼成 0.01-2.5元；
        // 不能直接用 X元 匹配，那样会抓到「最高优惠19.53元」。
        fun priceFromDump(d: String): String? {
            val lines = d.split("\n")
            val start = lines.indexOfFirst {
                it.replace(Regex("\\([0-9.]+,[0-9.]+\\)"), "").replace(Regex("#[^\\s]+"), "")
                    .replace("[可点]", "").replace("[可输入]", "").trim() == "预估"
            }
            if (start >= 0) {
                val sb = StringBuilder()
                for (j in start + 1 until minOf(lines.size, start + 24)) {
                    val label = lines[j].trim()
                        .replace(Regex("\\([0-9.]+,[0-9.]+\\)"), "")
                        .replace(Regex("#[^\\s]+"), "")
                        .replace("[可点]", "").replace("[可输入]", "").trim()
                    if (label == "元") break
                    if (label.matches(Regex("[0-9.\\-–~]+"))) sb.append(label)
                    else if (sb.isNotEmpty()) break
                }
                val s = sb.toString().trim()
                if (s.matches(Regex("\\d+(?:\\.\\d+)?(?:\\s*[-–~]\\s*\\d+(?:\\.\\d+)?)?"))) return s + "元"
            }
            Regex("(\\d+(?:\\.\\d+)?)\\s*[-–~]\\s*(\\d+(?:\\.\\d+)?)\\s*元").find(d)?.let { return it.value }
            Regex("预估[^\\n]{0,20}?(\\d+(?:\\.\\d+)?\\s*元)").find(d)?.let { return it.groupValues[1] }
            return null
        }
        price = priceFromDump(dump)
        if (price == null) {
            // 单个价格兜底：排除「最高优惠 / 已减 / 券」这类金额
            price = Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*元").findAll(dump).firstOrNull { m ->
                val pre = dump.substring(maxOf(0, m.range.first - 14), m.range.first)
                !Regex("优惠|减|省|券|补贴|返|免").containsMatchIn(pre)
            }?.value
        }
        mins = Regex("(\\d{1,3})\\s*分钟").find(dump)?.value
        if (price == null && mins == null && key.isNotBlank()) {
            for (tryIdx in 0 until 3) {
                delay(2_000)
                val jpeg = h.screenshotJpeg(1080, 70) ?: continue
                    val ans = Vision.ask(
                    key, jpeg,
                    "这是高德地图的打车页，底部有「立即打车」按钮，左下角写着「预估 X-Y元」，旁边还有「最高优惠…元」不要读那个。" +
                        "只回答预估价格区间，例如「10.4-11.3元」。不要解释。",
                )?.trim()
                LogBus.log("视觉读打车页：" + ans)
                if (ans.isNullOrBlank()) continue
                price = Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*[-~到]\\s*(\\d{1,3}(?:\\.\\d+)?)\\s*元").find(ans)?.value
                    ?: Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*元").findAll(ans).firstOrNull { m ->
                        val pre = ans.substring(maxOf(0, m.range.first - 12), m.range.first)
                        !Regex("优惠|减|省|券|补贴|返|免").containsMatchIn(pre)
                    }?.value
                mins = Regex("(\\d{1,3})\\s*分钟").find(ans)?.value
                if (price != null || mins != null) break
            }
        }
        LogBus.log("打车页读数：价格=" + (price ?: "-") + " 时间=" + (mins ?: "-"))
        val sb = StringBuilder("到打车页了")
        if (mins != null) sb.append("，预计").append(mins)
        if (price != null) sb.append("，约").append(price)
        sb.append("。呼叫你自己点。")
        return sb.toString()
    }

    /** 把「1小时12分」「72分钟」「1时12分」这类文字解析成分钟数。 */
    private fun parseDuration(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val t = text.replace(" ", "")
        Regex("(\\d{1,2})\\s*(?:小时|时|h)\\s*(\\d{1,2})?").find(t)?.let {
            val h = it.groupValues[1].toIntOrNull() ?: return@let
            val m = it.groupValues[2].toIntOrNull() ?: 0
            val total = h * 60 + m
            if (total in 1..600) return total
        }
        Regex("(\\d{1,3})\\s*(?:分钟|分|min)").find(t)?.let {
            val m = it.groupValues[1].toIntOrNull()
            if (m != null && m in 1..600) return m
        }
        Regex("^(\\d{1,3})$").find(t)?.let {
            val m = it.groupValues[1].toIntOrNull()
            if (m != null && m in 1..600) return m
        }
        return null
    }


    /** 被打断（主人喊了唤醒词）时，技能要及时收手。 */
    private fun aborted(): Boolean {
        if (AgentService.abortRequested) {
            LogBus.log("技能被打断，提前收手")
            return true
        }
        return false
    }

    /**
     * 回放缓存的点击路线：逐步比对目标小图（灰度差 < 阈值才算"还在"），
     * 任一步对不上就整体放弃，交给视觉模型重来。
     */
    suspend fun replayRoute(id: String): Boolean {
        val h = hands() ?: return false
        val steps = Routes.load(h, id) ?: return false
        for ((idx, st) in steps.withIndex()) {
            delay(st.delayMs)
            val bmp = h.screenshotBitmap(1080) ?: return false
            val m = Routes.match(bmp, st.patch, st.fx, st.fy) ?: return false
            LogBus.log("回放 " + id + " 第" + (idx + 1) + "步 差值=" + String.format("%.1f", m.first))
            if (m.first > 14f) return false
            // 只把比对当"界面还在不在"的闸门；点击用记录时的坐标，避免比对漂移点错
            h.tapByFraction(st.fx, st.fy)
        }
        LogBus.log("回放成功：" + id)
        return true
    }

    /** 用视觉定位并点击，成功返回 true。 */
    private fun visionTap(key: String, h: HandsService, goal: String): Boolean {
        val pos = Vision.locate(key, h, goal, "") ?: return false
        h.tapByFraction(pos.first, pos.second)
        LogBus.log("视觉点击：" + goal + " -> " + pos.first + "," + pos.second)
        return true
    }

    /**
     * 微信「我 → 服务 → 打车」这条路：走到叫车前就停，把价格/时间读出来，绝不点「呼叫」。
     */
    suspend fun wechatTaxiPreview(dest: String): String? {
        val h = hands() ?: return "无障碍没开"
        val key = visionKey(h)
        if (h.currentPackage() != "com.tencent.mm") {
            h.openApp("微信")
            delay(3_000)
        }
        h.resetWeChat()
        delay(2_000)
        if (h.currentPackage() != "com.tencent.mm") return "打不开微信"
        LogBus.log("微信打车：我 → 服务 → 滴滴出行")
        h.tapByFraction(0.925f, 0.965f)   // 我
        delay(2_500)
        h.tapByFraction(0.200f, 0.290f)   // 服务
        delay(3_000)
        h.tapByFraction(0.615f, 0.848f)   // 滴滴出行
        delay(9_000)
        // 首次打开会有「免责声明 / 定位权限」弹窗，之后不再出现
        val prefs = h.getSharedPreferences(MainActivity.PREFS, 0)
        if (!prefs.getBoolean("didi_dialogs_done", false)) {
            h.tapByFraction(0.500f, 0.615f)   // 我知道了
            delay(1_500)
            h.tapByFraction(0.320f, 0.845f)   // 拒绝定位（不影响手动输目的地）
            delay(2_500)
            prefs.edit().putBoolean("didi_dialogs_done", true).apply()
            LogBus.log("微信打车：已处理首次弹窗")
        }
        if (h.currentPackage() != "com.tencent.mm") return "滴滴小程序没打开"
        // 首次进小程序常弹"微信申请获取位置权限"，自己点允许
        AutoDialog.handle(h)?.let { done ->
            delay(1_500)
            LogBus.log("微信打车：权限弹窗 " + done)
        }
        LogBus.log("微信打车：填目的地 " + dest)
        LogBus.log("微信打车：填目的地 " + dest)
        // 视觉定位「您想去哪里」，避免点到代驾/顺风车图标
        var tappedInput = false
        // 滴滴小程序的输入框在无障碍树里有文字，优先按文字点，比视觉坐标可靠得多
        val beforeTap = h.dumpText()
        if (beforeTap.contains("您去哪儿") || beforeTap.contains("您想去哪") || beforeTap.contains("您要去哪")) {
            tappedInput = h.tapByText("您去哪儿") || h.tapByTextContains("您去哪儿") ||
                h.tapByTextContains("您想去哪") || h.tapByTextContains("您要去哪")
            if (tappedInput) LogBus.log("微信打车：点输入框（文字命中）")
        }
        if (!tappedInput && key.isNotBlank()) {
            val p = Vision.locate(key, h, "点击滴滴打车首页上的「您想去哪里」输入框（不要点代驾、顺风车等图标）", "")
            // 视觉偶尔会给出左上角这种离谱坐标，先做范围校验
            if (p != null && p.first in 0.20f..0.85f && p.second in 0.15f..0.55f) {
                h.tapByFraction(p.first, p.second)
                tappedInput = true
                LogBus.log("微信打车：视觉点输入框 " + p.first + "," + p.second)
            } else {
                LogBus.log("微信打车：视觉坐标不合理（" + p + "），用兜底坐标")
            }
        }
        if (!tappedInput) {
            h.tapByFraction(0.500f, 0.540f)
            LogBus.log("微信打车：按比例点输入框 0.5,0.54")
        }
        delay(2_000)
        // 滴滴首次会先弹「选择城市」：先退出来再点目的地输入框
        var screenNow = h.dumpText()
        if (screenNow.contains("城市中文名或拼音") || screenNow.contains("请输入起点")) {
            LogBus.log("微信打车：进了城市选择页，退回")
            h.back()
            delay(1_500)
            h.tapByFraction(0.500f, 0.540f)
            delay(1_500)
            screenNow = h.dumpText()
        }
        var typed = h.typeText(dest) || h.typeWithoutNode(dest)
        if (!typed) {
            LogBus.log("微信打车：第一次没输进去，重新聚焦再试")
            h.tapByFraction(0.500f, 0.540f)
            delay(1_200)
            typed = h.typeText(dest) || h.typeWithoutNode(dest)
        }
        LogBus.log("微信打车：输入目的地 typed=" + typed)
        delay(3_500)
        if (key.isNotBlank()) {
            val pos = Vision.locate(key, h, "在搜索结果列表里点击第一个和「" + dest + "」匹配的地点", "")
            if (pos != null) { h.tapByFraction(pos.first, pos.second); delay(3_000) }
        } else {
            h.tapByFraction(0.500f, 0.300f)
            delay(3_000)
        }
        var price: String? = null
        var mins: String? = null
        for (i in 0 until 3) {
            delay(2_000)
            val jpeg = h.screenshotJpeg(1080, 70) ?: continue
            val ans = Vision.ask(
                key, jpeg,
                "这是微信里的滴滴打车页面。用逗号隔开回答两段：预估价格（例如 28元）和预计等待或行程时间（例如 8分钟）。只输出这两段。",
            )?.trim()
            LogBus.log("微信打车页读数：" + ans)
            if (ans.isNullOrBlank()) continue
            price = Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*元").find(ans)?.value
            mins = Regex("(\\d{1,3})\\s*分钟").find(ans)?.value
            if (price != null || mins != null) break
        }
        val sb = StringBuilder("滴滴打车页已经打开了")
        if (mins != null) sb.append("，约").append(mins)
        if (price != null) sb.append("，").append(price)
        sb.append("。我不点呼叫，你确认后自己按。")
        return sb.toString()
    }

    /** 出行方式：drive 驾车 / transit 公交地铁 / walk 步行 / bike 骑行。否定说法（「不开车，坐地铁」）先剥掉再判。 */
    fun detectTravelMode(text: String): String? {
        var t = text.lowercase()
        // 先去掉否定片段：「不开车」「不要坐公交」「不骑车」等
        t = t.replace(Regex("(不|别|不要|不想|不用|不是)(自己)?(开车|驾车|自驾)"), " ")
        t = t.replace(Regex("(不|别|不要|不想|不用|不是)(坐)?(公交|地铁|坐车)"), " ")
        t = t.replace(Regex("(不|别|不要|不想|不用|不是)(步行|走路|走过去|骑车|骑行|自行车|单车)"), " ")
        if (t.contains("开车") || t.contains("自驾") || t.contains("驾车") || t.contains("自己开")) return "drive"
        if (t.contains("步行") || t.contains("走路") || t.contains("走过去")) return "walk"
        if (t.contains("骑行") || t.contains("骑车") || t.contains("自行车") || t.contains("单车")) return "bike"
        if (t.contains("公交") || t.contains("地铁") || t.contains("坐车")) return "transit"
        return null
    }

    /** 打开高德/地图查路线，读屏读出预计时间。mode 见 detectTravelMode。 */
    suspend fun transitMinutes(
        destName: String, destLat: Double?, destLon: Double?,
        mode: String = "transit",
    ): String? {
        val h = hands() ?: return "无障碍服务没开"
        val canon = Place.canonical(destName)
        val known = Place.lookup(destName)
        val lat = destLat ?: known?.first
        val lon = destLon ?: known?.second
        val dnameForUri = canon?.first ?: destName
        val tParam = when (mode) {
            "drive" -> 0
            "walk" -> 2
            "bike" -> 3
            else -> 1
        }
        val uri = StringBuilder("androidamap://route/plan/?sourceApplication=voiceagent&dev=0&t=" + tParam)
        uri.append("&sname=").append(java.net.URLEncoder.encode("我的位置", "UTF-8"))
        if (lat != null && lon != null) {
            uri.append("&dlat=").append(lat).append("&dlon=").append(lon)
        }
        uri.append("&dname=").append(java.net.URLEncoder.encode(dnameForUri, "UTF-8"))
        LogBus.log("路线：目标=" + destName + " -> dname=" + dnameForUri)
        if (!h.openUri(uri.toString())) return "地图没打开"
        // 高德不一定认识这个名字（如「紫金港正门」查不到）：会出现「输入终点」候选页，
        // 这时让大模型从候选里挑最接近的，点进去再读路线时间
        var resolved = false
        var pickedOnce = false
        var waited = 0
        var minutesFromReady: Int? = null
        while (waited < 12_000) {
            if (aborted()) return "已停止"
            delay(1_000)
            waited += 1_000
            val d = h.dumpText()
            val inputPage = d.contains("输入终点") || d.contains("请输入终点")
            val onRoute = !inputPage && (d.contains("开始导航") || (d.contains("驾车") && d.contains("打车")))
            if (onRoute) {
                resolved = true
                // 路线页一出来就立刻从这棵树里取时间（登录弹窗可能随后盖上来，就看不到了）
                val head0 = d.take(1500)
                val hm0 = Regex("(\\d{1,2})\\s*小时\\s*(\\d{1,2})\\s*分").find(head0)
                val mins0 = Regex("(\\d{1,3})\\s*分钟").findAll(head0).map { it.groupValues[1].toInt() }.toList()
                minutesFromReady = hm0?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }
                    ?: mins0.firstOrNull()
                if (minutesFromReady != null) break
            }
            if (!pickedOnce && (d.contains("输入终点") || d.contains("请输入终点"))) {
                pickedOnce = true
                val candidates = d.split("\n").mapNotNull { line ->
                    val t = line.trim()
                    val m = Regex("^(.+?)\\s*\\(\\d+\\.\\d+,\\d+\\.\\d+\\)").find(t)
                    m?.groupValues?.get(1)?.trim()
                }.filter { it.length in 2..30 && (it.contains(destName.take(2)) || it.contains("紫金港")) }
                    .distinct().take(12)
                LogBus.log("路线：高德没直接认出路名，候选 " + candidates)
                if (candidates.isNotEmpty()) {
                    val brainKey = h.getSharedPreferences(MainActivity.PREFS, 0)
                        .getString("deepseek_key", "").orEmpty()
                    var chosen: String? = null
                    if (brainKey.isNotBlank()) {
                        val ans = runCatching {
                            Brain.ask(
                                brainKey,
                                "主人要去「" + destName + "」。高德地图没直接认出来，给了这些候选地点：" +
                                    candidates.joinToString("；") +
                                    "。请选最可能是主人想去的那一个，只输出候选里的原文，不要解释。",
                            )
                        }.getOrNull()?.trim()
                        chosen = candidates.firstOrNull { ans != null && (it.contains(ans) || ans.contains(it)) }
                    }
                    if (chosen == null) chosen = candidates.firstOrNull { it.contains("校区") || it.contains("门") } ?: candidates.first()
                    LogBus.log("路线：选中候选 " + chosen)
                    // 不走列表点击（容易点不准/键盘挡着）：直接把选中的地点名重新拼成路线 URI 打开
                    runCatching { h.back() }
                    delay(1_200)
                    val uri2 = StringBuilder("androidamap://route/plan/?sourceApplication=voiceagent&dev=0&t=" + tParam)
                    uri2.append("&sname=").append(java.net.URLEncoder.encode("我的位置", "UTF-8"))
                    uri2.append("&dname=").append(java.net.URLEncoder.encode(chosen, "UTF-8"))
                    h.openUri(uri2.toString())
                    delay(3_000)
                }
            }
        }
        LogBus.log("路线：路线页就绪=" + resolved + "（等了 " + waited + "ms） 立刻读到=" + minutesFromReady)
        var best: Int? = minutesFromReady
        var seen = if (minutesFromReady != null) "就绪时直接读到" else ""
        for (round in 0 until 5) {
            if (aborted()) return "已停止"
            if (best != null) break
            if (round > 0) delay(2_000)
            val dump = h.dumpText()
            if (dump.contains("登录享更多") || dump.contains("请登录")) {
                // 高德的登录弹层盖住了路线卡片：关掉再看
                h.back()
                delay(1_000)
                continue
            }
            val inputPage = dump.contains("输入终点") || dump.contains("请输入终点")
            val onRoute = !inputPage && (dump.contains("开始导航") || (dump.contains("驾车") && dump.contains("打车")))
            if (!onRoute) { seen = "不在路线页"; continue }
            val head = dump.take(1500)
            val hm = Regex("(\\d{1,2})\\s*小时\\s*(\\d{1,2})\\s*分").find(head)
            val mins = Regex("(\\d{1,3})\\s*分钟").findAll(head).map { it.groupValues[1].toInt() }.toList()
            seen = "小时分=" + (hm?.value ?: "-") + " 分钟=" + mins
            val total = hm?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }
                ?: mins.firstOrNull()
            if (total != null && total > 0) { best = total; break }
        }
        LogBus.log("路线读数（" + mode + "）：" + seen)
        var minutes = best
        // 高德的路线卡片常常不进无障碍树，树里读不到就用截图问视觉模型
        if (minutes == null) {
            val key = visionKey(h)
            if (key.isNotBlank()) {
                for (tryIdx in 0 until 3) {
                    delay(2_500)
                    val jpeg = h.screenshotJpeg(1080, 70) ?: continue
                    val modeName = when (mode) {
                        "drive" -> "驾车"
                        "walk" -> "步行"
                        "bike" -> "骑行"
                        else -> "公共交通"
                    }
                    val ans = Vision.ask(
                        key, jpeg,
                        "这是高德地图的" + modeName + "路线页。页面上最大的那个时长文字是什么？" +
                            "原样照抄，格式像「1小时12分」或「45分钟」，只输出这几个字，不要解释、不要计算。",
                    )?.trim()
                    LogBus.log("视觉读时长：" + ans)
                    val n = parseDuration(ans)
                    if (n != null && n in 1..600) { minutes = n; break }
                }
            }
        }
        val verb = when (mode) {
            "drive" -> "开车"
            "walk" -> "步行"
            "bike" -> "骑行"
            else -> "坐地铁"
        }
        return when {
            minutes == null -> "路线已经打开在地图上了，但时间还没刷出来，你瞟一眼地图上的分钟数"
            minutes >= 60 -> verb + "大概 " + (minutes / 60) + " 小时 " + (minutes % 60) + " 分钟，路线已经在地图上了"
            else -> verb + "大概 " + minutes + " 分钟，路线已经在地图上了"
        }
    }
}