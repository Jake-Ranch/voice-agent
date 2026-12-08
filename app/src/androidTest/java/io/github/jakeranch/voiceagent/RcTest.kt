package io.github.jakeranch.voiceagent

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

/**
 * 远程手：让电脑通过 adb instrument 直接操作这台手机（UiAutomation）。
 * 用于“没有任何人点屏幕”的一次性配置与自测。
 *
 * 用法：
 *   adb shell am instrument -w -e cmd "dump" \
 *       io.github.jakeranch.voiceagent.test/androidx.test.runner.AndroidJUnitRunner
 */
class RcTest {

    /** 常驻遥控：从外部文件读命令、把结果写回，供电脑端 adb 轮询。 */
    @Test
    fun serve() {
        val inst: Instrumentation = InstrumentationRegistry.getInstrumentation()
        val ui: UiAutomation = inst.uiAutomation
        val dir = java.io.File(inst.targetContext.getExternalFilesDir(null), "rc")
        dir.mkdirs()
        val cmdFile = java.io.File(dir, "cmd.txt")
        val outFile = java.io.File(dir, "out.txt")
        outFile.writeText("")
        while (true) {
            try {
                if (cmdFile.exists() && cmdFile.length() > 0) {
                    val c = cmdFile.readText().trim()
                    cmdFile.delete()
                    val res = try {
                        exec(inst, ui, c)
                    } catch (t: Throwable) {
                        "ERR " + t.javaClass.simpleName + ": " + t.message
                    }
                    outFile.appendText("OBJ\n" + res + "\nENDOBJ\n")
                }
            } catch (t: Throwable) {
                // 忽略单次异常，继续服务
            }
            Thread.sleep(200)
        }
    }

    @Test
    fun run() {
        val inst: Instrumentation = InstrumentationRegistry.getInstrumentation()
        val ui: UiAutomation = inst.uiAutomation
        val cmd = InstrumentationRegistry.getArguments().getString("cmd").orEmpty()
        val out = try {
            exec(inst, ui, cmd)
        } catch (t: Throwable) {
            "ERR " + t.javaClass.simpleName + ": " + t.message
        }
        val b = Bundle().apply { putString("rc", out) }
        inst.sendStatus(2, b)
    }

    private fun nid(node: AccessibilityNodeInfo?): String {
        if (node == null) return "null"
        val r = Rect(); node.getBoundsInScreen(r)
        return "[" + r.left + "," + r.top + "][" + r.right + "," + r.bottom + "]"
    }

