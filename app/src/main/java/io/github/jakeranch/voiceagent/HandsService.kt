package io.github.jakeranch.voiceagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 无障碍之手：读屏幕 + 点按/输入/发送/滑动/截图。
 * 所有坐标对外都用 0~1 比例，界面适配任何分辨率。
 */
class HandsService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lastEventAt = System.currentTimeMillis()
        TeachRecorder.onEvent(event)
    }

    override fun onInterrupt() {}

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogBus.log("无障碍服务已连接")
        registerAccessibilityButton()
    }

    /**
     * 系统侧边的无障碍按钮：按一下等于喊了一次唤醒词。
     * （现代 API 是 AccessibilityButtonController 的回调，不是 Service 上重写方法）
     */
    private fun registerAccessibilityButton() {
        runCatching {
            val controller = getAccessibilityButtonController()
            controller.registerAccessibilityButtonCallback(
                object : android.accessibilityservice.AccessibilityButtonController
                .AccessibilityButtonCallback() {
                    override fun onClicked(c: android.accessibilityservice.AccessibilityButtonController) {
                        LogBus.log("侧边无障碍按钮：按下")
                        AgentService.requestTrigger()
                        AgentService.start(this@HandsService)
                    }

                    override fun onAvailabilityChanged(
                        c: android.accessibilityservice.AccessibilityButtonController,
                        available: Boolean,
                    ) {
                        LogBus.log("侧边无障碍按钮可用性：" + available)
                    }
                },
            )
            LogBus.log("侧边无障碍按钮已接管")
        }.onFailure { LogBus.log("侧边按钮注册失败：" + (it.message ?: it.javaClass.simpleName)) }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        LogBus.log("无障碍服务断开")
        super.onDestroy()
    }

    // ───────────────────────── 读屏幕 ─────────────────────────

    fun currentPackage(): String = rootInActiveWindow?.packageName?.toString().orEmpty()

    /**
     * 当前窗口的文本树（给大模型看）：文字 + 中心坐标 + 资源 id + 可点/可输入标记。
     */
    /** 当前所有可读窗口的根节点（部分 MIUI 页面把列表放在独立窗口里）。 */
    private fun roots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        runCatching { rootInActiveWindow?.let { out.add(it) } }
        runCatching {
            windows.forEach { w ->
                val r = w.root ?: return@forEach
                if (out.none { it.windowId == w.id }) out.add(r)
            }
        }
        return out
    }

    fun dumpText(): String {
        val sb = StringBuilder()
        val rs = roots()
        if (rs.isEmpty()) return ""
        return try {
            rs.forEachIndexed { i, r ->
                if (i > 0) sb.append("[另一个窗口]\n")
                collect(r, sb, 0)
            }
            sb.toString()
        } catch (t: Throwable) {
            LogBus.log("读屏幕树异常：${t.javaClass.simpleName}: ${t.message}")
            sb.toString()
        }
    }

    private fun collect(node: AccessibilityNodeInfo, sb: StringBuilder, depth: Int) {
        if (depth > 30 || sb.length > 20000) return
        val text = node.text?.toString()?.trim()?.replace('\n', ' ')
        val desc = node.contentDescription?.toString()?.trim()?.replace('\n', ' ')
        val id = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
        val label = when {
            !text.isNullOrEmpty() -> text
            !desc.isNullOrEmpty() -> desc
            node.isEditable -> "[输入框]"
            else -> ""
        }
        val showId = id.isNotEmpty() && (node.isClickable || node.isEditable || label.isEmpty())
        if (label.isNotEmpty() || showId) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val w = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(1f)
            val h = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
            val cx = ((r.left + r.right) / 2f / w).coerceIn(0f, 1f)
            val cy = ((r.top + r.bottom) / 2f / h).coerceIn(0f, 1f)
            sb.append("  ".repeat(depth))
            if (label.isNotEmpty()) sb.append(label)
            sb.append(String.format(" (%.2f,%.2f)", cx, cy))
            if (showId) sb.append(" #").append(id)
            if (node.isClickable) sb.append(" [可点]")
            if (node.isEditable) sb.append(" [可输入]")
            sb.append('\n')
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, sb, depth + 1) }
        }
    }

    /** 屏幕内容指纹：用来判断上一步操作是否真的改变了界面。 */
    fun screenSignature(): String = dumpText().take(1500)

    /** 界面里是否出现某段文字（用于确认点击生效）。 */
    fun hasText(text: String): Boolean {
        if (text.isBlank()) return false
        return roots().any { root ->
            runCatching {
                root.findAccessibilityNodeInfosByText(text).any { it.isVisibleToUser }
            }.getOrDefault(false)
        }
    }

    /** 等某段文字出现，最多等 timeoutMs。 */
    fun waitForText(text: String, timeoutMs: Long = 3000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (hasText(text)) return true
            Thread.sleep(150)
        }
        return false
    }

    // ───────────────────────── 点击 ─────────────────────────

    /** 点击包含 [text] 的元素：先精确匹配可点节点，再找父级，最后按中心坐标点。 */
    fun tapByText(text: String): Boolean {
        if (text.isBlank()) return false
        val rs = roots()
        if (rs.isEmpty()) return false
        val nodes = ArrayList<AccessibilityNodeInfo>()
        for (root in rs) {
            runCatching {
                nodes.addAll(root.findAccessibilityNodeInfosByText(text).filter { it.isVisibleToUser })
            }
        }
        if (nodes.isEmpty()) return false
        for (n in nodes) {
            if (n.text?.toString()?.trim() == text && n.isClickable) return clickNode(n)
        }
        for (n in nodes) if (n.isClickable) return clickNode(n)
        for (n in nodes) {
            var p = n.parent
            var hop = 0
            while (p != null && hop < 4) {
                if (p.isClickable) return clickNode(p)
                p = p.parent
                hop++
            }
        }
        val r = Rect()
        nodes[0].getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) return tapAt(r.exactCenterX(), r.exactCenterY())
        return false
    }

    /** 点击“文字里包含 fragment”的元素（同名列表项、长标题都能点中）。 */
    fun tapByTextContains(fragment: String): Boolean {
        if (fragment.isBlank()) return false
        val hit = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25 || hit.size >= 8) return
            val t = n.text?.toString().orEmpty()
            val c = n.contentDescription?.toString().orEmpty()
            if (n.isVisibleToUser && (t.contains(fragment) || c.contains(fragment))) hit.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        roots().forEach { walk(it, 0) }
        if (hit.isEmpty()) return false
        for (n in hit) if (n.isClickable) return clickNode(n)
        for (n in hit) {
            var p = n.parent
            var hop = 0
            while (p != null && hop < 4) {
                if (p.isClickable) return clickNode(p)
                p = p.parent; hop++
            }
        }
        return clickNode(hit[0])
    }

    /**
     * 只认文字/描述完全相等的节点。
     * 用途：点「购物车」时绝不能误中「加入购物车」，点「确定」时不能误中「确认订单」。
     */
    fun hasExactText(text: String): Boolean {
        if (text.isBlank()) return false
        var hit = false
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (hit || d > 25) return
            val t = n.text?.toString()?.trim().orEmpty()
            val c = n.contentDescription?.toString()?.trim().orEmpty()
            if (n.isVisibleToUser && (t == text || c == text)) { hit = true; return }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        roots().forEach { walk(it, 0) }
        return hit
    }

    /** 点文字/描述完全相等的节点（找不到就返回 false，不猜近似项）。 */
    fun tapExactText(text: String): Boolean = tapMatchingExact(text) { it == text }

    private fun tapMatchingExact(text: String, match: (String) -> Boolean): Boolean {
        if (text.isBlank()) return false
        val hits = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25 || hits.size >= 8) return
            val t = n.text?.toString()?.trim().orEmpty()
            val c = n.contentDescription?.toString()?.trim().orEmpty()
            if (n.isVisibleToUser && (match(t) || match(c))) hits.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        roots().forEach { walk(it, 0) }
        for (n in hits) if (n.isClickable && clickNode(n)) return true
        // 不可点的文字节点：直接点它自己的可见中心。
        // 以前是沿父级 ACTION_CLICK，但淘宝详情页底部按钮这类自绘控件会返回“成功”却没反应。
        for (n in hits) {
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return tapAt(r.exactCenterX(), r.exactCenterY())
        }
        return false
    }

    /** 点 contentDescription 包含 fragment 的节点，可排除文字里带 [excludeText] 的项。 */
    fun tapByDescContains(fragment: String, excludeText: String = ""): Boolean {
        if (fragment.isBlank()) return false
        val hits = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25 || hits.size >= 8) return
            val t = n.text?.toString().orEmpty()
            val c = n.contentDescription?.toString().orEmpty()
            if (n.isVisibleToUser && c.contains(fragment) && !(excludeText.isNotBlank() && t.contains(excludeText))) {
                hits.add(n)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        roots().forEach { walk(it, 0) }
        for (n in hits) if (n.isClickable && clickNode(n)) return true
        for (n in hits) {
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return tapAt(r.exactCenterX(), r.exactCenterY())
        }
        return false
    }

    /** 在 timeoutMs 内轮询，屏幕上出现任意一段文字就返回 true（用于抓一闪而过的"已加入购物车"）。 */
    fun waitForAnyText(any: List<String>, timeoutMs: Long = 3000): Boolean {
        if (any.isEmpty()) return false
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val d = dumpText()
            if (any.any { it.isNotBlank() && d.contains(it) }) return true
            Thread.sleep(200)
        }
        return false
    }

    /** 按资源 id 后缀点击，例如 tapById("send")。 */
    fun tapById(suffix: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findById(root, suffix) ?: return false
        return clickNode(node) || run {
            val r = Rect(); node.getBoundsInScreen(r)
            tapAt(r.exactCenterX(), r.exactCenterY())
        }
    }

    private fun findById(node: AccessibilityNodeInfo, suffix: String): AccessibilityNodeInfo? {
        val id = node.viewIdResourceName.orEmpty()
        if (id.isNotEmpty() && id.substringAfterLast('/').contains(suffix, ignoreCase = true) &&
            node.isVisibleToUser
        ) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findById(it, suffix)?.let { n -> return n } }
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var p = node.parent
        var hop = 0
        while (p != null && hop < 3) {
            if (p.isClickable && p.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            p = p.parent
            hop++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        return if (r.width() > 0 && r.height() > 0) tapAt(r.exactCenterX(), r.exactCenterY()) else false
    }

    /** 键盘是否已经起来（能接受输入）。打字前要等它。 */
    fun keyboardReady(): Boolean = runCatching {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        imm?.isAcceptingText == true
    }.getOrDefault(false)

    /** 屏幕尺寸（固定流程里算点击位置用）。 */
    fun screenSize(): Pair<Int, Int> = realScreen()

    /** 找到含某段文字的节点并返回它的屏幕坐标范围（所有窗口都找：淘宝列表/弹窗常在独立窗口）。 */
    fun boundsOfText(fragment: String): Rect? {
        if (fragment.isBlank()) return null
        val roots = roots()
        for (root in roots) {
            val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            queue.add(root)
            var guard = 0
            while (queue.isNotEmpty() && guard++ < 4000) {
                val n = queue.removeFirst()
                val t = n.text?.toString().orEmpty()
                if (t.contains(fragment) && n.isVisibleToUser) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) return r
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /** 找到 contentDescription 含某段文字的节点范围（如淘宝详情页右上角「购物车，按钮」）。 */
    fun boundsOfDescContains(fragment: String): Rect? {
        if (fragment.isBlank()) return null
        val roots = roots()
        for (root in roots) {
            val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
            queue.add(root)
            var guard = 0
            while (queue.isNotEmpty() && guard++ < 4000) {
                val n = queue.removeFirst()
                val c = n.contentDescription?.toString().orEmpty()
                if (c.contains(fragment) && n.isVisibleToUser) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) return r
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    /**
     * 找和某段文字同一行的按钮（例如「小悉输入法」那一行的「未启用」开关）。
     * 比"按屏幕宽度猜右边"可靠：不同 ROM 的按钮位置/行高都不一样。
     */
    fun boundsOfTextOnSameRow(label: String, anchor: String): Rect? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val all = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 4000) {
            val n = queue.removeFirst()
            if (n.isVisibleToUser) all.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        val anchorNode = all.firstOrNull { it.text?.toString()?.contains(anchor) == true } ?: return null
        val ar = Rect(); anchorNode.getBoundsInScreen(ar)
        var best: Rect? = null
        var bestDy = Int.MAX_VALUE
        for (n in all) {
            val t = n.text?.toString().orEmpty()
            if (!t.contains(label)) continue
            val r = Rect(); n.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) continue
            val dy = kotlin.math.abs(r.centerY() - ar.centerY())
            if (dy <= ar.height() && dy < bestDy) {
                bestDy = dy
                best = r
            }
        }
        return best
    }

    /** 按资源 id 找节点，返回它的中心坐标（像素）。用来对自绘容器做坐标点击。 */
    fun centerOfId(suffix: String): Pair<Float, Float>? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val n = runCatching { findById(root, suffix) }.getOrNull() ?: return null
        val r = Rect(); n.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return null
        return r.exactCenterX() to r.exactCenterY()
    }

    /** 找到文字完全相等的节点，返回它的屏幕范围（比 contains 更准：避免「打车」点到「立即打车」等）。 */
    fun boundsOfExactText(text: String): Rect? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 4000) {
            val n = queue.removeFirst()
            val t = n.text?.toString()?.trim().orEmpty()
            if (t == text && n.isVisibleToUser) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) return r
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    /** 真实屏幕尺寸（含状态栏/导航栏），不能用 resources.displayMetrics，否则会偏上。 */
    private fun realScreen(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(android.view.WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        } catch (t: Throwable) {
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        }
    }

    fun tapByFraction(fx: Float, fy: Float): Boolean {
        val (w, h) = realScreen()
        LogBus.log("按比例点击 " + fx + "," + fy + " -> " + (w * fx).toInt() + "," + (h * fy).toInt() + " 屏幕=" + w + "x" + h)
        return tapAt(w * fx, h * fy)
    }

    fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun longPressAt(x: Float, y: Float, ms: Long = 700): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun longPressFraction(fx: Float, fy: Float): Boolean {
        val (w, h) = realScreen()
        return longPressAt(w * fx, h * fy)
    }

    fun swipe(fx1: Float, fy1: Float, fx2: Float, fy2: Float): Boolean {
        val (w0, h0) = realScreen()
        val w = w0.toFloat()
        val h = h0.toFloat()
        val path = Path().apply {
            moveTo(w * fx1, h * fy1)
            lineTo(w * fx2, h * fy2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 400))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    // ───────────────────────── 输入 ─────────────────────────

    fun findInputBox(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val focused = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (t: Throwable) { null }
        if (focused != null && focused.isEditable) return focused
        return findEditable(root)
    }

    fun typeText(text: String): Boolean {
        val node = findInputBox() ?: return false
        return setTextOn(node, text)
    }

    private fun setTextOn(node: AccessibilityNodeInfo, text: String): Boolean {
        val focusedOk = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        LogBus.log("输入框：focus=${focusedOk} id=${node.viewIdResourceName}")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
        try {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("voice", text))
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return true
        } catch (e: Exception) {
            LogBus.log("粘贴失败：${e.message}")
        }
        return injectViaIme(node, text)
    }

    private fun injectViaIme(node: AccessibilityNodeInfo, text: String): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val im = getInputMethod() ?: return false
            val ic = im.currentInputConnection ?: return false
            val m = ic.javaClass.methods.firstOrNull { it.name == "commitText" && it.parameterCount == 2 }
                ?: ic.javaClass.methods.firstOrNull { it.name == "commitText" && it.parameterCount == 3 }
                ?: return false
            if (m.parameterCount == 2) m.invoke(ic, text, 1) else m.invoke(ic, text, 1, null)
            true
        } catch (e: Exception) {
            LogBus.log("IME 注入失败：${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * 在聊天界面点“发送”。微信发送键没有文字，按 id / 位置判断。
     */
    fun pressSend(): Boolean {
        val root = rootInActiveWindow ?: return false
        findByIdLoose(root, "send")?.let { if (clickNode(it)) return true }
        val labeled = byTextLoose(root, "发送")
        for (n in labeled) if (clickNode(n)) return true
        val box = findEditable(root)
        if (box != null) {
            val br = Rect(); box.getBoundsInScreen(br)
            val rowTarget = findClickableRightOf(root, br)
            if (rowTarget != null && clickNode(rowTarget)) return true
        }
        return pressImeEnter()
    }

    private fun findByIdLoose(node: AccessibilityNodeInfo, keyword: String): AccessibilityNodeInfo? {
        val id = node.viewIdResourceName.orEmpty()
        if (id.isNotEmpty() && id.substringAfterLast('/').contains(keyword, ignoreCase = true) &&
            node.isVisibleToUser
        ) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findByIdLoose(it, keyword)?.let { n -> return n } }
        }
        return null
    }

    private fun byTextLoose(node: AccessibilityNodeInfo, keyword: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 8 || out.size >= 6) return
            val t = n.text?.toString().orEmpty()
            val c = n.contentDescription?.toString().orEmpty()
            if (n.isVisibleToUser && (t.contains(keyword) || c.contains(keyword))) out.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(node, 0)
        return out
    }

    private fun findClickableRightOf(node: AccessibilityNodeInfo, box: Rect): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestLeft = Int.MAX_VALUE
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 10) return
            if (n.isClickable && n.isVisibleToUser) {
                val r = Rect(); n.getBoundsInScreen(r)
                val sameRow = r.centerY() in (box.centerY() - box.height())..(box.centerY() + box.height())
                if (sameRow && r.left >= box.right - 20 && r.left < bestLeft) {
                    bestLeft = r.left
                    best = n
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        walk(node, 0)
        return best
    }

    fun pressImeEnter(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val root = rootInActiveWindow ?: return false
        val focused = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (t: Throwable) { null } ?: return false
        return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val cn = node.className?.toString().orEmpty()
        if ((node.isEditable || cn.contains("EditText")) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child -> findEditable(child)?.let { return it } }
        }
        return null
    }

    // ───────────────────────── 截图 ─────────────────────────

    /** 截当前屏幕，返回缩放后的 Bitmap。 */
    fun screenshotBitmap(maxWidth: Int = 720): android.graphics.Bitmap? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var bmp: android.graphics.Bitmap? = null
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var hb: android.hardware.HardwareBuffer? = null
                        try {
                            hb = result.hardwareBuffer
                            val raw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                            if (raw != null) {
                                val scale = maxWidth.toFloat() / raw.width
                                bmp = if (scale < 1f) {
                                    Bitmap.createScaledBitmap(raw, maxWidth,
                                        (raw.height * scale).toInt().coerceAtLeast(1), true)
                                } else raw
                            }
                        } catch (t: Throwable) {
                            LogBus.log("截图处理失败：" + t.javaClass.simpleName)
                        } finally {
                            runCatching { hb?.close() }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        LogBus.log("截图失败，错误码 " + errorCode)
                        latch.countDown()
                    }
                })
        } catch (t: Throwable) {
            LogBus.log("截图异常：" + t.javaClass.simpleName + ": " + t.message)
            return null
        }
        latch.await(3, TimeUnit.SECONDS)
        return bmp
    }

    /** 没有可见控件树（微信这类）时，直接往当前焦点输入框塞文字。 */
    fun typeWithoutNode(text: String): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val ic = getInputMethod()?.currentInputConnection
                if (ic != null) {
                    ic.commitText(text, 1, null)
                    return true
                }
            } catch (t: Throwable) {
                LogBus.log("无障碍注入失败：" + t.javaClass.simpleName)
            }
        }
        // 退路：自己的输入法（小悉输入法）直接往当前输入框提交
        return XiIme.commit(text)
    }

    fun copyToClipboard(text: String) {
        runCatching {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("xiaoxi", text))
        }
    }

    /**
     * 不依赖控件树也不依赖输入法：剪贴板 + 长按输入框 → 工具栏「全选」→「粘贴」。
     * 微信的输入框不暴露节点，这是唯一稳定的注入方式。
     */
    fun pasteViaMenu(text: String, fx: Float = 0.38f, fy: Float = 0.55f): Boolean {
        return try {
            val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("xiaoxi", text))
            // 有输入框节点就用它的真实位置，没有（微信）才用传入的坐标
            var px = fx
            var py = fy
            val node = findInputBox()
            if (node != null) {
                val r = android.graphics.Rect()
                node.getBoundsInScreen(r)
                val (sw, sh) = realScreen()
                if (r.width() > 0) {
                    px = r.exactCenterX() / sw
                    py = r.exactCenterY() / sh
                }
            }
            LogBus.log("长按位置：" + px + "," + py + "（有输入框=" + (node != null) + "）")
            for (attempt in 0 until 2) {
                longPressFraction(px, py)
                Thread.sleep(900)
                val dump = dumpText()
                LogBus.log("长按后屏幕(" + dump.length + "字)：" + dump.take(200).replace("\n", " | "))
                // 先全选（覆盖残留草稿），再粘贴；中英文都试
                if (!tapByText("全选")) tapByText("Select all")
                Thread.sleep(250)
                if (tapByText("粘贴") || tapByText("Paste") || tapByText("PASTE")) {
                    LogBus.log("已点粘贴")
                    return true
                }
                Thread.sleep(600)
            }
            false
        } catch (t: Throwable) {
            LogBus.log("长按粘贴失败：" + t.javaClass.simpleName)
            false
        }
    }

    /** 通过输入法通道按“发送/完成”键（微信里常能直接发出去）。 */
    fun sendViaIme(): Boolean {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val ic = getInputMethod()?.currentInputConnection
                if (ic != null) {
                    ic.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND)
                    return true
                }
            } catch (t: Throwable) {
                LogBus.log("IME 发送失败：" + t.javaClass.simpleName)
            }
        }
        return XiIme.sendAction()
    }

    /** 截当前屏幕，压缩成 JPEG（长边最大 maxWidth）。失败返回 null。 */
    fun screenshotJpeg(maxWidth: Int = 800, quality: Int = 55): ByteArray? {
        if (Build.VERSION.SDK_INT < 30) return null
        val latch = CountDownLatch(1)
        var out: ByteArray? = null
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var hb: android.hardware.HardwareBuffer? = null
                        try {
                            hb = result.hardwareBuffer
                            val bmp = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                            if (bmp != null) {
                                val scale = maxWidth.toFloat() / bmp.width
                                val scaled = if (scale < 1f) {
                                    Bitmap.createScaledBitmap(
                                        bmp, maxWidth,
                                        (bmp.height * scale).toInt().coerceAtLeast(1), true,
                                    )
                                } else bmp
                                val bos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                                out = bos.toByteArray()
                            }
                        } catch (t: Throwable) {
                            LogBus.log("截图处理失败：${t.javaClass.simpleName}")
                        } finally {
                            runCatching { hb?.close() }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        LogBus.log("截图失败，错误码 ${errorCode}")
                        latch.countDown()
                    }
                })
        } catch (t: Throwable) {
            LogBus.log("截图异常：${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        latch.await(3, TimeUnit.SECONDS)
        return out
    }

    // ───────────────────────── 全局动作 ─────────────────────────

    /** 把微信拉回主界面（清掉上面压着的网页/聊天页）。 */
    fun resetWeChat(): Boolean {
        return try {
            val i = Intent().apply {
                setClassName("com.tencent.mm", "com.tencent.mm.ui.LauncherUI")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            startActivity(i)
            true
        } catch (t: Throwable) {
            LogBus.log("resetWeChat 失败：" + t.javaClass.simpleName)
            false
        }
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun scrollForward(): Boolean {
        val root = rootInActiveWindow ?: return false
        val list = findScrollable(root) ?: return false
        return list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    fun scrollBackward(): Boolean {
        val root = rootInActiveWindow ?: return false
        val list = findScrollable(root) ?: return false
        return list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { findScrollable(it)?.let { s -> return s } }
        }
        return null
    }

    // ───────────────────────── 打开应用 ─────────────────────────

    fun openApp(labelOrPkg: String): String? {
        val raw = labelOrPkg.trim()
            .replace(Regex("^(请|帮我|给我)?(打开|启动|运行|进入)"), "")
            .replace(Regex("(应用|app)$", RegexOption.IGNORE_CASE), "")
            .trim()
        if (raw.isEmpty()) return "没有指定应用名"
        val q = NAME_ALIASES[raw] ?: raw
        LogBus.log("openApp: raw=${raw} q=${q}")
        val pm = packageManager
        // 中文常用应用名 → 包名（系统语言是英文时也能打开）
        SYSTEM_HINTS[q]?.let { pkg ->
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                LogBus.log("按包名打开：" + q + " -> " + pkg)
                return openByPackage(pkg)
            }
        }
        if (q.contains('.') && pm.getLaunchIntentForPackage(q) != null) {
            return openClockIfNeeded(raw, q)
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolves = pm.queryIntentActivities(launcher, 0)
        for (ri in resolves) {
            val label = ri.loadLabel(pm).toString()
            if (label.contains(q, ignoreCase = true)) {
                return openClockIfNeeded(raw, ri.activityInfo.packageName)
            }
        }
        val fuzzy = listOfNotNull(q.take(3).takeIf { it.length >= 2 }, q.take(2)).distinct()
        for (tok in fuzzy) {
            for (ri in resolves) {
                val label = ri.loadLabel(pm).toString()
                if (label.contains(tok, ignoreCase = true)) {
                    LogBus.log("openApp 宽松匹配：${tok} -> ${label}")
                    return openClockIfNeeded(raw, ri.activityInfo.packageName)
                }
            }
        }
        LogBus.log("openApp 未找到「${raw}」；本机应用：" +
            resolves.take(25).joinToString("、") { it.loadLabel(pm).toString() })
        return "找不到叫「${raw}」的应用"
    }

    private fun openClockIfNeeded(raw: String, pkg: String): String? {
        if (pkg.contains("clock") || raw.contains("闹钟") || raw.contains("秒表") || raw.contains("计时器") || pkg.contains("deskclock")) {
            return try {
                startActivity(Intent(android.provider.AlarmClock.ACTION_SET_ALARM).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                null
            } catch (e: Exception) {
                openByPackage(pkg)
            }
        }
        return openByPackage(pkg)
    }

    private fun openByPackage(pkg: String): String? {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return "「${pkg}」没有启动入口"
        launch(intent)
        // 小米「应用双开」会弹“请选择要使用的应用”，替主人点掉并记住默认
        resolveDualAppChooser(pkg)
        return null
    }

    /** 处理 MIUI 双开选择框：勾“下次默认选择此项”，再点第一个（主应用）。 */
    private fun resolveDualAppChooser(pkg: String) {
        Thread.sleep(1_500)
        val root = rootInActiveWindow ?: return
        val winPkg = root.packageName?.toString().orEmpty()
        if (!winPkg.contains("securitycore") && !winPkg.contains("xspace")) return
        LogBus.log("检测到双开选择框，自动选择主应用")
        tapByText("下次默认选择此项")
        Thread.sleep(250)
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (t: Throwable) {
            ""
        }
        if (label.isNotBlank()) {
            if (!tapByTextContains(label)) tapByFraction(0.34f, 0.77f)
        } else {
            tapByFraction(0.34f, 0.77f)
        }
        Thread.sleep(900)
    }

    /** 用 url 直接打开某个 App（deep link）。 */
    fun openUri(uri: String): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (t: Throwable) {
        LogBus.log("openUri 失败：${t.javaClass.simpleName} ${uri}")
        false
    }

    private fun launch(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
    }

    companion object {
        @Volatile
        var instance: HandsService? = null

        /** 等无障碍服务连上（刚启动时常有几秒延迟）。 */
        fun await(timeoutMs: Long): HandsService? {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                instance?.let { return it }
                Thread.sleep(250)
            }
            return instance
        }

        @Volatile
        var lastEventAt: Long = 0

        /** 中文名 → 包名（不依赖系统语言里的应用显示名）。 */
        private val SYSTEM_HINTS = mapOf(
            "设置" to "com.android.settings",
            "系统设置" to "com.android.settings",
            "微信" to "com.tencent.mm",
            "高德地图" to "com.autonavi.minimap",
            "高德" to "com.autonavi.minimap",
            "地图" to "com.autonavi.minimap",
            "滴滴" to "com.sdu.didi.psnger",
            "滴滴出行" to "com.sdu.didi.psnger",
            "wps" to "cn.wps.moffice_eng.xiaomi.lite",
            "WPS" to "cn.wps.moffice_eng.xiaomi.lite",
            "相机" to "com.android.camera",
            "相机" to "com.google.android.GoogleCamera",
            "短信" to "com.google.android.apps.messaging",
            "信息" to "com.google.android.apps.messaging",
            "电话" to "com.google.android.dialer",
            "拨号" to "com.google.android.dialer",
            "时钟" to "com.google.android.deskclock",
            "闹钟" to "com.google.android.deskclock",
            "日历" to "com.google.android.calendar",
            "相册" to "com.google.android.apps.photos",
            "图库" to "com.google.android.apps.photos",
            "相机" to "com.android.camera2",
        )

        private val NAME_ALIASES = mapOf(
            "闹钟" to "时钟",
            "秒表" to "时钟",
            "计时器" to "时钟",
            "相册" to "图库",
            "照片" to "图库",
            "滴滴" to "高德地图",
        )
    }

    /** 截屏（Android 11+ 无障碍全局动作，编号 9）。 */
    fun takeScreenshotNow(): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT >= 30) performGlobalAction(9) else false
    } catch (t: Throwable) { false }

    fun lockScreen(): Boolean = try {
        if (android.os.Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false
    } catch (t: Throwable) { false }
}