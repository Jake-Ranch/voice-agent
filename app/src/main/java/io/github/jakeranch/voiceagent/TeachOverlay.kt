package io.github.jakeranch.voiceagent

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

/**
 * 示教小把手：一个悬浮在屏幕边上的小条（不挡其他区域）。
 *
 * 为什么是「双指长按这个小把手」而不是「双指长按屏幕任意位置」：
 * 普通 App 拿不到全屏原始触摸（除非开触摸探索，会把单击变成悬停，等于废掉手机）。
 * 小把手上的双指长按可以 100% 可靠识别，其余屏幕照样正常使用。
 *
 * 判定：两根手指同时按住 ≥650ms；原地轻点一下也能触发（备用）。
 */
object TeachOverlay {

    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null
    private var handler: Handler? = null
    private var trigger: (() -> Unit)? = null
    private var recording = false
    private var twoDown = false
    private var fired = false
    private var downAt = 0L
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false
    private var pendingShow = false
    private val main = Handler(Looper.getMainLooper())

    private val twoFingerRunnable = Runnable {
        if (twoDown && !fired) {
            fired = true
            LogBus.log("示教：检测到双指长按")
            trigger?.invoke()
        }
    }

    fun isShowing(): Boolean = view != null

    fun show(ctx: Context, onTrigger: () -> Unit): Boolean {
        if (!Settings.canDrawOverlays(ctx)) return false
        trigger = onTrigger
        if (view != null) {
            setRecording(false)
            return true
        }
        if (pendingShow) return true
        pendingShow = true
        val app = ctx.applicationContext
        main.post {
            pendingShow = false
            build(app)
        }
        return true
    }

    /** 必须在主线程建 View：悬浮窗是 UI 对象。 */
    private fun build(app: Context) {
        if (view != null) return
        val wm0 = app.getSystemService(WindowManager::class.java) ?: return
        handler = main
        val density = app.resources.displayMetrics.density
        // 小一点、像个图标：一个按钮大小
        val width = (56 * density).toInt()
        val height = (56 * density).toInt()
        val (sw, sh) = screenSize(app)
        val p = WindowManager.LayoutParams(
            width, height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (sw - width - (10 * density).toInt()).coerceAtLeast(0)
            y = ((sh - height) / 2).coerceAtLeast(120)
        }
        val tv = TextView(app).apply {
            text = "▶"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = 20 * density
                setColor(Color.parseColor("#CC1F1F1F"))
            }
            alpha = 0.92f
        }
        tv.setOnTouchListener { _, ev -> onTouch(app, ev) }
        val ok = runCatching { wm0.addView(tv, p) }.isSuccess
        if (!ok) {
            LogBus.log("示教浮窗加不上")
            return
        }
        wm = wm0
        view = tv
        params = p
        recording = false
        LogBus.log("示教：小把手已显示")
    }

    fun setRecording(rec: Boolean) {
        recording = rec
        main.post {
            val tv = view ?: return@post
            tv.text = if (rec) "■" else "▶"
            tv.contentDescription = if (rec) "停止示教" else "开始示教"
            (tv.background as? GradientDrawable)?.setColor(
                if (rec) Color.parseColor("#DCC62828") else Color.parseColor("#CC1F1F1F"),
            )
        }
    }

    fun hide() {
        trigger = null
        main.post {
            handler?.removeCallbacksAndMessages(null)
            runCatching { view?.let { wm?.removeView(it) } }
            view = null
            params = null
            wm = null
            handler = null
            recording = false
            twoDown = false
            fired = false
        }
    }

    private fun onTouch(ctx: Context, ev: MotionEvent): Boolean {
        val p = params ?: return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fired = false
                moved = false
                twoDown = false
                downAt = System.currentTimeMillis()
                downX = ev.rawX
                downY = ev.rawY
                startX = p.x
                startY = p.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount >= 2) {
                    twoDown = true
                    handler?.removeCallbacks(twoFingerRunnable)
                    handler?.postDelayed(twoFingerRunnable, 650)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount == 1 && !twoDown) {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        val (sw, sh) = screenSize(ctx)
                        p.x = (startX + dx.toInt()).coerceIn(0, (sw - (view?.width ?: 0)).coerceAtLeast(0))
                        p.y = (startY + dy.toInt()).coerceIn(0, (sh - (view?.height ?: 0)).coerceAtLeast(0))
                        runCatching { wm?.updateViewLayout(view, p) }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                handler?.removeCallbacks(twoFingerRunnable)
                twoDown = false
                if (ev.actionMasked == MotionEvent.ACTION_UP && !fired && !moved &&
                    System.currentTimeMillis() - downAt < 700
                ) {
                    fired = true
                    LogBus.log("示教：点了一下小把手（开始/停止）")
                    trigger?.invoke()
                }
            }
        }
        return true
    }

    private fun screenSize(ctx: Context): Pair<Int, Int> {
        val wm0 = ctx.getSystemService(WindowManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val b = wm0.currentWindowMetrics.bounds
            return b.width() to b.height()
        }
        val dm = ctx.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }
}