    private fun exec(inst: Instrumentation, ui: UiAutomation, cmd: String): String {
        if (cmd.startsWith("dump")) {
            runCatching {
                val info = ui.serviceInfo ?: android.accessibilityservice.AccessibilityServiceInfo()
                info.eventTypes = android.view.accessibility.AccessibilityEvent.TYPES_ALL_MASK
                info.notificationTimeout = 0
                info.flags = info.flags or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                ui.serviceInfo = info
                Thread.sleep(400)
            }
            val root = ui.rootInActiveWindow ?: return "no-window"
            val sb = StringBuilder()
            collect(root, sb, 0)
            return sb.toString()
        }
        if (cmd == "checks") {
            return listChecks(ui)
        }
        if (cmd.startsWith("clickCheck:")) {
            val idx = cmd.removePrefix("clickCheck:").toIntOrNull() ?: -1
            return clickCheck(ui, idx)
        }
        if (cmd.startsWith("info:")) {
            return infoAcross(ui, cmd.removePrefix("info:"))
        }
        if (cmd.startsWith("tapTextNth:")) {
            val rest = cmd.removePrefix("tapTextNth:")
            val parts = rest.split(":", limit = 2)
            return tapNth(ui, parts.getOrNull(0)?.toIntOrNull() ?: 0, parts.getOrNull(1).orEmpty())
        }
        if (cmd.startsWith("find:")) {
            return findAcross(ui, cmd.removePrefix("find:"))
        }
        if (cmd.startsWith("toggle:")) {
            return toggleAcross(ui, cmd.removePrefix("toggle:"))
        }
        if (cmd.startsWith("tapText:")) {
            val t = cmd.removePrefix("tapText:")
            val root = ui.rootInActiveWindow ?: return "no-window"
            val nodes = root.findAccessibilityNodeInfosByText(t).filter { it.isVisibleToUser }
            if (nodes.isEmpty()) return "not-found"
            for (n in nodes) {
                if (n.isClickable) { n.performAction(AccessibilityNodeInfo.ACTION_CLICK); return "clicked" }
            }
            for (n in nodes) {
                var p = n.parent; var hop = 0
                while (p != null && hop < 4) {
                    if (p.isClickable) { p.performAction(AccessibilityNodeInfo.ACTION_CLICK); return "clicked-parent" }
                    p = p.parent; hop++
                }
            }
            val r = Rect(); nodes[0].getBoundsInScreen(r)
            return tap(ui, r.exactCenterX(), r.exactCenterY())
        }
        if (cmd.startsWith("tapId:")) {
            val t = cmd.removePrefix("tapId:")
            val root = ui.rootInActiveWindow ?: return "no-window"
            val n = byId(root, t) ?: return "not-found"
            n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return "clicked " + n.viewIdResourceName
        }
        if (cmd.startsWith("tapPoint:")) {
            val pp = cmd.removePrefix("tapPoint:").split(":")
            val x = pp[0].toFloat().toInt(); val y = pp[1].toFloat().toInt()
            val root = ui.rootInActiveWindow ?: return "no-window"
            var best: AccessibilityNodeInfo? = null
            var bestArea = Int.MAX_VALUE
            fun walk(n: AccessibilityNodeInfo, d: Int) {
                if (d > 15) return
                val r = Rect(); n.getBoundsInScreen(r)
                if (r.contains(x, y) && n.isVisibleToUser) {
                    val area = r.width() * r.height()
                    if (n.isClickable && best?.isClickable != true) { best = n; bestArea = 0 }
                    else if (best?.isClickable != true && area < bestArea) { bestArea = area; best = n }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
            }
            walk(root, 0)
            var target = best ?: return "no-node"
            var hops = 0
            while (!target.isClickable && target.parent != null && hops < 4) { target = target.parent; hops++ }
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return "tapPoint " + x + "," + y + " -> " + target.viewIdResourceName +
                " text=" + target.text + " clickable=" + target.isClickable + " ok=" + ok
        }
        if (cmd.startsWith("tap:")) {
            val p = cmd.removePrefix("tap:").split(":")
            return tap(ui, p[0].toFloat(), p[1].toFloat())
        }
        if (cmd.startsWith("swipe:")) {
            val p = cmd.removePrefix("swipe:").split(":")
            val x1 = p[0].toFloat(); val y1 = p[1].toFloat()
            val x2 = p[2].toFloat(); val y2 = p[3].toFloat()
            val now = android.os.SystemClock.uptimeMillis()
            fun ev(t: Long, x: Float, y: Float, a: Int): Boolean {
                val e = android.view.MotionEvent.obtain(now, t, a, x, y, 0)
                e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                val ok = ui.injectInputEvent(e, true)
                e.recycle()
                return ok
            }
            ev(now, x1, y1, android.view.MotionEvent.ACTION_DOWN)
            for (i in 1..8) {
                val f = i / 8f
                ev(now + i * 30L, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f, android.view.MotionEvent.ACTION_MOVE)
            }
            ev(now + 280L, x2, y2, android.view.MotionEvent.ACTION_UP)
            return "swipe"
        }
        if (cmd.startsWith("type:")) {
            val t = cmd.removePrefix("type:")
            val root = ui.rootInActiveWindow ?: return "no-window"
            val node = input(root) ?: return "no-input"
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            return "typed " + ok + " id=" + node.viewIdResourceName
        }
        if (cmd.startsWith("key:")) {
            val k = cmd.removePrefix("key:")
            val code = when (k) {
                "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                "home" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
                "notif" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                else -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            }
            return "global " + ui.performGlobalAction(code)
        }
        if (cmd.startsWith("launch:")) {
            val pkg = cmd.removePrefix("launch:")
            val pm = inst.targetContext.packageManager
            val i = pm.getLaunchIntentForPackage(pkg) ?: return "no-launch-intent"
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            inst.targetContext.startActivity(i)
            return "launched " + pkg
        }
        if (cmd.startsWith("wait:")) {
            Thread.sleep(cmd.removePrefix("wait:").toLong())
            return "waited"
        }
        if (cmd.startsWith("scroll:")) {
            val dir = cmd.removePrefix("scroll:")
            val root = ui.rootInActiveWindow ?: return "no-window"
            val s = scrollable(root) ?: return "no-scrollable"
            return "scroll " + s.performAction(
                if (dir == "up") AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            )
        }
        if (cmd == "windump") {
            val sb2 = StringBuilder()
            runCatching {
                for (w in ui.windows) {
                    val rt = w.root ?: continue
                    sb2.append("WINDOW ").append(w.id).append(" ").append(w.type)
                        .append(" ").append(rt.packageName).append("\n")
                    collect(rt, sb2, 1)
                }
            }
            return if (sb2.isEmpty()) "no-windows" else sb2.toString()
        }
        if (cmd == "flags") {
            val info = ui.serviceInfo ?: android.accessibilityservice.AccessibilityServiceInfo()
            info.flags = info.flags or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            ui.serviceInfo = info
            return "flags=" + info.flags
        }
        if (cmd.startsWith("sh:")) {
            val c = cmd.removePrefix("sh:")
            val pfd = ui.executeShellCommand(c)
            val text = pfd.fileDescriptor.let {
                java.io.FileInputStream(it).bufferedReader().readText()
            }
            runCatching { pfd.close() }
            return "OUT[" + text.take(400) + "]"
        }
        if (cmd == "quit") {
            inst.finish(0, Bundle())
            return "bye"
        }
        if (cmd == "curr") {
            val root = ui.rootInActiveWindow ?: return "no-window"
            return root.packageName.toString()
        }
        return "unknown command"
    }

    private fun tap(ui: UiAutomation, x: Float, y: Float): String {
        val now = android.os.SystemClock.uptimeMillis()
        val down = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        val up = android.view.MotionEvent.obtain(now, now + 40, android.view.MotionEvent.ACTION_UP, x, y, 0)
        down.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        up.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        ui.injectInputEvent(down, true)
        ui.injectInputEvent(up, true)
        down.recycle(); up.recycle()
        return "tapped " + x + "," + y
    }

    private fun collect(n: AccessibilityNodeInfo?, sb: StringBuilder, d: Int) {
        if (n == null || d > 12 || sb.length > 20000) return
        val t = n.text?.toString()?.trim()?.replace("\n", " ").orEmpty()
        val c = n.contentDescription?.toString()?.trim()?.orEmpty()
        val id = n.viewIdResourceName?.substringAfterLast('/').orEmpty()
        val label = if (t.isNotEmpty()) t else c.orEmpty()
        if (label.isNotEmpty() || id.isNotEmpty()) {
            val r = Rect(); n.getBoundsInScreen(r)
            sb.append("  ".repeat(d)).append(label)
            sb.append(" [").append(r.left).append(",").append(r.top).append("][")
                .append(r.right).append(",").append(r.bottom).append("]")
            if (id.isNotEmpty()) sb.append(" #").append(id)
            if (n.isClickable) sb.append(" CLICK")
            if (n.isEditable) sb.append(" EDIT")
            sb.append("\n")
        }
        for (i in 0 until n.childCount) collect(n.getChild(i), sb, d + 1)
    }

    /** 在所有窗口里按文字/描述找节点并打印详情（部分系统页面只能这样看到）。 */
    private var checkNodes = ArrayList<AccessibilityNodeInfo>()

    private fun listChecks(ui: UiAutomation): String {
        checkNodes = ArrayList()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > 25) return
            val cls = n.className?.toString().orEmpty()
            if (n.isCheckable || cls.contains("Switch") || cls.contains("CheckBox")) {
                checkNodes.add(n)
                val r = Rect(); n.getBoundsInScreen(r)
                LogBus.log("CHK " + checkNodes.size + " text=" + n.text + " desc=" + n.contentDescription +
                    " cls=" + cls + " checked=" + n.isChecked + " click=" + n.isClickable + " " + r)
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, d + 1) }
        }
        for (root in allRoots(ui)) walk(root, 0)
        val sb = StringBuilder()
        checkNodes.forEachIndexed { i, n ->
            val r = Rect(); n.getBoundsInScreen(r)
            sb.append(i).append(": text=").append(n.text)
                .append(" desc=").append(n.contentDescription)
                .append(" checked=").append(n.isChecked)
                .append(" click=").append(n.isClickable)
                .append(" ").append(r).append("\n")
        }
        return if (sb.isEmpty()) "none" else sb.toString()
    }

    private fun clickCheck(ui: UiAutomation, idx: Int): String {
        if (idx !in checkNodes.indices) return "bad-index(${checkNodes.size})"
        val n = checkNodes[idx]
        val ok = n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return "clicked $idx -> $ok"
    }

    private fun infoAcross(ui: UiAutomation, t: String): String {
        val sb = StringBuilder()
        for (root in allRoots(ui)) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(t) }.getOrNull() ?: continue
            for (n in nodes) {
                var cur: AccessibilityNodeInfo? = n
                var level = 0
                while (cur != null && level < 4) {
                    val r = Rect(); cur.getBoundsInScreen(r)
                    sb.append("L").append(level)
                        .append(" text=").append(cur.text)
                        .append(" desc=").append(cur.contentDescription)
                        .append(" class=").append(cur.className)
                        .append(" click=").append(cur.isClickable)
                        .append(" checkable=").append(cur.isCheckable)
                        .append(" checked=").append(cur.isChecked)
                        .append(" children=").append(cur.childCount)
                        .append(" ").append(r).append("\n")
                    cur = cur.parent
                    level++
                }
                sb.append("---\n")
            }
        }
        return if (sb.isEmpty()) "none" else sb.toString()
    }

    private fun tapNth(ui: UiAutomation, nth: Int, t: String): String {
        val all = ArrayList<AccessibilityNodeInfo>()
        for (root in allRoots(ui)) {
            runCatching { root.findAccessibilityNodeInfosByText(t) }.getOrNull()?.let { all.addAll(it) }
        }
        if (nth !in all.indices) return "not-found(${all.size})"
        var target: AccessibilityNodeInfo? = all[nth]
        var hop = 0
        while (target != null && hop < 6) {
            if (target.isCheckable || target.isClickable) {
                val r = Rect(); target.getBoundsInScreen(r)
                val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return "clicked " + nth + " " + target.text + "/" + target.contentDescription + " " + r + " -> " + ok
            }
            target = target.parent
            hop++
        }
        return "no-clickable(" + nth + ")"
    }

    private fun findAcross(ui: UiAutomation, t: String): String {
        val sb = StringBuilder()
        for (root in allRoots(ui)) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(t) }.getOrNull() ?: continue
            for (n in nodes) {
                val r = Rect(); n.getBoundsInScreen(r)
                sb.append("NODE text=").append(n.text)
                    .append(" desc=").append(n.contentDescription)
                    .append(" class=").append(n.className)
                    .append(" click=").append(n.isClickable)
                    .append(" checkable=").append(n.isCheckable)
                    .append(" checked=").append(n.isChecked)
                    .append(" bounds=").append(r).append("\n")
            }
        }
        return if (sb.isEmpty()) "none" else sb.toString()
    }

    private fun toggleAcross(ui: UiAutomation, t: String): String {
        for (root in allRoots(ui)) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByText(t) }.getOrNull() ?: continue
            for (n in nodes) {
                var target: AccessibilityNodeInfo? = n
                var hop = 0
                while (target != null && hop < 5) {
                    if (target.isCheckable || target.isClickable) {
                        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        return "toggled " + target.text + "/" + target.contentDescription + " -> " + ok
                    }
                    target = target.parent
                    hop++
                }
            }
        }
        return "not-found"
    }

    private fun allRoots(ui: UiAutomation): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        runCatching { ui.rootInActiveWindow?.let { out.add(it) } }
        runCatching {
            for (w in ui.windows) {
                val r = w.root ?: continue
                if (out.none { it.windowId == w.id }) out.add(r)
            }
        }
        return out
    }

    private fun byId(n: AccessibilityNodeInfo?, t: String): AccessibilityNodeInfo? {
        if (n == null) return null
        if (n.viewIdResourceName.orEmpty().contains(t, true) && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) byId(n.getChild(i), t)?.let { return it }
        return null
    }

    private fun input(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        if ((n.isEditable || n.className?.toString().orEmpty().contains("EditText")) && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) input(n.getChild(i))?.let { return it }
        return null
    }

    private fun scrollable(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (n == null) return null
        if (n.isScrollable && n.isVisibleToUser) return n
        for (i in 0 until n.childCount) scrollable(n.getChild(i))?.let { return it }
        return null
    }
}