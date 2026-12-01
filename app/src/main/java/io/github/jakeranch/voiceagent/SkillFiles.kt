package io.github.jakeranch.voiceagent

import android.content.Context
import java.io.File

/**
 * 文件化技能：把"这类事该怎么做"写成 md 放在 files/skills/，
 * 命中关键词就把正文塞进提示词，加技能不用发版。
 *
 * 格式：
 *   # 技能名
 *   关键词: 空调, 美居, 制热
 *   ---
 *   正文（给大脑看的操作指引）
 */
object SkillFiles {

    data class Skill(val name: String, val keywords: List<String>, val body: String, val fromUser: Boolean)

    private fun dir(ctx: Context) = File(ctx.filesDir, "skills").apply { runCatching { mkdirs() } }
    private fun assetDir(ctx: Context) = File(ctx.filesDir, "skills")

    /** 第一次用时，把内置技能复制出来，之后用户可以自己改/加。 */
    fun ensureSeeded(ctx: Context) {
        val d = dir(ctx)
        if (d.listFiles { f -> f.isFile && f.name.endsWith(".md") }?.isNotEmpty() == true) return
        runCatching {
            ctx.assets.list("skills")?.forEach { name ->
                ctx.assets.open("skills/" + name).use { input ->
                    File(d, name).outputStream().use { input.copyTo(it) }
                }
            }
            LogBus.log("技能已初始化到 " + d.absolutePath)
        }.onFailure { LogBus.log("技能初始化失败：" + it.message) }
    }

    fun all(ctx: Context): List<Skill> {
        ensureSeeded(ctx)
        return dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".md") }
            ?.sortedBy { it.name }?.mapNotNull { f ->
                parse(f.nameWithoutExtension, runCatching { f.readText() }.getOrDefault(""), true)
            }.orEmpty()
    }

    fun match(ctx: Context, cmd: String): Skill? {
        val skills = all(ctx)
        var best: Skill? = null
        var bestLen = 0
        for (s in skills) {
            for (k in s.keywords) {
                if (k.length >= 2 && cmd.contains(k) && k.length > bestLen) {
                    best = s
                    bestLen = k.length
                }
            }
        }
        return best
    }

    fun names(ctx: Context): List<String> = all(ctx).map { it.name }

    fun save(ctx: Context, name: String, keywords: String, body: String): File {
        val f = File(dir(ctx), name.trim().replace(Regex("[\\/:*?\"<>|]"), "_") + ".md")
        f.writeText("# " + name.trim() + "\n关键词: " + keywords + "\n---\n" + body)
        return f
    }

    private fun parse(name: String, text: String, fromUser: Boolean): Skill? {
        if (text.isBlank()) return null
        var title = name
        var keywords = emptyList<String>()
        val body = StringBuilder()
        var inBody = false
        text.lineSequence().forEach { line ->
            when {
                inBody -> body.append(line).append("\n")
                line.trim() == "---" -> inBody = true
                line.startsWith("# ") -> title = line.removePrefix("# ").trim()
                line.startsWith("关键词") || line.startsWith("关键字") ->
                    keywords = line.substringAfter(':').substringAfter('：')
                        .split(',', '，', '、').map { it.trim() }.filter { it.isNotBlank() }
            }
        }
        if (body.isBlank()) return null
        return Skill(title, keywords, body.toString().trim(), fromUser)
    }
}
