package io.github.jakeranch.voiceagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 踩坑记录：某个界面（按包名 + 屏幕特征）上，哪个动作试过但没效果。
 * 下次再来到这里，就把这条提示塞进提示词，避免重复犯错。
 */
object MistakeStore {

    data class Mistake(
        val pkg: String,
        val sig: String,
        val action: String,
        val note: String,
        val count: Int,
        val at: Long,
    )

    private const val MAX = 200

    private fun file(ctx: Context) = File(ctx.filesDir, "mistakes.json")

    /** 屏幕特征：去掉空白后的前 80 个字，足够区分"这是哪个页面"。 */
    fun signatureOf(screenText: String): String =
        screenText.replace(Regex("\\s+"), "").take(80)

    fun all(ctx: Context): List<Mistake> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Mistake(
                    o.optString("pkg"), o.optString("sig"), o.optString("action"),
                    o.optString("note"), o.optInt("count", 1), o.optLong("at"),
                )
            }
        }.getOrDefault(emptyList())
    }

    /** 同一个界面同一个动作只记一条，次数累加。 */
    fun record(ctx: Context, pkg: String, screenText: String, action: String, note: String) {
        if (action.isBlank()) return
        val sig = signatureOf(screenText)
        if (sig.isBlank()) return
        val list = all(ctx).toMutableList()
        val idx = list.indexOfFirst { it.pkg == pkg && it.sig == sig && it.action == action }
        if (idx >= 0) {
            val old = list[idx]
            list[idx] = old.copy(count = old.count + 1, note = note, at = System.currentTimeMillis())
        } else {
            list.add(Mistake(pkg, sig, action, note, 1, System.currentTimeMillis()))
        }
        if (list.size > MAX) list.subList(0, list.size - MAX).clear()
        save(ctx, list)
        LogBus.log("记下踩坑：" + pkg + " / " + action + " / " + note)
    }

    /** 当前界面踩过的坑，给提示词用。 */
    fun hintFor(ctx: Context, pkg: String, screenText: String): String {
        val sig = signatureOf(screenText)
        val hits = all(ctx).filter { it.pkg == pkg && it.sig == sig }
        if (hits.isEmpty()) return ""
        return hits.sortedByDescending { it.at }.take(3).joinToString("\n") {
            "- 动作 " + it.action + " 以前在这里" + it.note + "（" + it.count + " 次），别再这么做"
        }
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }

    private fun save(ctx: Context, list: List<Mistake>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { m ->
                arr.put(
                    JSONObject().put("pkg", m.pkg).put("sig", m.sig).put("action", m.action)
                        .put("note", m.note).put("count", m.count).put("at", m.at),
                )
            }
            file(ctx).writeText(arr.toString())
        }
    }
}
