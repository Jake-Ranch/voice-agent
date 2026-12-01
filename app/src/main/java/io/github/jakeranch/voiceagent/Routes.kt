package io.github.jakeranch.voiceagent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 操作路线缓存：第一次靠视觉模型摸出来的点击顺序，存成"坐标 + 等待时间 + 目标小图"。
 * 下次先用小图在屏幕上比对，对得上就按记录的坐标点，省掉整轮视觉推理（省 token、也更快）；
 * 对不上（UI 改版、页面没加载好）再退回视觉模型。
 */
object Routes {

    private const val PATCH = 24      // 小图 24×24 灰度
    private const val CELL = 96       // 从屏幕取 96×96 再缩

    data class Step(val fx: Float, val fy: Float, val delayMs: Long, val patch: String, val note: String)

    private fun dir(ctx: Context) = File(ctx.filesDir, "routes").apply { mkdirs() }

    fun save(ctx: Context, id: String, steps: List<Step>) {
        val arr = JSONArray()
        steps.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("fx", s.fx.toDouble())
                    put("fy", s.fy.toDouble())
                    put("delay", s.delayMs)
                    put("patch", s.patch)
                    put("note", s.note)
                },
            )
        }
        val obj = JSONObject().apply {
            put("id", id)
            put("at", System.currentTimeMillis())
            put("steps", arr)
        }
        File(dir(ctx), id + ".json").writeText(obj.toString())
        LogBus.log("路线已存：" + id + "（" + steps.size + " 步）")
    }

    fun load(ctx: Context, id: String): List<Step>? {
        val f = File(dir(ctx), id + ".json")
        if (!f.exists()) return null
        return runCatching {
            val arr = JSONObject(f.readText()).getJSONArray("steps")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Step(
                    o.getDouble("fx").toFloat(),
                    o.getDouble("fy").toFloat(),
                    o.getLong("delay"),
                    o.getString("patch"),
                    o.optString("note"),
                )
            }
        }.getOrNull()
    }

    /** 截取以 (fx,fy) 为中心的小图，返回 base64 灰度块。 */
    fun patch(bmp: Bitmap, fx: Float, fy: Float): String {
        val cx = (fx * bmp.width).toInt().coerceIn(CELL / 2, bmp.width - CELL / 2)
        val cy = (fy * bmp.height).toInt().coerceIn(CELL / 2, bmp.height - CELL / 2)
        val small = Bitmap.createBitmap(PATCH, PATCH, Bitmap.Config.ARGB_8888)
        Canvas(small).drawBitmap(
            bmp,
            Rect(cx - CELL / 2, cy - CELL / 2, cx + CELL / 2, cy + CELL / 2),
            Rect(0, 0, PATCH, PATCH),
            Paint().apply { isFilterBitmap = true },
        )
        return Base64.encodeToString(gray(small), Base64.NO_WRAP)
    }

    private fun gray(bmp: Bitmap): ByteArray {
        val out = ByteArray(bmp.width * bmp.height)
        var k = 0
        for (y in 0 until bmp.height) for (x in 0 until bmp.width) {
            val c = bmp.getPixel(x, y)
            out[k++] = (((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000).toByte()
        }
        return out
    }

    /** 在记录位置附近 ±10% 搜索，返回 (平均灰度差, 最佳 fx, 最佳 fy)；差值越小越像。 */
    fun match(bmp: Bitmap, patchB64: String, fx: Float, fy: Float): Triple<Float, Float, Float>? {
        val want = runCatching { Base64.decode(patchB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        if (want.size != PATCH * PATCH) return null
        var bestScore = Float.MAX_VALUE
        var bestX = fx
        var bestY = fy
        // 只在很小范围里找（±3%）：大范围容易"找到"别处的相似区域，反而点错
        for (dx in -2..2) for (dy in -2..2) {
            val px = (fx + 0.03f * dx / 2f).coerceIn(0.03f, 0.97f)
            val py = (fy + 0.03f * dy / 2f).coerceIn(0.03f, 0.97f)
            val cx = (px * bmp.width).toInt().coerceIn(CELL / 2, bmp.width - CELL / 2)
            val cy = (py * bmp.height).toInt().coerceIn(CELL / 2, bmp.height - CELL / 2)
            val small = Bitmap.createBitmap(PATCH, PATCH, Bitmap.Config.ARGB_8888)
            Canvas(small).drawBitmap(
                bmp,
                Rect(cx - CELL / 2, cy - CELL / 2, cx + CELL / 2, cy + CELL / 2),
                Rect(0, 0, PATCH, PATCH),
                Paint().apply { isFilterBitmap = true },
            )
            val g = gray(small)
            var sum = 0
            for (i in g.indices) sum += kotlin.math.abs((g[i].toInt() and 0xFF) - (want[i].toInt() and 0xFF))
            val avg = sum.toFloat() / g.size
            if (avg < bestScore) {
                bestScore = avg
                bestX = px
                bestY = py
            }
        }
        return Triple(bestScore, bestX, bestY)
    }
}