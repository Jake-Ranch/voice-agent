package io.github.jakeranch.voiceagent

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轨迹落盘：把每一步的「屏幕摘要 + 动作 + 结果 + 耗时」写成 jsonl，
 * 出问题可以按行回放，定位是哪一步走偏的。
 */
object Trajectory {

    private var curRun: String? = null
    private var curFile: File? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, "trajectory").apply { runCatching { mkdirs() } }

    @Synchronized
    fun start(ctx: Context, cmd: String): String {
        close(ctx, "新任务开始，上一轮收尾")
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val id = ts + "-" + (100..999).random()
        val f = File(dir(ctx), id + ".jsonl")
        curRun = id
        curFile = f
        write(f, JSONObject().put("t", System.currentTimeMillis())
            .put("type", "start").put("run", id).put("cmd", cmd))
        LogBus.log("轨迹开始：" + id)
        return id
    }

    @Synchronized
    fun step(
        ctx: Context,
        run: String,
        step: Int,
        pkg: String,
        screen: String,
        action: String,
        args: String,
        result: String?,
        ms: Long,
    ) {
        val f = curFile ?: File(dir(ctx), run + ".jsonl")
        write(f, JSONObject().put("t", System.currentTimeMillis())
            .put("type", "step").put("run", run).put("step", step)
            .put("pkg", pkg).put("screen", screen.take(160))
            .put("action", action).put("args", args.take(300))
            .put("result", result ?: "").put("ms", ms))
    }

    @Synchronized
    fun close(ctx: Context, reason: String) {
        val run = curRun ?: return
        val f = curFile
        if (f != null) {
            write(f, JSONObject().put("t", System.currentTimeMillis())
                .put("type", "end").put("run", run).put("reason", reason))
        }
        curRun = null
        curFile = null
    }

    /** 最近几轮轨迹的摘要（回放用）。 */
    fun recent(ctx: Context, n: Int = 3): List<String> {
        val files = dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
            ?.sortedByDescending { it.name }?.take(n).orEmpty()
        return files.map { f ->
            val steps = f.readLines().count { it.contains("\"type\":\"step\"") }
            val head = f.readLines().firstOrNull()?.let { runCatching { JSONObject(it).optString("cmd") }.getOrNull() }.orEmpty()
            f.nameWithoutExtension + "：" + steps + " 步 · " + head.take(30)
        }
    }

    fun clear(ctx: Context) {
        dir(ctx).listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun write(f: File, obj: JSONObject) {
        runCatching {
            f.parentFile?.mkdirs()
            f.appendText(obj.toString() + "\n")
        }
    }
}
