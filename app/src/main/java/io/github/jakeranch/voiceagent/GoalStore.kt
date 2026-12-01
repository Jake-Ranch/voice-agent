package io.github.jakeranch.voiceagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 长期目标：像成熟 agent 的 goal 一样，跨唤醒一直记着"这件事还没做完"。
 * 存 files/goals.json，状态 active / done / paused。
 */
object GoalStore {

    data class Goal(
        val id: String,
        val text: String,
        val status: String,
        val createdAt: Long,
        val updatedAt: Long,
        val notes: List<String>,
    )

    private fun file(ctx: Context) = File(ctx.filesDir, "goals.json")

    fun all(ctx: Context): List<Goal> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val notes = o.optJSONArray("notes")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                }.orEmpty()
                Goal(
                    o.optString("id"), o.optString("text"), o.optString("status", "active"),
                    o.optLong("createdAt"), o.optLong("updatedAt"), notes,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun active(ctx: Context): List<Goal> = all(ctx).filter { it.status == "active" }

    fun add(ctx: Context, text: String): Goal {
        val now = System.currentTimeMillis()
        val g = Goal("g" + now, text.trim(), "active", now, now, emptyList())
        save(ctx, all(ctx) + g)
        LogBus.log("新目标：" + text)
        return g
    }

    fun setStatus(ctx: Context, id: String, status: String) {
        save(ctx, all(ctx).map { if (it.id == id) it.copy(status = status, updatedAt = System.currentTimeMillis()) else it })
    }

    fun addNote(ctx: Context, id: String, note: String) {
        save(ctx, all(ctx).map {
            if (it.id == id) it.copy(notes = it.notes + note, updatedAt = System.currentTimeMillis()) else it
        })
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }

    private fun save(ctx: Context, list: List<Goal>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { g ->
                arr.put(
                    JSONObject().put("id", g.id).put("text", g.text).put("status", g.status)
                        .put("createdAt", g.createdAt).put("updatedAt", g.updatedAt)
                        .put("notes", JSONArray(g.notes)),
                )
            }
            file(ctx).writeText(arr.toString())
        }
    }
}
