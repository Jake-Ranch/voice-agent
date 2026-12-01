package io.github.jakeranch.voiceagent

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.view.KeyEvent

/**
 * 系统级"一句话办事"：不碰 UI、不走无障碍，直接调系统能力。
 * 对应别人家 Agent 的常见功能：打电话、发短信、设闹钟、计时、放音乐、调音量、截屏。
 */
object IntentSkills {

    /** 从通讯录里按名字找号码；找不到返回 null。 */
    fun findPhone(ctx: Context, name: String): String? {
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(name))
        val proj = arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER)
        ctx.contentResolver.query(uri, proj, null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        // 精确匹配失败时退化成"包含"查询
        val all = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI, all, null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val dn = c.getString(0) ?: continue
                if (dn.contains(name)) return c.getString(1)
            }
        }
        return null
    }

    /** 拨号（只调到拨号盘，不自动拨出，安全）。 */
    fun dial(ctx: Context, number: String, autoCall: Boolean = false): Boolean {
        val action = if (autoCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val i = Intent(action, Uri.parse("tel:" + number.trim()))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }

    /** 免提（代打电话时用）。 */
    fun speakerphone(ctx: Context, on: Boolean): Boolean = runCatching {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = on
        true
    }.getOrDefault(false)

    /** 设闹钟。hour 24 小时制。 */
    fun setAlarm(ctx: Context, hour: Int, minute: Int, label: String = "小千提醒"): Boolean {
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }

    /** 计时器，秒。 */
    fun setTimer(ctx: Context, seconds: Int, label: String = "小千计时"): Boolean {
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }

    /** 播放/暂停音乐。 */
    fun mediaPlayPause(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        true
    }.getOrDefault(false)

    fun mediaNext(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_NEXT))
        true
    }.getOrDefault(false)

    /** 音量：delta 正负调，mute 直接静音。 */
    fun volume(ctx: Context, delta: Int = 0, mute: Boolean = false): Int = runCatching {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (mute) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            0
        } else {
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val target = (cur + delta).coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            target
        }
    }.getOrDefault(-1)

    /** 打开一个系统设置面板。 */
    fun openPanel(ctx: Context, action: String): Boolean = runCatching {
        val i = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        true
    }.getOrDefault(false)

    /** 发短信（需要 SEND_SMS 权限；没有就打开短信 App 预填好）。 */
    fun sms(ctx: Context, number: String, text: String, autoSend: Boolean): Boolean {
        if (autoSend) {
            val ok = runCatching {
                val sm = android.telephony.SmsManager.getDefault()
                sm.sendTextMessage(number, null, text, null, null)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + number)).apply {
            putExtra("sms_body", text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { ctx.startActivity(i); true }.getOrDefault(false)
    }
}
