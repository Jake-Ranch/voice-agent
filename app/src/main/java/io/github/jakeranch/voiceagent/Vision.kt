package io.github.jakeranch.voiceagent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * 视觉模型：屏幕截图 + 问题 → 文字/坐标（OpenAI 兼容 Chat Completions）。
 * 默认走 DeepSeek V4.1 Flash（deepseek-flash，原生多模态，与大脑同一把 key）；
 * 设置里可用 vision_key / vision_model / vision_endpoint / vision_thinking 覆盖，留空走默认。
 */
object Vision {

    const val DEFAULT_URL = "https://api.deepseek.com/chat/completions"
    const val DEFAULT_MODEL = "deepseek-flash"

    @Volatile private var endpoint: String = DEFAULT_URL
    @Volatile private var model: String = DEFAULT_MODEL
    @Volatile private var thinking: Boolean = false

    /** 视觉模型 key：vision_key 留空 → 用大脑的 deepseek_key。 */
    fun keyFor(ctx: android.content.Context): String {
        val p = ctx.getSharedPreferences(MainActivity.PREFS, android.content.Context.MODE_PRIVATE)
        return p.getString("vision_key", "").orEmpty().trim()
            .ifBlank { p.getString("deepseek_key", "").orEmpty().trim() }
    }

    fun modelSummary(): String = model + (if (thinking) "/思考" else "")

    /** 从本机设置刷新视觉模型配置（服务启动 / 保存设置时调用）。 */
    fun applyPrefs(ctx: android.content.Context) {
        val p = ctx.getSharedPreferences(MainActivity.PREFS, android.content.Context.MODE_PRIVATE)
        model = p.getString("vision_model", "").orEmpty().trim().ifBlank { DEFAULT_MODEL }
        endpoint = p.getString("vision_endpoint", "").orEmpty().trim().ifBlank { DEFAULT_URL }
        thinking = p.getBoolean("vision_thinking", false)
        LogBus.log("视觉模型：" + model + " @ " + endpoint + (if (thinking) "（思考模式）" else ""))
    }

    const val COLS = 8
    const val ROWS = 14

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 在截图上画出 A1..H14 的网格，返回 JPEG。 */
    fun drawGrid(bmp: Bitmap): Bitmap {
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val stroke = Paint().apply {
            color = Color.argb(150, 255, 60, 60)
            strokeWidth = 2f
            style = Paint.Style.STROKE
        }
        val text = Paint().apply {
            color = Color.argb(230, 255, 235, 59)
            textSize = out.width / 42f
            isAntiAlias = true
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
        }
        val cw = out.width.toFloat() / COLS
        val ch = out.height.toFloat() / ROWS
        for (c in 0 until COLS) {
            for (r in 0 until ROWS) {
                val l = c * cw
                val t = r * ch
                canvas.drawRect(l, t, l + cw, t + ch, stroke)
                val label = "" + ('A' + c) + (r + 1)
                canvas.drawText(label, l + 4, t + text.textSize + 2, text)
            }
        }
        return out
    }

    fun jpeg(bmp: Bitmap, quality: Int = 60): ByteArray {
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        return bos.toByteArray()
    }

    /** 把模型回答解析成 0~1 的屏幕坐标。 */
    fun parseCell(reply: String): Pair<Float, Float>? {
        val m = Regex("([A-Ha-h])\\s*[-_]?\\s*(\\d{1,2})").find(reply) ?: return null
        val col = (m.groupValues[1].uppercase()[0] - 'A')
        val row = m.groupValues[2].toInt() - 1
        if (col !in 0 until COLS || row !in 0 until ROWS) return null
        var fx = (col + 0.5f) / COLS
        var fy = (row + 0.5f) / ROWS
        val t = reply.lowercase()
        val dx = when {
            t.contains("左上") || t.contains("left top") -> -0.30f
            t.contains("右上") -> 0.30f
            t.contains("左下") -> -0.30f
            t.contains("右下") -> 0.30f
            t.contains("左") -> -0.30f
            t.contains("右") -> 0.30f
            else -> 0f
        }
        val dy = when {
            t.contains("上") -> -0.28f
            t.contains("下") -> 0.28f
            else -> 0f
        }
        fx += dx / COLS
        fy += dy / ROWS
        return fx.coerceIn(0.01f, 0.99f) to fy.coerceIn(0.01f, 0.99f)
    }

