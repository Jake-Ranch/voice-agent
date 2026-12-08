package io.github.jakeranch.voiceagent

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.delay

/**
 * 固定点击流程：用无障碍一步步点系统设置，把小悉输入法打开，再把键盘切回搜狗。
 * 全程不经过大模型，避免"点歪了"。
 */
object SetupFlow {

    private fun imeEnabled(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(InputMethodManager::class.java)
            .enabledInputMethodList.any { it.id.contains("XiIme") }
    }.getOrDefault(false)

    private fun defaultIme(ctx: Context): String = runCatching {
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty()
    }.getOrDefault("")

    suspend fun enableIme(ctx: Context): String {
        val h = HandsService.instance ?: return "先开无障碍，才能自动点设置"
        if (imeEnabled(ctx)) return "小悉输入法已经是开着的"
        val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }.onFailure { return "打不开输入法设置" }
        delay(1_500)

        if (!(h.tapByText("输入法管理") || h.tapByTextContains("输入法管理"))) {
            return "没找到「输入法管理」，请手动开启"
        }
        h.boundsOfText("输入法管理")?.let {
            SetupWizard.record(ctx, "输入法", "点「输入法管理」", it.exactCenterX(), it.exactCenterY(), "ok")
        }
        delay(1_500)

        val row = h.boundsOfText("小悉输入法") ?: return "列表里没有「小悉输入法」，请手动开启"
        val (screenW, _) = h.screenSize()
        // 直接找同一行里的「未启用」按钮，比按屏幕宽度猜右边准
        val btn = h.boundsOfTextOnSameRow("未启用", "小悉输入法")
            ?: h.boundsOfTextOnSameRow("已启用", "小悉输入法")
        if (btn != null) {
            h.tapAt(btn.exactCenterX(), btn.exactCenterY())
            SetupWizard.record(ctx, "输入法", "点「未启用」开关", btn.exactCenterX(), btn.exactCenterY(), "ok")
            LogBus.log("自动开启输入法：点开关按钮 (" + btn.exactCenterX() + "," + btn.exactCenterY() + ")")
        } else {
            val toggleX = screenW * 0.86f
            h.tapAt(toggleX, row.exactCenterY())
            SetupWizard.record(ctx, "输入法", "按行右侧兜底点开关", toggleX, row.exactCenterY(), "ok")
            LogBus.log("自动开启输入法：按行右侧兜底 (" + toggleX + "," + row.exactCenterY() + ")")
        }
        delay(1_300)

        // 第一下没中就先看有没有确认框，不盲目补点（补点可能把刚开的又关掉）
        if (!imeEnabled(ctx)) {
            val dump = h.dumpText()
            if (dump.contains("注意") || dump.contains("确定")) {
                val ok = h.tapByText("确定") || h.tapByTextContains("确定")
                h.boundsOfText("确定")?.let {
                    SetupWizard.record(
                        ctx, "输入法", "确认弹窗点「确定」", it.exactCenterX(), it.exactCenterY(),
                        if (ok) "ok" else "fail",
                    )
                }
                delay(1_200)
            }
        }

        // MIUI 会弹「注意：重启后需解锁才能运行此应用」确认框
        if (h.dumpText().contains("注意")) {
            val ok = h.tapByText("确定") || h.tapByTextContains("确定")
            h.boundsOfText("确定")?.let {
                SetupWizard.record(
                    ctx, "输入法", "弹窗点「确定」", it.exactCenterX(), it.exactCenterY(),
                    if (ok) "ok" else "fail",
                )
            }
            delay(1_200)
        }
        if (!imeEnabled(ctx)) return "没点开，请手动开启"

        // 开启后系统会把它设成默认键盘：立刻切回搜狗
        repeat(2) {
            h.back()
            delay(700)
        }
        if (h.tapByText("当前输入法") || h.tapByTextContains("当前输入法")) {
            h.boundsOfText("当前输入法")?.let {
                SetupWizard.record(ctx, "输入法", "点「当前输入法」", it.exactCenterX(), it.exactCenterY(), "ok")
            }
            delay(1_200)
            if (h.tapByText("搜狗输入法小米版") || h.tapByTextContains("搜狗")) {
                h.boundsOfText("搜狗")?.let {
                    SetupWizard.record(ctx, "输入法", "切回「搜狗」", it.exactCenterX(), it.exactCenterY(), "ok")
                }
                delay(500)
                val ok = h.tapByText("确定") || h.tapByTextContains("确定")
                h.boundsOfText("确定")?.let {
                    SetupWizard.record(
                        ctx, "输入法", "确认切回", it.exactCenterX(), it.exactCenterY(),
                        if (ok) "ok" else "fail",
                    )
                }
                delay(800)
            }
        }
        return if (defaultIme(ctx).contains("XiIme")) {
            "小悉输入法已开启，但键盘还是它，请在「当前输入法」里切回搜狗"
        } else {
            "小悉输入法已开启，键盘仍是搜狗"
        }
    }
}
