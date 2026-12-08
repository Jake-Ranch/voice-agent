package io.github.jakeranch.voiceagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 示教动作：把主人亲手做的一串操作存下来，下次说名字就回放。
 * 存 files/teach/teach.json。
 */
object TeachStore {

    data class Step(
        val action: String,
        val text: String = "",
        val fx: Float = 0f,
        val fy: Float = 0f,
        val pkg: String = "",
        val delayMs: Long = 700,
    )

    data class Seq(
        val id: Long,
        val name: String,
        val at: Long,
        val steps: List<Step>,
    )

    private fun dir(ctx: Context) = File(ctx.filesDir, "teach").apply { runCatching { mkdirs() } }
    private fun file(ctx: Context) = File(dir(ctx), "teach.json")

    fun all(ctx: Context): List<Seq> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val steps = ArrayList<Step>()
                o.optJSONArray("steps")?.let { sa ->
                    for (j in 0 until sa.length()) {
                        val s = sa.optJSONObject(j) ?: continue
                        steps.add(
                            Step(
                                s.optString("action"), s.optString("text"),
                                s.optDouble("fx", 0.0).toFloat(),
                                s.optDouble("fy", 0.0).toFloat(),
                                s.optString("pkg"), s.optLong("delay", 700),
                            ),
                        )
                    }
                }
                Seq(o.optLong("id"), o.optString("name"), o.optLong("at"), steps)
            }
        }.getOrDefault(emptyList())
    }

    /** 录完先存个草稿（名字空着），等主人说完名字再 rename。 */
    fun addDraft(ctx: Context, steps: List<Step>): Seq {
        val id = System.currentTimeMillis()
        val seq = Seq(id, "", id, steps)
        save(ctx, all(ctx) + seq)
        return seq
    }

    fun rename(ctx: Context, id: Long, name: String) {
        val clean = name.trim().take(24)
        save(ctx, all(ctx).map { if (it.id == id) it.copy(name = clean) else it })
    }

    fun remove(ctx: Context, id: Long) {
        save(ctx, all(ctx).filterNot { it.id == id })
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }

    /** 按名字模糊找：去掉"帮我/一下/吧"这类词后比较，再容忍一两个字差异。 */
    fun find(ctx: Context, said: String): Seq? {
        val c = norm(said)
        if (c.length < 2) return null
        val list = all(ctx).filter { it.name.isNotBlank() }
        list.firstOrNull { norm(it.name) == c }?.let { return it }
        list.firstOrNull { val n = norm(it.name); n.length >= 2 && (c.contains(n) || n.contains(c)) }?.let { return it }
        return list.firstOrNull { similar(norm(it.name), c) >= 0.72 }
    }

    private fun norm(s: String): String = s.replace(
        Regex("帮我|给我|麻烦|请|一下|一遍|那个|这个|刚刚|刚才|动作|操作|的|吧|啊|呀|嘛|了|，|。|？|！|\\s"),
        "",
    )

    /** Levenshtein 相似度，短名字容忍度略高。 */
    private fun similar(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = minOf(
                dp[i - 1][j] + 1, dp[i][j - 1] + 1,
                dp[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
            )
        }
        val d = dp[a.length][b.length]
        return 1.0 - d.toDouble() / maxOf(a.length, b.length)
    }

    private fun save(ctx: Context, list: List<Seq>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { seq ->
                val steps = JSONArray()
                seq.steps.forEach { s ->
                    steps.put(
                        JSONObject().put("action", s.action).put("text", s.text)
                            .put("fx", s.fx.toDouble()).put("fy", s.fy.toDouble())
                            .put("pkg", s.pkg).put("delay", s.delayMs),
                    )
                }
                arr.put(
                    JSONObject().put("id", seq.id).put("name", seq.name)
                        .put("at", seq.at).put("steps", steps),
                )
            }
            file(ctx).writeText(arr.toString())
        }
    }
}
