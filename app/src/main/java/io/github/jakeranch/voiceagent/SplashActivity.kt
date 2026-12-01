package io.github.jakeranch.voiceagent

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

/** 开机留白：只有一句「开口，即妥」。 */
class SplashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(15, 20, 25))
        }
        val slogan = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            gravity = Gravity.CENTER
            text = "开口，即妥"
            textSize = 26f
            setTextColor(Color.rgb(226, 201, 150))
            typeface = Typeface.create("serif", Typeface.NORMAL)
            letterSpacing = 0f
        }
        val brand = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            gravity = Gravity.CENTER
            text = "悉　Aide"
            textSize = 13f
            setTextColor(Color.argb(120, 226, 201, 150))
            letterSpacing = 0f
            setPadding(0, 28, 0, 0)
        }
        root.addView(slogan)
        root.addView(brand)
        setContentView(root)
        root.postDelayed({
            startActivity(Intent(this, MainActivity::class.java))
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            finish()
        }, 1_400)
    }
}