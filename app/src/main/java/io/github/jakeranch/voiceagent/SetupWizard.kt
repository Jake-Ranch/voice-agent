package io.github.jakeranch.voiceagent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * 一键配置向导：把"装完要开的权限"收进一个弹窗，用户点一次之后，
 * 运行期权限弹窗、电池白名单、输入法、悬浮窗都由无障碍自动点掉；
 * 只有「无障碍服务」本身必须主人手动开（系统安全限制，任何 App 都代不了）。
 *
 * 每一次自动点击都把「第几步、点什么、像素坐标、屏幕比例、结果」写进
 * files/setup_steps.jsonl，顺序和坐标都能回放、排查。
 */
object SetupWizard {

    data class Item(val id: String, val name: String, val ok: Boolean, val manual: Boolean = false)

    /** 记录文件：一行一步。 */
    fun recordFile(ctx: Context) = java.io.File(ctx.filesDir, "setup_steps.jsonl")

    fun clear(ctx: Context) {
        runCatching { recordFile(ctx).writeText("") }
    }

    private fun nextOrder(ctx: Context): Int {
        val f = recordFile(ctx)
        if (!f.exists()) return 1
        return runCatching { f.readLines().count { it.isNotBlank() } + 1 }.getOrDefault(1)
    }

    /** 记一步：坐标同时记像素和 0~1 比例，换分辨率也能复用。 */
    fun record(ctx: Context, step: String, action: String, x: Float, y: Float, result: String) {
        runCatching {
            val (w, h) = screenSize(ctx)
            val obj = JSONObject()
                .put("order", nextOrder(ctx))
                .put("step", step)
                .put("action", action)
                .put("x", x.toInt())
                .put("y", y.toInt())
                .put("fx", String.format(java.util.Locale.US, "%.4f", x / w))
                .put("fy", String.format(java.util.Locale.US, "%.4f", y / h))
                .put("result", result)
                .put("at", System.currentTimeMillis())
            recordFile(ctx).appendText(obj.toString() + "\n")
            LogBus.log("配置记录 #" + obj.optInt("order") + " " + step + " · " + action +
                " (" + x.toInt() + "," + y.toInt() + ") -> " + result)
        }
    }

    private fun screenSize(ctx: Context): Pair<Float, Float> {
        val h = HandsService.instance
        if (h != null) {
            val (w, hh) = h.screenSize()
            if (w > 0 && hh > 0) return w.toFloat() to hh.toFloat()
        }
        val dm = ctx.resources.displayMetrics
        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
    }

    // ───────────────────────── 状态 ─────────────────────────

