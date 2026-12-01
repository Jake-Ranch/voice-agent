package io.github.jakeranch.voiceagent

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import kotlin.math.abs

/**
 * 悬浮球：点一下 = 直接开始听指令，不用再喊「小悉小悉」。
 * 可拖动，松手时没怎么移动才算"点了"。
 */
class FloatingBall(private val ctx: Context, private val onTap: () -> Unit) {

    private val wm: WindowManager? =
        ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private var root: android.view.View? = null
    private var lp: WindowManager.LayoutParams? = null

    fun isShowing(): Boolean = root != null

    fun isPermitted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)

    fun show() {
        if (root != null) return
        val w = wm ?: return
        if (!isPermitted()) {
            LogBus.log("悬浮球未显示：还没有「显示在其他应用上层」权限")
            return
        }
        val d = ctx.resources.displayMetrics.density
        val size = (46 * d).toInt()
        // 用 App 图标，不再写大字
        val view = ImageView(ctx).apply {
            // 只画图标里的图形，避免方底图标的直角露在圆形里
            setImageResource(R.drawable.ic_launcher_fg)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                // 砖红描边：和系统无障碍快捷键那种灰白图标区分开
                setStroke((2 * d).toInt(), 0xFFB5462F.toInt())
            }
            setPadding((3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt())
            clipToOutline = true
            outlineProvider = ViewOutlineProvider.BACKGROUND
            alpha = 0.94f
        }
        val params = WindowManager.LayoutParams(
            size,
            size,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 贴右边缘、屏幕中部偏上，避免挡住标题栏
            x = ctx.resources.displayMetrics.widthPixels - (size * 0.62f).toInt()
            y = (ctx.resources.displayMetrics.heightPixels * 0.72f).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    runCatching { w.updateViewLayout(v, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onTap()
                    true
                }
                else -> false
            }
        }
        runCatching { w.addView(view, params) }
            .onSuccess { root = view; lp = params; LogBus.log("悬浮球已显示") }
            .onFailure { LogBus.log("悬浮球添加失败：" + (it.message ?: it.javaClass.simpleName)) }
    }

    fun hide() {
        val v = root ?: return
        runCatching { wm?.removeView(v) }
        root = null
        lp = null
    }
}
