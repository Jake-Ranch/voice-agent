package io.github.jakeranch.voiceagent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.inputmethod.InputMethodManager

/**
 * 装完/重装后自检：无障碍、输入法、悬浮窗、麦克风、通知。
 * 缺什么就主动弹窗把用户带到对应的系统设置页，不让用户"用着用着说没权限"。
 */
object SetupCheck {

    data class Missing(val name: String, val intent: Intent, val hint: String = "")

    fun missing(ctx: Context): List<Missing> {
        val list = ArrayList<Missing>()

        // 1) 无障碍服务
        val a11y = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        val target = ctx.packageName + "/.HandsService"
        val a11yOn = a11y.split(':').any {
            it.equals(target, true) || it.equals(ctx.packageName + "/io.github.jakeranch.voiceagent.HandsService", true)
        }
        if (!a11yOn) {
            list.add(Missing("无障碍服务（操作手机要用）", Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
        }

        // 2) 小悉输入法（往自绘输入框里塞字要用）
        val imeOn = runCatching {
            val imm = ctx.getSystemService(InputMethodManager::class.java)
            imm.enabledInputMethodList.any { it.id.contains("XiIme") }
        }.getOrDefault(false)
        if (!imeOn) {
            list.add(
                Missing(
                    "小悉输入法（打字搜索要用）",
                    Intent(Settings.ACTION_INPUT_METHOD_SETTINGS),
                    "开完记得把「当前输入法」切回搜狗，否则键盘会换成小悉输入法",
                ),
            )
        }

        // 3) 悬浮窗
        if (!Settings.canDrawOverlays(ctx)) {
            list.add(
                Missing(
                    "悬浮窗（倾听提示、悬浮球要用）",
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName)),
                ),
            )
        }

        // 4) 麦克风
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            list.add(
                Missing(
                    "麦克风权限",
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)),
                ),
            )
        }

        // 5) 通知（Android 13+，常驻通知和权限提示要用）
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            list.add(
                Missing(
                    "通知权限",
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                ),
            )
        }
        return list
    }
}
