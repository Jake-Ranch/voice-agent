package io.github.jakeranch.voiceagent

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 示教动作列表：看主人教过的动作序列，点一下回放，也能删。
 */
class TeachActivity : Activity() {

    private lateinit var list: LinearLayout
    private val fmt = java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
    private val density by lazy { resources.displayMetrics.density }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (14 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FBF8F3"))
        }
        root.addView(TextView(this).apply {
            text = "示教动作"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#2B2B2B"))
            setPadding(pad, pad * 2, pad, pad / 2)
        })
        root.addView(TextView(this).apply {
            text = "对小悉说「学我做」「模仿我的操作」「记录我的操作」，" +
                "再把要做的事亲手做一遍，结束和开始都是双指长按屏幕边上的「示教」小把手。"
            textSize = 13f
            setTextColor(Color.GRAY)
            setPadding(pad, 0, pad, pad)
        })
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, pad * 2)
        }
        root.addView(
            ScrollView(this).apply {
                addView(list)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                )
            },
        )
        setContentView(root)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        list.removeAllViews()
        val all = TeachStore.all(this)
        if (all.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "还没有教过动作。\n对小悉说「学我做」试试。"
                textSize = 15f
                setTextColor(Color.GRAY)
                setPadding(0, (24 * density).toInt(), 0, 0)
            })
            return
        }
        for (seq in all.reversed()) {
            list.addView(card(seq))
        }
    }

    private fun card(seq: TeachStore.Seq): LinearLayout {
        val pad = (14 * density).toInt()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = (10 * density).toInt() }
        }
        card.addView(TextView(this).apply {
            text = (if (seq.name.isBlank()) "未命名动作" else seq.name) + "  ·  " + seq.steps.size + " 步"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#2B2B2B"))
        })
        card.addView(TextView(this).apply {
            text = fmt.format(java.util.Date(seq.at))
            textSize = 12f
            setTextColor(Color.GRAY)
        })
        val preview = seq.steps.take(8).joinToString("\n") { stepText(it) }
        card.addView(TextView(this).apply {
            text = preview + if (seq.steps.size > 8) "\n…… 还有 " + (seq.steps.size - 8) + " 步" else ""
            textSize = 12f
            setTextColor(Color.parseColor("#555555"))
            setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(Button(this).apply {
            text = "回放"
            setOnClickListener { replay(seq) }
        })
        row.addView(Button(this).apply {
            text = "删除"
            setOnClickListener {
                TeachStore.remove(this@TeachActivity, seq.id)
                LogBus.log("示教删除：" + seq.name)
                render()
            }
        })
        card.addView(row)
        return card
    }

    private fun stepText(s: TeachStore.Step): String = when (s.action) {
        "open_app" -> "打开 " + s.text
        "tap_text" -> "点「" + s.text + "」"
        "tap_point" -> "点屏幕 (" + "%.2f".format(s.fx) + "," + "%.2f".format(s.fy) + ")"
        "long_press" -> "长按 (" + "%.2f".format(s.fx) + "," + "%.2f".format(s.fy) + ")"
        "type" -> "输入《" + s.text.take(20) + "》"
        "scroll" -> "滑动 " + s.text
        "back" -> "返回"
        else -> s.action
    }

    private fun replay(seq: TeachStore.Seq) {
        Toast.makeText(this, "开始回放「" + seq.name + "」", Toast.LENGTH_SHORT).show()
        Thread {
            val msg = runCatching {
                kotlinx.coroutines.runBlocking { TeachPlayer.play(this@TeachActivity, seq) }
            }.getOrElse { "回放失败：" + (it.message ?: it.javaClass.simpleName) }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }
}
