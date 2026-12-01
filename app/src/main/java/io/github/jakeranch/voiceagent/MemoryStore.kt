package io.github.jakeranch.voiceagent

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 长期记忆：像电脑上的 agent 一样，存成本地文件，而不是塞在偏好设置里。
 *
 * - 平时存在 app 私有目录 files/memory/<档案名>.json（升级 App 不丢）
 * - 卸载重装会清掉私有目录，所以支持「导出到文件 / 从文件导入」：
 *   导出到你自己的目录（例如文档/小悉记忆.json），重装后导入即可捡回来
 * - 可以建多份档案（相当于“另一个对话的记忆”），随时切换
 */
object MemoryStore {

    private const val DIR = "memory"
    private const val KEY_CURRENT = "memory_profile"
    private const val DEFAULT_PROFILE = "默认"

    data class Entry(val text: String, val at: Long)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { runCatching { mkdirs() } }

    private fun safeName(n: String): String =
        n.trim().ifBlank { DEFAULT_PROFILE }.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40)

    private fun fileOf(ctx: Context, profile: String = current(ctx)): File =
        File(dir(ctx), safeName(profile) + ".json")

    // ── 档案 ──

    fun current(ctx: Context): String =
        prefs(ctx).getString(KEY_CURRENT, DEFAULT_PROFILE)?.ifBlank { DEFAULT_PROFILE } ?: DEFAULT_PROFILE

    fun switchTo(ctx: Context, profile: String) {
        prefs(ctx).edit().putString(KEY_CURRENT, safeName(profile)).apply()
    }

    fun profiles(ctx: Context): List<String> {
        val names = dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.map { it.nameWithoutExtension }?.sorted().orEmpty()
        return if (names.isEmpty()) listOf(current(ctx)) else (names + current(ctx)).distinct().sorted()
    }

    fun createProfile(ctx: Context, name: String): String {
        val n = safeName(name)
        if (!fileOf(ctx, n).exists()) fileOf(ctx, n).writeText("[]")
        switchTo(ctx, n)
        return n
    }

    // ── 读写 ──

    fun all(ctx: Context): List<Entry> = readFile(fileOf(ctx))

    fun remember(ctx: Context, text: String) {
        val t = text.trim()
        if (t.isBlank()) return
        val f = fileOf(ctx)
        val list = readFile(f).toMutableList()
        if (list.none { it.text == t }) list.add(Entry(t, System.currentTimeMillis()))
        writeFile(f, list)
        LogBus.log("记住：" + t.take(40))
    }

    fun forget(ctx: Context, text: String) {
        val f = fileOf(ctx)
        writeFile(f, readFile(f).filterNot { it.text == text })
    }

    fun clear(ctx: Context) {
        writeFile(fileOf(ctx), emptyList())
    }

    /**
     * 只挑跟当前指令相关的几条记忆（像成熟 agent 的检索式记忆，而不是全量注入）。
     * 做法很轻：字符二元组重合度打分，习惯条目永远带上。
     */
    fun relevant(ctx: Context, query: String, limit: Int = 6): List<Entry> {
        val all = all(ctx)
        if (all.size <= limit) return all
        val q = grams(query)
        fun score(t: String): Int {
            val g = grams(t)
            return g.count { it in q }
        }
        val picked = all.sortedByDescending { score(it.text) }.take(limit).toMutableList()
        all.filter { it.text.startsWith("[习惯]") }.forEach { h ->
            if (picked.none { it.text == h.text }) picked.add(h)
        }
        return picked
    }

    private fun grams(s: String): Set<String> {
        val t = s.lowercase().replace(Regex("[\\s，。,.!！?？]"), "")
        val out = HashSet<String>()
        for (i in 0 until t.length - 1) out.add(t.substring(i, i + 2))
        return out
    }

    /** 给提示词用的紧凑文本。 */
    fun promptBlock(ctx: Context): String =
        all(ctx).takeLast(20).joinToString("\n") { "- " + it.text }

    // ── 导出 / 导入 ──

    fun exportTo(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(dumpJson(ctx).toByteArray(Charsets.UTF_8))
        } != null
    }.getOrDefault(false)

    fun importFrom(ctx: Context, uri: Uri): Boolean = runCatching {
        val json = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: return false
        loadJson(ctx, json)
    }.getOrDefault(false)

    fun dumpJson(ctx: Context): String {
        val arr = JSONArray()
        readFile(fileOf(ctx)).forEach { e ->
            arr.put(JSONObject().put("text", e.text).put("at", e.at))
        }
        return JSONObject()
            .put("app", "悉Aide")
            .put("profile", current(ctx))
            .put("savedAt", System.currentTimeMillis())
            .put("memories", arr)
            .toString(2)
    }

    /** 导入：合并进当前档案（同一条只留一份）。 */
    fun loadJson(ctx: Context, json: String): Boolean = runCatching {
        val obj = JSONObject(json)
        val arr = obj.optJSONArray("memories") ?: JSONArray()
        val f = fileOf(ctx)
        val list = readFile(f).toMutableList()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("text").trim()
            if (t.isBlank()) continue
            if (list.none { it.text == t }) list.add(Entry(t, o.optLong("at", System.currentTimeMillis())))
        }
        writeFile(f, list)
        LogBus.log("导入记忆 " + arr.length() + " 条，当前共 " + list.size + " 条")
        true
    }.getOrDefault(false)

    // ── 底层 ──

    private fun readFile(f: File): List<Entry> {
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val t = o.optString("text")
                if (t.isBlank()) null else Entry(t, o.optLong("at"))
            }
        }.getOrDefault(emptyList())
    }

    private fun writeFile(f: File, list: List<Entry>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { e -> arr.put(JSONObject().put("text", e.text).put("at", e.at)) }
            f.parentFile?.mkdirs()
            f.writeText(arr.toString())
        }
    }
}