    fun status(ctx: Context): List<Item> {
        val out = ArrayList<Item>()
        fun perm(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        out.add(Item("mic", "麦克风（听唤醒词）", perm(Manifest.permission.RECORD_AUDIO)))
        out.add(Item("notif", "通知（常驻提示）",
            Build.VERSION.SDK_INT < 33 || perm("android.permission.POST_NOTIFICATIONS")))
        out.add(Item("camera", "相机（拍照搜同款）", perm(Manifest.permission.CAMERA)))
        out.add(Item("calendar", "日历（记日程）",
            perm(Manifest.permission.READ_CALENDAR) && perm(Manifest.permission.WRITE_CALENDAR)))
        out.add(Item("contacts", "通讯录（按名字打电话）", perm(Manifest.permission.READ_CONTACTS)))
        if (Build.VERSION.SDK_INT <= 28) {
            out.add(Item("storage", "存储（把照片存进相册）", perm(Manifest.permission.WRITE_EXTERNAL_STORAGE)))
        }
        out.add(Item("a11y", "无障碍服务（动手点屏幕）", a11yEnabled(ctx), manual = true))
        out.add(Item("ime", "小悉输入法（给自绘输入框塞字）", imeEnabled(ctx)))
        out.add(Item("overlay", "悬浮窗（倾听提示/悬浮球）", Settings.canDrawOverlays(ctx)))
        out.add(Item("battery", "电池不限制（后台常驻）", batteryOk(ctx)))
        return out
    }

    fun a11yEnabled(ctx: Context): Boolean {
        val v = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val pkg = ctx.packageName
        return v.split(':').any {
            it.equals("$pkg/.HandsService", true) ||
                it.equals("$pkg/$pkg.HandsService", true)
        }
    }

    fun imeEnabled(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(InputMethodManager::class.java)
            .enabledInputMethodList.any { it.id.contains("XiIme") }
    }.getOrDefault(false)

    fun batteryOk(ctx: Context): Boolean = runCatching {
        val pm = ctx.getSystemService(PowerManager::class.java)
        pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }.getOrDefault(false)

    // ───────────────────────── 自动点击 ─────────────────────────

    /** 在当前弹窗里找这些按钮并点，记录坐标和顺序。返回是否点到了。 */
    fun tapAnyOf(ctx: Context, step: String, labels: List<String>): Boolean {
        val h = HandsService.instance ?: return false
        for (label in labels) {
            val r = h.boundsOfText(label) ?: continue
            val x = r.exactCenterX()
            val y = r.exactCenterY()
            val ok = h.tapAt(x, y)
            record(ctx, step, "点「" + label + "」", x, y, if (ok) "ok" else "fail")
            if (ok) return true
        }
        return false
    }

    /**
     * 授权弹窗自动点"允许"：只在这些包/文案的弹窗上动手，避免误点别处。
     * 最多等 timeoutMs，权限到齐就停。
     */
    fun confirmPermissionDialogs(ctx: Context, timeoutMs: Long = 20_000): Boolean {
        val h = HandsService.instance ?: return false
        val deadline = System.currentTimeMillis() + timeoutMs
        var tapped = 0
        while (System.currentTimeMillis() < deadline) {
            if (runtimePermsOk(ctx)) return true
            val pkg = runCatching { h.currentPackage() }.getOrNull().orEmpty()
            val dialogish = pkg.contains("permission", true) || pkg.contains("security", true) ||
                pkg.contains("packageinstaller", true)
            if (dialogish) {
                val clicked = tapAnyOf(
                    ctx, "授权弹窗",
                    listOf("仅在使用中允许", "使用应用时允许", "使用时允许", "始终允许", "允许", "确定", "同意"),
                )
                if (clicked) {
                    tapped++
                    Thread.sleep(600)
                } else {
                    Thread.sleep(300)
                }
            } else {
                Thread.sleep(300)
            }
        }
        return runtimePermsOk(ctx)
    }

    fun runtimePermsOk(ctx: Context): Boolean {
        fun ok(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val notif = Build.VERSION.SDK_INT < 33 || ok("android.permission.POST_NOTIFICATIONS")
        val storage = Build.VERSION.SDK_INT > 28 || ok(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return ok(Manifest.permission.RECORD_AUDIO) && ok(Manifest.permission.CAMERA) &&
            ok(Manifest.permission.READ_CALENDAR) && ok(Manifest.permission.WRITE_CALENDAR) &&
            ok(Manifest.permission.READ_CONTACTS) && notif && storage
    }

    /** 电池白名单：MIUI 是「后台配置 → 无限制」，AOSP 是「允许」弹窗。 */
    fun requestBatteryExemption(ctx: Context): Boolean {
        if (batteryOk(ctx)) return true
        val h = HandsService.instance ?: return false
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { return false }
        Thread.sleep(1_600)
        // MIUI: 点「无限制」这一项
        val unlimited = h.boundsOfText("无限制")
        if (unlimited != null) {
            val ok = h.tapAt(unlimited.exactCenterX(), unlimited.exactCenterY())
            record(
                ctx, "电池白名单", "点「无限制」", unlimited.exactCenterX(), unlimited.exactCenterY(),
                if (ok) "ok" else "fail",
            )
            Thread.sleep(1_200)
        }
        // AOSP / 其他 ROM：确认弹窗
        repeat(4) {
            if (batteryOk(ctx)) return true
            tapAnyOf(ctx, "电池白名单", listOf("允许", "确定", "是"))
            Thread.sleep(500)
        }
        return batteryOk(ctx)
    }

    /** 悬浮窗：设置页里找到本应用行，点右边开关。 */
    fun enableOverlay(ctx: Context): Boolean {
        if (Settings.canDrawOverlays(ctx)) return true
        val h = HandsService.instance ?: return false
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { return false }
        Thread.sleep(1_500)
        val row = h.boundsOfText("悉Aide") ?: h.boundsOfText("小悉")
        if (row != null) {
            val (w, _) = h.screenSize()
            val x = (w - 80f).coerceAtLeast(row.right - 40f)
            val y = row.exactCenterY()
            val ok = h.tapAt(x, y)
            record(ctx, "悬浮窗", "点右侧开关", x, y, if (ok) "ok" else "fail")
            Thread.sleep(1_200)
            tapAnyOf(ctx, "悬浮窗", listOf("允许", "确定", "是"))
            Thread.sleep(800)
        } else {
            LogBus.log("悬浮窗：设置页没找到本应用行")
        }
        return Settings.canDrawOverlays(ctx)
    }

    /**
     * 自动跑完"能自动的部分"：电池 → 输入法 → 悬浮窗。
     * 无障碍本身必须是开的；没开就返回提示，让主人手动开一次。
     */
    suspend fun runAuto(ctx: Context, onStep: (String) -> Unit = {}): String {
        val h = HandsService.instance ?: return "无障碍还没开：先在设置里打开「小悉操作」，之后我就能全自动点"
        var done = 0
        var total = 0
        if (!batteryOk(ctx)) {
            total++
            onStep("正在申请电池白名单…")
            if (requestBatteryExemption(ctx)) done++ else LogBus.log("电池白名单没开成")
        }
        if (!imeEnabled(ctx)) {
            total++
            onStep("正在打开小悉输入法…")
            val msg = SetupFlow.enableIme(ctx)
            LogBus.log("输入法：" + msg)
            if (imeEnabled(ctx)) done++
        }
        if (!Settings.canDrawOverlays(ctx)) {
            total++
            onStep("正在打开悬浮窗权限…")
            if (enableOverlay(ctx)) done++
        }
        runCatching { h.back() }
        delay(400)
        return when {
            total == 0 -> "都已经是开着的"
            done == total -> "自动配置完成：电池、输入法、悬浮窗都开好了"
            else -> "自动开了 " + done + "/" + total + " 项，剩下的看日志或手动补一下"
        }
    }

    /** 把记录读出来给弹窗看。 */
    fun recordText(ctx: Context): String {
        val f = recordFile(ctx)
        if (!f.exists()) return "还没有配置记录"
        return f.readLines().takeLast(60).joinToString("\n")
    }
}
