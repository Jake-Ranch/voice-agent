package io.github.jakeranch.voiceagent

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.WindowManager

/**
 * 示教录制：只记"主人做过什么"，不记原始触摸流。
 * 依靠无障碍事件抓点击 / 长按 / 输入 / 滑动 / 换 App，回放时按这些语义动作重做一遍。
 * 自己 App（示教浮窗）产生的事件全部过滤，所以开始/停止的双指长按不会被录进去。
 */
object TeachRecorder {

    @Volatile private var active = false
    private var appCtx: Context? = null
    private val steps = ArrayList<TeachStore.Step>()
    private var lastAt = 0L
    private var lastPkg = ""
    private var lastTapKey = ""
    private var lastTapAt = 0L
    private var typeIndex = -1
    private var typeAt = 0L
    private var lastScrollAt = 0L
    private var lastScrollDir = ""

    fun isActive(): Boolean = active

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        steps.clear()
        lastAt = System.currentTimeMillis()
        lastPkg = ""
        lastTapKey = ""
        typeIndex = -1
        lastScrollDir = ""
        active = true
        LogBus.log("示教：开始录制")
    }

    fun stop(): List<TeachStore.Step> {
        active = false
        val out = steps.toList()
        LogBus.log("示教：停止录制，共 " + out.size + " 步")
        return out
    }

    fun cancel() {
        active = false
        steps.clear()
    }

    fun onEvent(e: AccessibilityEvent?) {
        if (!active || e == null) return
        val ctx = appCtx ?: return
        val pkg = e.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return
        if (pkg == ctx.packageName) return
        if (pkg == "com.android.systemui") return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> recordClick(ctx, e, pkg)
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> recordLong(ctx, e, pkg)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> recordText(e, pkg)
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> recordScroll(e)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> recordWindow(ctx, pkg)
        }
    }

    private fun recordClick(ctx: Context, e: AccessibilityEvent, pkg: String) {
        val src = runCatching { e.source }.getOrNull() ?: return
        val r = Rect(); src.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return
        val text = (src.text?.toString() ?: src.contentDescription?.toString()).orEmpty().trim().take(40)
        val key = text + "|" + r.left + "," + r.top + "," + r.right + "," + r.bottom
        val now = System.currentTimeMillis()
        if (key == lastTapKey && now - lastTapAt < 400) return
        lastTapKey = key
        lastTapAt = now
        val (fx, fy) = fraction(ctx, r)
        add(
            TeachStore.Step(
                if (text.isNotBlank()) "tap_text" else "tap_point",
                text, fx, fy, pkg, delayMs(now),
            ),
        )
        lastAt = now
    }

    private fun recordLong(ctx: Context, e: AccessibilityEvent, pkg: String) {
        val src = runCatching { e.source }.getOrNull() ?: return
        val r = Rect(); src.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return
        val (fx, fy) = fraction(ctx, r)
        val now = System.currentTimeMillis()
        add(
            TeachStore.Step(
                "long_press", "", fx, fy, pkg, delayMs(now),
            ),
        )
        lastAt = now
    }

    private fun recordText(e: AccessibilityEvent, pkg: String) {
        val src = runCatching { e.source }.getOrNull() ?: return
        if (!src.isEditable) return
        val text = e.text?.joinToString("").orEmpty()
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        if (typeIndex >= 0 && now - typeAt < 2500 && typeIndex == steps.size - 1) {
            steps[typeIndex] = steps[typeIndex].copy(text = text.take(200))
        } else {
            val r = Rect(); src.getBoundsInScreen(r)
            val (fx, fy) = fraction(null, r)
            steps.add(TeachStore.Step("type", text.take(200), fx, fy, pkg, delayMs(now)))
            typeIndex = steps.size - 1
        }
        typeAt = now
        lastAt = now
    }

    private fun recordScroll(e: AccessibilityEvent) {
        val dx = runCatching { e.scrollDeltaX }.getOrDefault(0)
        val dy = runCatching { e.scrollDeltaY }.getOrDefault(0)
        val dir = when {
            dy > 0 || dx > 0 -> "down"
            dy < 0 || dx < 0 -> "up"
            else -> return
        }
        val now = System.currentTimeMillis()
        if (lastScrollDir == dir && now - lastScrollAt < 800) {
            lastScrollAt = now
            return
        }
        lastScrollDir = dir
        lastScrollAt = now
        add(TeachStore.Step("scroll", dir, 0f, 0f, "", delayMs(now)))
        lastAt = now
    }

    private fun recordWindow(ctx: Context, pkg: String) {
        if (pkg == lastPkg) return
        lastPkg = pkg
        val label = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        val now = System.currentTimeMillis()
        add(TeachStore.Step("open_app", label, 0f, 0f, pkg, delayMs(now)))
        lastAt = now
    }

    private fun add(s: TeachStore.Step) {
        if (steps.size >= 120) return
        steps.add(s)
        LogBus.log("示教录到：" + s.action + " " + s.text.take(16) + " @" + s.pkg)
    }

    private fun delayMs(now: Long): Long = (now - lastAt).coerceIn(400L, 3000L)

    private fun fraction(ctx: Context?, r: Rect): Pair<Float, Float> {
        val c = ctx ?: appCtx
        val w: Int
        val h: Int
        if (c != null) {
            val wm = c.getSystemService(WindowManager::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val b = wm.currentWindowMetrics.bounds
                w = b.width(); h = b.height()
            } else {
                val dm = c.resources.displayMetrics
                w = dm.widthPixels; h = dm.heightPixels
            }
        } else {
            w = 1080; h = 2400
        }
        return (r.exactCenterX() / w.coerceAtLeast(1)).coerceIn(0f, 1f) to
            (r.exactCenterY() / h.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
}
