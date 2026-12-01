package io.github.jakeranch.voiceagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 截屏笔记 + 时间轴：
 * 每条笔记 = 时间 + 一句话摘要 + 截图里提到的时间节点 + 截图文件。
 * 存 files/notes/notes.json，截图存 files/notes/shots/。
 */
object NotesStore {

    data class Note(val at: Long, val summary: String, val times: List<String>, val shot: String)

    private fun dir(ctx: Context) = File(ctx.filesDir, "notes").apply { runCatching { mkdirs() } }
    private fun shots(ctx: Context) = File(dir(ctx), "shots").apply { runCatching { mkdirs() } }
    private fun file(ctx: Context) = File(dir(ctx), "notes.json")

    fun saveShot(ctx: Context, at: Long, jpeg: ByteArray): String {
        val f = File(shots(ctx), "$at.jpg")
        runCatching { f.writeBytes(jpeg) }
        return "notes/shots/$at.jpg"
    }

    fun all(ctx: Context): List<Note> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val times = o.optJSONArray("times")?.let { t ->
                    (0 until t.length()).map { t.optString(it) }
                }.orEmpty()
                Note(o.optLong("at"), o.optString("summary"), times, o.optString("shot"))
            }
        }.getOrDefault(emptyList())
    }

    fun add(ctx: Context, summary: String, times: List<String>, shot: String): Note {
        val note = Note(System.currentTimeMillis(), summary.ifBlank { "屏幕截图" }, times, shot)
        val list = all(ctx).toMutableList()
        list.add(note)
        runCatching {
            val arr = JSONArray()
            list.forEach { n ->
                arr.put(
                    JSONObject().put("at", n.at).put("summary", n.summary)
                        .put("times", JSONArray(n.times)).put("shot", n.shot),
                )
            }
            file(ctx).writeText(arr.toString())
        }
        return note
    }

    fun clear(ctx: Context) {
        runCatching { file(ctx).delete() }
    }
}