    /**
     * 看一次屏幕，让模型给出下一步：点某格 / 已完成。
     * 返回的 JSON 里可能有 cell 或 action。
     */
    fun decide(apiKey: String, hands: HandsService, goal: String, context: String): JSONObject? {
        val bmp = hands.screenshotBitmap() ?: return null
        val grid = drawGrid(bmp)
        val jpeg = jpeg(grid)
        val nl = "\n"
        val prompt = buildString {
            append("你在用手机帮一位双手不能动的主人操作。").append(nl)
            append("总目标：").append(goal).append(nl)
            append("刚才做过：").append(context.ifBlank { "无" }).append(nl)
            append("截图上有 8 列(A~H) × 14 行(1~14) 的网格，每格左上角标着编号。").append(nl)
            append("请给出【下一步只做一个动作】，只输出 JSON：").append(nl)
            append("{\"cell\":\"C5\",\"why\":\"点搜索框\"}  —— 需要点击某个格子").append(nl)
            append("{\"action\":\"done\",\"why\":\"已经进入聊天\"}  —— 这一步已经完成，不用点").append(nl)
            append("注意：不要输出 type，打字由程序负责；也不要解释。")
        }
        val reply = ask(apiKey, jpeg, prompt) ?: return null
        val body = reply.substringAfter('{', "")
        val json = if (body.isEmpty()) "" else "{" + body.substringBeforeLast('}') + "}"
        LogBus.log("视觉： " + reply.replace("\n", " ").take(140))
        return runCatching { JSONObject(json) }.getOrNull()
    }

    /** 让模型找某个目标，返回 0~1 坐标。 */
    fun locate(apiKey: String, hands: HandsService, goal: String, context: String): Pair<Float, Float>? {
        val obj = decide(apiKey, hands, goal, context) ?: return null
        val cell = obj.optString("cell")
        if (cell.isBlank()) return null
        return parseCell(cell + " " + obj.optString("pos"))
    }

    /**
     * 带网格截图，让视觉模型找屏幕上的某段文字/某个控件，返回 0~1 坐标。
     * 用于选规格浮层这种控件树点不到的自绘弹窗。
     */
    fun locateText(apiKey: String, hands: HandsService, text: String, context: String = ""): Pair<Float, Float>? {
        if (apiKey.isBlank() || text.isBlank()) return null
        val bmp = hands.screenshotBitmap(1080) ?: return null
        val grid = drawGrid(bmp)
        val prompt = "这是手机截图，上面画了 8 列(A~H) × 14 行(1~14) 的网格，每格左上角有编号。\n" +
            (if (context.isNotBlank()) "背景：" + context + "\n" else "") +
            "请找到写着「" + text + "」的选项/按钮，给出它所在的格子。\n" +
            "只输出 JSON：{\"cell\":\"C5\",\"why\":\"一句话\"}；确实找不到就输出 {\"cell\":\"\"}"
        val reply = ask(apiKey, jpeg(grid), prompt) ?: return null
        LogBus.log("视觉找「" + text + "」：" + reply.replace("\n", " ").take(120))
        return parseCell(reply)
    }

    /** 发送截图 + 提示词，返回模型原始回答（OpenAI 兼容，默认 DeepSeek V4.1 Flash）。 */
    fun ask(apiKey: String, jpeg: ByteArray, prompt: String): String? {
        if (apiKey.isBlank() || jpeg.isEmpty()) return null
        val b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
        val contentArr = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", prompt))
            put(
                JSONObject().put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64," + b64)),
            )
        }
        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "user").put("content", contentArr))
            })
            put("max_tokens", if (thinking) 1500 else 400)
            put("temperature", 0.1)
            // DeepSeek V4.1 Flash 默认开启思考（慢）；视觉找格/找字要快，默认关掉，可在设置里开
            if (endpoint.contains("deepseek.com")) {
                put("thinking", JSONObject().put("type", if (thinking) "enabled" else "disabled"))
            }
        }
        val req = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer " + apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    LogBus.log("视觉模型 HTTP " + resp.code + " " + (resp.body?.string()?.take(200) ?: ""))
                    return null
                }
                val text = resp.body?.string() ?: return null
                JSONObject(text).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").optString("content")
            }
        } catch (e: Exception) {
            LogBus.log("视觉模型调用失败：" + e.javaClass.simpleName)
            null
        }
    }
}