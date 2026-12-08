package io.github.jakeranch.voiceagent

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * DeepSeek 大脑：输入“主人指令 + 当前屏幕文字树”，输出一个 JSON 动作。
 */
object Brain {

    private const val URL = "https://api.deepseek.com/chat/completions"
    private const val MODEL = "deepseek-chat"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val SYSTEM_PROMPT = """
        你在帮主人操作一台安卓手机，主人双臂不便，全靠语音指挥你，屏幕不会有人去点。你每轮只输出一个 JSON 对象，不要输出任何别的文字。
        动作（action）：
        {"action":"done","text":"简短总结"} 任务完成（要求见下方规则，屏幕上没有目标最终状态就不许用）
        {"action":"answer","text":"回答"} 只回答、不动手机
        {"action":"tap_text","text":"屏幕上的文字"} 点击包含该文字的元素
        {"action":"tap_id","text":"资源id片段"} 按控件 id 点击（屏幕树里 # 后面的名字）
        {"action":"tap_xy","x":0.5,"y":0.5} 按比例坐标点击（0~1）
        {"action":"long_press","x":0.5,"y":0.5} 长按
        {"action":"type","text":"要输入的内容"} 在当前输入框输入（屏幕树里标了 [可输入] 的框）
        {"action":"send","text":"要发送的内容"} 在聊天输入框输入并点“发送”（微信/QQ 等聊天界面用这个，一次搞定）
        {"action":"enter"} 按回车/搜索键
        {"action":"swipe","x1":0.5,"y1":0.8,"x2":0.5,"y2":0.2} 滑动
        {"action":"scroll","dir":"down"} 翻页
        {"action":"back"} 返回 {"action":"home"} 回桌面 {"action":"recents"} 多任务
        {"action":"wait","ms":1500} 等界面加载
        {"action":"open_app","text":"应用名"} 打开应用
        {"action":"look","text":"想确认的问题"} 看不清界面时截图+视觉模型分析（地图、图片列表、游戏界面）
        {"action":"remember","text":"要长期记住的事"} 存进长期记忆（主人的偏好/事实，以后每轮都会带上）
        {"action":"forget","text":"要忘掉的那条记忆原文"} 删掉一条过时/记错的长期记忆
        {"action":"wrong","text":"为什么点错了"} 发现进错页面/点错了：会记进错题本并自动退回上一步
        {"action":"plan","steps":["第一步","第二步"]} 先给 2~5 步的简短计划（只做规划，不执行）
        规则：
        - 语音识别有同音错别字（如“紫金港”听成“紫荆港”），按上下文纠错后再执行；
        - 一轮只做一个动作，做完看下一轮屏幕再决定；
        - 需要跨应用、多步骤的任务，第一步先用 plan 给出 2~5 步计划，之后按计划推进；
        - 屏幕树每行是：文字 (x,y) #资源id [可点] [可输入]，坐标是 0~1 比例；优先用 tap_text / tap_id，都不行才用 tap_xy；
        - 微信发消息：先在微信里搜联系人→进聊天→用 send 动作一步输入并发送；发文件走聊天框的“+”→“文件”；
        - 页面全是图片没有文字、或者点了两次没变化时，用 look 动作让视觉模型判断；
        - 只有在屏幕上真的看到目标最终状态时才用 done；出现选规格/确认弹窗、待填的输入框、还没发出去的消息、停在中间页，都算没完成，要继续操作；
        - 禁止连续三次重复同一个动作；open_app 失败过就不要再试同名应用；
        - 点错了（进错页面、点偏了）就用 {"action":"back"} 退回上一步再换做法，别在错的页面上继续点；
        - 如果明显是上一步把你带偏了（本该在 A 应用却进了 B 页面），用 wrong 说明原因，系统会记下来免得下次重犯；
        - 主人说“记住…”“以后都…”这类偏好时，用 remember 存下来，下次直接照办；
        - 支付、密码、验证码、人脸/指纹：绝对不要代点，用 answer 让主人自己完成；
        - 回答要短，口语化。
    """.trimIndent()

    /** 返回模型输出的 JSON 字符串；失败返回 null。网络抖动自动重试两次。 */
    fun ask(apiKey: String, userPrompt: String): String? {
        var last: String? = null
        repeat(3) { attempt ->
            last = chat(apiKey, SYSTEM_PROMPT, userPrompt)
            if (last != null) return last
            if (attempt < 2) {
                LogBus.log("大脑调用失败，重试第 " + (attempt + 1) + " 次")
                Thread.sleep(500L * (attempt + 1))
            }
        }
        return last
    }

    /**
     * 验收员：拿屏幕证据判断任务是否真的完成，不再沿用"动作大脑"的系统提示词。
     * 只输出 JSON，不执行任何动作。
     */
    fun judge(apiKey: String, prompt: String): String? {
        val sys = "你是严格的验收员，只根据屏幕上的证据判断任务是否真的完成，不轻信别人的声称。" +
            "只输出一个 JSON 对象，不要解释。"
        return chat(apiKey, sys, prompt)
    }

    /** 从一句话里抽取结构化信息（联系人/内容/时间等），返回 JSON 字符串。 */
    fun extract(apiKey: String, schemaPrompt: String, userText: String): String? {
        val sys = "你是信息抽取器。只输出一个 JSON 对象，不要解释。字段缺失就填 null。"
        return chat(apiKey, sys, schemaPrompt + "\n\n主人原话：" + userText)
    }

    private fun chat(apiKey: String, system: String, user: String): String? {
        val body = JSONObject().apply {
            put("model", MODEL)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", system))
                put(JSONObject().put("role", "user").put("content", user))
            })
            put("max_tokens", 700)
            put("stream", false)
        }
        val request = Request.Builder()
            .url(URL)
            .addHeader("Authorization", "Bearer " + apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    LogBus.log("大脑 HTTP " + resp.code)
                    return null
                }
                val text = resp.body?.string() ?: return null
                JSONObject(text).getJSONArray("choices")
                    .getJSONObject(0).getJSONObject("message").optString("content")
            }
        } catch (e: Exception) {
            android.util.Log.e("Brain", "call failed", e)
            null
        }
    }
}
