package io.github.jakeranch.voiceagent

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 把日志实时"邮寄"到电脑上的调试服务器（同一局域网）。
 *
 * 电脑端跑一个 http.server，手机这边每 1.5 秒把攒下的日志拼成
 * GET /l?d=<urlencoded> 发过去，服务器访问日志里就能看到原文。
 * 这样不用 adb、不用数据线，也能远程看手机上到底发生了什么。
 */
object LogShip {

    /** 默认投递地址，可在设置里用 prefs 键 logship_url 覆盖。 */
    const val DEFAULT_URL = "http://10.162.131.2:8000/l"

    @Volatile
    var url: String = DEFAULT_URL

    @Volatile
    var enabled: Boolean = true

    private const val MAX_QUEUE = 400

    private val queue = ConcurrentLinkedQueue<String>()

    @Volatile
    private var started = false

    fun add(line: String) {
        if (!enabled || url.isBlank()) return
        if (queue.size > MAX_QUEUE) return
        queue.add(line)
        start()
    }

    private fun start() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        Thread({
            while (true) {
                try {
                    Thread.sleep(1_500)
                    val batch = ArrayList<String>()
                    while (batch.size < 10 && queue.isNotEmpty()) {
                        queue.poll()?.let { batch.add(it) }
                    }
                    if (batch.isEmpty()) continue
                    send(batch.joinToString(" ┃ "))
                } catch (t: Throwable) {
                    // 网络抖动就丢掉这一批，绝不影响主流程
                }
            }
        }, "log-ship").apply { isDaemon = true }.start()
    }

    private fun send(text: String) {
        val encoded = URLEncoder.encode(text.take(1_500), "UTF-8")
        val conn = (URL(url + "?d=" + encoded).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 3_000
            requestMethod = "GET"
        }
        try {
            conn.connect()
            runCatching { conn.inputStream.close() }
            runCatching { conn.errorStream?.close() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
