package io.github.jakeranch.voiceagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 常驻语音管家“小悉”：
 * 唤醒词 → 本地识别 → 技能/DeepSeek 决策 → 无障碍执行 → 朗读结果。
 * 全程不需要点屏幕。
 */
class AgentService : Service() {

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                LogBus.log("循环异常：${e.javaClass.simpleName}: ${e.message}")
                StateBus.set(StateBus.State.IDLE)
            },
    )
    /** 中断标志：技能和主循环共用同一个来源。 */
    private var abortFlag: Boolean
        get() = abortRequested
        set(v) { abortRequested = v }

    private lateinit var speaker: Speaker
    private var loopJob: Job? = null
    private var mediaSession: MediaSession? = null
    private var ball: FloatingBall? = null

    /** 悬浮球是否已经真的挂上去了（没权限时要能重试）。 */

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this@AgentService
        Vision.applyPrefs(applicationContext)
        if (intent?.action == ACTION_STOP) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        val typed = intent?.getStringExtra("text")
        if (!typed.isNullOrBlank()) submitText(typed)
        // 调试/自测用：adb ... --es trigger 1 => 等价于按了一下耳机键
        if (intent?.hasExtra("trigger") == true) onTrigger("调试触发")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, build())
            }
        } catch (e: Exception) {
            lastStartError = e.message ?: e.javaClass.simpleName
            isRunning = false
            runCatching { startForeground(NOTIFICATION_ID, build()) }
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        startLoop()
        ensureAccessories()
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this@AgentService) instance = null
        isRunning = false
        runCatching { TeachOverlay.hide() }
        TeachRecorder.cancel()
        runCatching { mediaSession?.release() }
        mediaSession = null
        runCatching { ball?.hide() }
        ball = null
        scope.cancel()
        runCatching { speaker.shutdown() }
        super.onDestroy()
    }

    private fun startLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch { loop() }
    }

    private suspend fun loop() {
        LocalAsr.ensureInit(this)
        speaker = withContext(Dispatchers.Main) { Speaker(this@AgentService) }
        // 远程日志：投递到电脑上的调试服务器
        LogShip.url = prefs().getString("logship_url", LogShip.DEFAULT_URL).orEmpty()
        LogShip.enabled = true
        LogBus.log("小悉已启动 · " + android.os.Build.MODEL + " / Android " + android.os.Build.VERSION.RELEASE)
        LogBus.log("本机IP " + localIp() + " → 日志投递 " + LogShip.url)
        while (true) {
          try {
            updateNotification()
            // 示教录完：由主循环开麦问名字（避免和唤醒词监听抢麦克风）
            if (teachNamePrompt) {
                teachNamePrompt = false
                StateBus.set(StateBus.State.LISTENING)
                StateBus.partialText = ""
                LogBus.log("示教：请主人说动作名字")
                if (::speaker.isInitialized && speaker.isReady) speaker.speak("录好了。这个动作叫什么名字？")
                if (::speaker.isInitialized && speaker.isReady) speaker.awaitIdle(10_000)
                startListeningIndicator()
                val nameWav = recordUtterance(maxIdleSeconds = 12, partial = true, silenceOverride = 2_500L)
                stopListeningIndicator()
                val name = nameWav?.let { LocalAsr.transcribe(it) }?.trim().orEmpty()
                StateBus.partialText = ""
                // 语音没听清时，也支持用打字命名（嘈杂环境/调试）
                val typedName = textQueue.poll()?.trim().orEmpty()
                val finalName = typedName.ifBlank { name }
                if (finalName.isBlank()) {
                    speak("没听清名字，先留着叫「未命名动作」，以后在示教列表里能看到")
                } else if (pendingTeachSeq > 0L) {
                    TeachStore.rename(this, pendingTeachSeq, finalName)
                    ChatBus.agent("🎓 记住了新动作：" + finalName)
                    speak("记住了：以后你说「" + finalName + "」，我就照做")
                }
                pendingTeachSeq = 0L
                continue
            }
            if (triggerPending) {
                triggerPending = false
                wakeScreen()
                skipWakeOnce = true
                LogBus.log("触发唤醒：跳过唤醒词，直接听指令")
                continue
            }
            if (abortFlag) {
                abortFlag = false
                StateBus.partialText = ""
                StateBus.set(StateBus.State.IDLE)
                LogBus.log("已手动终止，回到待机")
                continue
            }
            if (skipWakeOnce) {
                skipWakeOnce = false
                beep()
                StateBus.set(StateBus.State.LISTENING)
                StateBus.partialText = ""
                LogBus.log("被打断后直接听下一句…")
                startListeningIndicator()
                val wav2 = recordUtterance(maxIdleSeconds = 20, partial = true, silenceOverride = 3_000L)
                stopListeningIndicator()
                val cmd2 = wav2?.let { LocalAsr.transcribe(it) }
                StateBus.partialText = ""
                if (!cmd2.isNullOrBlank()) {
                    StateBus.lastHeard = cmd2.trim()
                    LogBus.log("新指令：" + cmd2)
                    val job2 = scope.launch { runCatching { handleCommand(cmd2) } }
                    execJob = job2
                    try { job2.join() } finally { execJob = null }
                    abortFlag = false
                }
                continue
            }
            val typed = textQueue.poll()
            if (typed != null) {
                startBargeIn()
                val job = scope.launch { runCatching { handleCommand(typed) } }
                execJob = job
                try { job.join() } finally { execJob = null; stopBargeIn() }
                abortFlag = false
                continue
            }
            if (!LocalAsr.isReady) {
                if (LocalAsr.state == "failed") {
                    StateBus.set(StateBus.State.FAULT)
                    LogBus.log("模型加载失败：" + (LocalAsr.lastError ?: "未知"))
                }
                delay(2_000)
                continue
            }
            if (!hasMicPermission()) {
                StateBus.set(StateBus.State.FAULT)
                LogBus.log("没有麦克风权限，服务空转中")
                delay(5_000)
                continue
            }
            // 自己还在说话就别开麦，否则会把自己的声音当成指令
            var waitSpeak = 0
            while (speaker.isReady && speaker.speaking && waitSpeak < 100) { delay(200); waitSpeak++ }
            LogBus.log("待机：等待唤醒词")
            StateBus.set(StateBus.State.IDLE)
            val wav = recordUtterance(maxIdleSeconds = 10, silenceOverride = 1_200L)
            val heard = wav?.let { LocalAsr.transcribe(it) }
            if (heard.isNullOrBlank()) continue
            LogBus.log("听到：${heard}")
            if (!isWakeWord(heard)) continue
            LogBus.log("唤醒成功")
            wakeScreen()
            beep()
            // 长期目标：只在屏幕上提示，绝不抢在收音前说话（否则会盖掉主人的指令）
            val goals = GoalStore.active(this)
            if (goals.isNotEmpty() && System.currentTimeMillis() - lastGoalReminderAt > 30 * 60 * 1000L) {
                lastGoalReminderAt = System.currentTimeMillis()
                val g = goals.first()
                ChatBus.agent("🎯 目标提醒：" + g.text)
            }
            StateBus.set(StateBus.State.LISTENING)
            // 不先念"在的"：TTS 会和麦克风抢声音，用户也常在这句里就把话说完了。
            // 先开录，等拿到指令再出声。
            delay(120)
            StateBus.partialText = ""
            LogBus.log("开始听指令…")
            startListeningIndicator()
            val cmdWav = recordUtterance(maxIdleSeconds = 30, partial = true, silenceOverride = 3_000L)
            stopListeningIndicator()
            LogBus.log("录音结束 " + (cmdWav?.size ?: 0) / 1024 + "KB")
            var cmd = cmdWav?.let { LocalAsr.transcribe(it) }
            StateBus.partialText = ""
            if (cmd.isNullOrBlank()) {
                // 嘈杂环境里短句很容易丢：同一轮再听一次，不让主人重新喊唤醒词
                LogBus.log("这一轮没听清，再听一次…")
                startListeningIndicator()
                val again = recordUtterance(maxIdleSeconds = 10, partial = true, silenceOverride = 2_500L)
                stopListeningIndicator()
                cmd = again?.let { LocalAsr.transcribe(it) }
                StateBus.partialText = ""
                LogBus.log("重听结果：" + (cmd ?: ""))
            }
            if (cmd.isNullOrBlank()) {
                LogBus.log("这一轮没听到人说话")
                ChatBus.agent("（没听清，再说一次「小悉小悉」）")
                speaker.speak("没听清")
                StateBus.set(StateBus.State.IDLE)
                continue
            }
            cmd = cmd.trim()
            // 先把唤醒词剥掉：像"小悉，体检"这种一口气说的，剩下才是指令。
            // （以前直接判 isWakeWord，会把"小悉体检"整句当成只喊了唤醒词丢掉）
            val stripped = cmd.replace(
                Regex(
                    "^(小悉小悉|小西小西|小溪小溪|小希小希|小夕小夕|小心小心|小息小息|" +
                        "小悉|小西|小溪|小希|小夕|小熙|小息|小心)[，,。.!！\\s]*",
                ),
                "",
            ).trim()
            if (stripped.isBlank()) {
                LogBus.log("只听到唤醒词：" + cmd)
                StateBus.set(StateBus.State.IDLE)
                continue
            }
            if (stripped != cmd) LogBus.log("去掉唤醒词：" + cmd + " -> " + stripped)
            cmd = stripped
            LogBus.log("指令：" + cmd)
            startBargeIn()
            val job = scope.launch {
                try {
                    handleCommand(cmd)
                } catch (t: kotlinx.coroutines.CancellationException) {
                    LogBus.log("任务被取消（打断）")
                } catch (t: Throwable) {
                    LogBus.log("执行异常：" + t.javaClass.simpleName + " " + (t.message ?: ""))
                }
            }
            execJob = job
            try { job.join() } finally { execJob = null; stopBargeIn() }
            abortFlag = false
            StateBus.set(StateBus.State.IDLE)
            speaker.awaitIdle(25_000)
            delay(800)
          } catch (t: Throwable) {
            // 任何一轮出错都不能让整个助手停摆
            LogBus.log("循环异常：" + t.javaClass.simpleName + " " + (t.message ?: ""))
            StateBus.set(StateBus.State.IDLE)
            delay(2_000)
          }
        }
    }

    // ───────────────────── 指令入口 ─────────────────────

    /** 最近一次"只填字、没发出去"的指令；主人后面单说「发送」时用它。 */
    @Volatile
    private var pendingCommand: String? = null

    private suspend fun handleCommand(raw: String) {
        val bare = raw.trim().trimEnd('。', '！', '!', ' ', '，', ',')
        // 正在等主人回答追问（提问后自动开麦那 12 秒）：这时收到的文字/语音直接当答案，
        // 不要再并发执行一遍完整指令（否则会丢上下文、两路打架）
        pendingAnswer?.let { w ->
            if (!w.isCompleted) {
                w.complete(bare)
                return
            }
            // 已完成却还挂着：属于异常残留，清掉后继续按正常指令处理
            if (pendingAnswer === w) pendingAnswer = null
        }
        // 示教命名：刚录完，这一句就是动作名字（不再当普通指令解析）
        if (pendingTeachSeq > 0L) {
            val id = pendingTeachSeq
            pendingTeachSeq = 0L
            val nm = bare.trim()
            if (nm.isBlank() || nm in listOf("取消", "算了", "不用", "不记了")) {
                TeachStore.remove(this, id)
                speak("好，这次不记了")
            } else {
                TeachStore.rename(this, id, nm)
                ChatBus.agent("🎓 记住了新动作：" + nm)
                speak("记住了：以后你说「" + nm + "」，我就照做")
            }
            return
        }
        // 单说「发送」：把上一次没发的那句补上发送
        if (bare == "发送" || bare == "发出去" || bare == "发出去吧" || bare == "发吧" || bare == "确认发送") {
            val p = pendingCommand
            if (p != null) {
                pendingCommand = null
                ChatBus.user("发送")
                LogBus.log("补发送：" + p)
                handleCommand(p + "，发送")
            } else {
                speak("现在没有等着发送的内容")
            }
            return
        }
        val (cmd, wantSend) = normalize(raw)
        StateBus.lastHeard = raw.trim()
        StateBus.pendingSend = false
        if (cmd.isBlank()) return
        ChatBus.user(raw)
        // 示教：开始 / 取消 / 语音停止
        if (isTeachIntent(cmd)) {
            startTeachWaiting()
            return
        }
        if (teachState == 1 && (cmd.contains("取消") || cmd.contains("算了") || cmd.contains("不用教"))) {
            TeachOverlay.hide()
            teachState = 0
            speak("好，不学这次了")
            return
        }
        if (teachState == 2 && (cmd.contains("停止") || cmd.contains("结束") || cmd == "停")) {
            onTeachHandle()
            return
        }
        // 精确点击（调试/自动化用）：坐标 500 900
        Regex("^坐标[:：]?\\s*(\\d+)\\s*[,， ]\\s*(\\d+)$").find(cmd.trim())?.let { m ->
            val x = m.groupValues[1].toFloat()
            val y = m.groupValues[2].toFloat()
            val ok = HandsService.instance?.tapAt(x, y) ?: false
            LogBus.log("坐标点击：" + x + "," + y + " -> " + ok)
            speak(if (ok) "点了" else "点不了")
            return
        }
        // 调试：滑动（滑动 0.5,0.68,0.5,0.32 用比例；滑动 540,1600,540,800 用像素）
        Regex("^(?:滑动|滑)\\s*([0-9.]+)[,，\\s]+([0-9.]+)[,，\\s]+([0-9.]+)[,，\\s]+([0-9.]+)$").find(cmd.trim())?.let { m ->
            val h = HandsService.instance
            val nums = m.groupValues.drop(1).map { it.toFloatOrNull() ?: 0f }
            if (h != null) {
                if (nums.all { it <= 1f }) h.swipe(nums[0], nums[1], nums[2], nums[3])
                else {
                    val (w, hh2) = h.screenSize()
                    h.swipe(nums[0] / w, nums[1] / hh2, nums[2] / w, nums[3] / hh2)
                }
            }
            LogBus.log("调试滑动：" + nums)
            speak("滑了")
            return
        }
        // 调试：找字（日志里打出文字/描述节点的位置，配合 读屏/坐标 排查）
        Regex("^找字\\s*(.+)$").find(cmd.trim())?.let { m ->
            val t = m.groupValues[1].trim()
            val h = HandsService.instance
            val r1 = h?.boundsOfText(t)
            val r2 = h?.boundsOfDescContains(t)
            LogBus.log("找字「" + t + "」文本=" + (r1?.toShortString() ?: "无") + " 描述=" + (r2?.toShortString() ?: "无"))
            speak("找了")
            return
        }
        // 万能退路：返回 / 回桌面（卡在任何界面都能用）
        val hh = HandsService.instance
        if (cmd.trim() in listOf("返回", "后退", "退回去", "返回上一页", "退出来")) {
            val ok = hh?.back() ?: false
            LogBus.log("指令：返回 -> " + ok)
            speak(if (ok) "退回来了" else "退不了")
            return
        }
        if (cmd.trim() in listOf("回桌面", "回主界面", "回主页", "回主屏")) {
            val ok = hh?.home() ?: false
            LogBus.log("指令：回桌面 -> " + ok)
            speak(if (ok) "回桌面了" else "回不去")
            return
        }
        // 调试：直接往当前输入框打字（配合 坐标 命令做自动化）
        cmd.trim().removePrefix("打字").trim().takeIf { cmd.trim().startsWith("打字") }?.let { t ->
            val h = HandsService.instance
            val ok = h?.typeText(t) ?: false
            val ok2 = ok || (h?.typeWithoutNode(t) ?: false)
            LogBus.log("调试打字：$t -> 标准=$ok 兜底=$ok2")
            speak(if (ok2) "打好了" else "打不进去")
            return
        }
        // 急停 / 取消：必须先于所有 pending 分支，否则「停」「取消」会被当规格拼进搜索词
        if (bare in listOf("取消", "取消吧", "取消任务", "算了", "不买了", "不要了", "别买了", "不了", "不用了")) {
            clearPendingContext()
            abortFlag = true
            speak("好，取消了")
            StateBus.set(StateBus.State.IDLE)
            return
        }
        if (bare in listOf("停", "停止", "停下", "停下来", "别动", "暂停", "别操作了") ||
            bare.contains("别操作了") || bare.contains("停下")
        ) {
            clearPendingContext()
            abortFlag = true
            lastReply = "好，停下来了"
            speak("好，停下来了")
            return
        }
        // 没有挂着的购物追问、这句又不像购物：清掉可能泄漏的强制搜索词（免得下一次购物被旧合并词劫持）
        if (shopForcedQuery != null && !Shopping.looksLikeShopping(cmd) && pendingShopClarify == null) {
            shopForcedQuery = null
        }
        // 上一轮在问怎么去（开车/公交）
        pendingRouteDest?.let { dest ->
            val expired = System.currentTimeMillis() - pendingRouteAt > 120_000
            val mode = if (expired) null else Skills.detectTravelMode(cmd)
            val answerLike = isClarifyAnswer(bare) || bare.length <= 20
            if (!expired && mode != null && answerLike) {
                val lat = pendingRouteLat
                val lon = pendingRouteLon
                pendingRouteDest = null
                pendingRouteLat = null
                pendingRouteLon = null
                pendingRouteAt = 0L
                routeAnswer(dest, lat, lon, mode)
                return
            }
            // 不是回答（或已过期）：清掉路线上下文，继续当普通指令处理，避免旧目的地长期串用
            pendingRouteDest = null
            pendingRouteLat = null
            pendingRouteLon = null
            pendingRouteAt = 0L
        }
        // 上一轮在问规格：只有像回答的短句才当答案；不像回答就清态按新指令处理
        pendingShopClarify?.let { s ->
            val parts = s.split("|")
            pendingShopClarify = null
            if (parts.size == 2 && isClarifyAnswer(bare)) {
                val app = parts[0]
                val q = parts[1]
                if (q.contains("手机壳") || q.contains("钢化膜")) {
                    val model = extractPhoneModel(cmd)
                    if (model.isNotBlank()) {
                        MemoryStore.remember(this, "[偏好] 手机型号 = " + model)
                        LogBus.log("记住手机型号：" + model)
                    }
                }
                // 上一轮已经确认过的词必须保留：直接拼接，不再交给模型重抽（不然「十字」这种会被丢掉）
                val merged = mergeQueryParts(q, cmd)
                shopForcedQuery = merged
                lastShopApp = app
                lastShopQuery = merged
                lastShopAt = System.currentTimeMillis()
                LogBus.log("购物：追问合并 -> " + merged)
                handleCommand("在" + app + "买" + merged)
                return
            }
            LogBus.log("购物：追问未答（" + bare + "），按新指令处理")
        }
        // 上一轮在问"有没有实物"：只有明确说有/没有才当答案，其余清态按新指令处理
        pendingShopAsk?.let { s ->
            val parts = s.split("|")
            pendingShopAsk = null
            if (parts.size == 3 && isClarifyAnswer(bare)) {
                val app = parts[0]
                val q = parts[1]
                val spec = parts[2]
                val no = Regex("没有|不在|没在|没实物|手里没|没用|没有啊|没").containsMatchIn(cmd)
                val has = Regex("有实物|在手边|手边有|有啊|有的|在的|有").containsMatchIn(cmd)
                if (no) {
                    val clean = (q + " " + spec).replace("同款", "").replace("拍照搜", "").trim()
                    handleCommand("在" + app + "买" + clean)
                    return
                }
                if (has) {
                    handleCommand("在" + app + "拍照搜同款" + q)
                    return
                }
            }
            LogBus.log("购物：实物追问未答（" + bare + "），按新指令处理")
        }
        // 上一轮买完/正在买时补一句规格（如「十字的」）：并进上一轮搜索词重新搜，别当新指令让模型乱点
        val la = lastShopApp
        val lq = lastShopQuery
        if (la != null && lq != null && System.currentTimeMillis() - lastShopAt < 240_000 &&
            looksLikeShopAddOn(bare)
        ) {
            // 刚加的这件如果已经满足补充要求，就别重复加购（例如已经买了十字的，又补一句「十字的」）
            val addedSummary = lastAddedSummary
            if (addedSummary.isNotBlank() && System.currentTimeMillis() - lastAddedAt < 300_000) {
                val addonKey = cleanSpecToken(bare)
                val v = SpecMatch.titleVerdict(addedSummary + " " + lq, listOf(bare))
                val literalHit = addonKey.isNotBlank() && addedSummary.contains(addonKey, ignoreCase = true)
                if (v.state != SpecMatch.TitleMatchState.MISMATCH &&
                    (v.state == SpecMatch.TitleMatchState.MATCH || literalHit)
                ) {
                    lastShopAt = System.currentTimeMillis()
                    LogBus.log("购物：补充「" + bare + "」已被刚加的货满足（" + addedSummary.take(40) + "），不重复购买")
                    speak("刚才加进购物车的那件已经是「" + addonKey + "」的了，不用再买一遍。购物车里核对到的是：" + addedSummary.take(50))
                    return
                }
            }
            val merged = mergeQueryParts(lq, bare)
            lastShopQuery = merged
            lastShopAt = System.currentTimeMillis()
            shopForcedQuery = merged
            LogBus.log("购物：补充规格 -> " + merged)
            handleCommand("在" + la + "买" + merged)
            return
        }
        // 上一轮给过秘书建议，这一轮看主人同不同意：只接受很短的明确回答（「要」「不用」「好的」「一起买」…）；
        // 长句/别的指令一律清掉建议状态再按新指令处理（之前把「我这里去紫金港正门要多久」当成同意）
        val adviceFresh = System.currentTimeMillis() - pendingAdviceAt < 180_000
        pendingAdviceKey?.let { key ->
            val shortAnswer = bare.length <= 8
            val neg = Regex("不用|不要|不需要|不想要|没必要|算了|不加|别|不了|不必|不配").containsMatchIn(bare)
            val pos = Regex("^(要|好|好的|可以|行|嗯|对|是|加|买|配|一起|带上|带|来一)").containsMatchIn(bare)
            if (adviceFresh && shortAnswer && (neg || pos)) {
                if (pos && !neg) {
                    MemoryStore.remember(this, "[建议] " + key + " = 接受")
                    val extra = pendingAdviceExtra
                    val app = pendingAdviceApp
                    val q = pendingAdviceQuery
                    pendingAdviceKey = null
                    speak("好，我一起找")
                    if (extra.isNotBlank()) {
                        val baseQ = mergeQueryParts(lastShopQuery ?: q, extra)
                        shopForcedQuery = baseQ
                        handleCommand("帮我在" + app + "买" + baseQ)
                    }
                    return
                }
                if (neg) {
                    MemoryStore.remember(this, "[建议] " + key + " = 拒绝")
                    pendingAdviceKey = null
                    speak("好，不要就不加")
                    return
                }
            }
            // 没回答建议：清掉，按新指令处理
            pendingAdviceKey = null
        }
        // 上一轮在问"要不要改习惯"
        pendingHabitChange?.let { (kind, old, new) ->
            val yes = cmd.contains("是") || cmd.contains("对") || cmd.contains("改") ||
                cmd.contains("好") || cmd.contains("可以")
            val no = cmd.contains("不用") || cmd.contains("不改") || cmd.contains("保持") || cmd.contains("不要")
            if (yes && !no) {
                saveHabit(kind, new)
                pendingHabitChange = null
                speak("好，改成用「" + new + "」" + kind)
                return
            }
            if (no) {
                pendingHabitChange = null
                speak("好，还是用「" + old + "」")
                return
            }
            // 没回答习惯变更：清掉，别让旧问题挂到下一次
            pendingHabitChange = null
        }
        // 上一轮在问"习惯用哪个应用"
        pendingHabitKind?.let { kind ->
            val appName = listOf("美居", "美的", "米家", "小米", "高德", "微信", "滴滴")
                .firstOrNull { cmd.contains(it) }
            val yes = cmd.contains("是") || cmd.contains("对") || cmd.contains("嗯") ||
                cmd.contains("可以") || cmd.contains("行") || cmd.contains("用")
            val no = cmd.contains("不") || cmd.contains("没")
            val resume = pendingHabitCmd
            if (appName != null) {
                saveHabit(kind, appName)
                pendingHabitKind = null
                pendingHabitCmd = null
                speak("好，记住了：以后" + kind + "都用" + appName)
                if (!resume.isNullOrBlank()) handleCommand(resume)
                return
            }
            if (yes && !no) {
                val app = pendingHabitApp ?: "美的美居"
                saveHabit(kind, app)
                pendingHabitKind = null
                pendingHabitCmd = null
                speak("好，记住了：以后" + kind + "都用" + app)
                if (!resume.isNullOrBlank()) handleCommand(resume)
                return
            }
            if (no) {
                pendingHabitKind = null
                pendingHabitCmd = null
                speak("那你平时用哪个应用开空调？说个名字，我记下来")
                return
            }
            // 没回答：清掉，免得残留到下一句
            pendingHabitKind = null
            pendingHabitCmd = null
        }
        // 上一轮问过"上午还是下午"，这一轮先看是不是在回答
        pendingAmbiguous?.let { (orig, h) ->
            val am = cmd.contains("上午") || cmd.contains("早上") || cmd.contains("早晨")
            val pm = cmd.contains("下午") || cmd.contains("晚上") || cmd.contains("傍晚") || cmd.contains("夜里")
            if (am || pm) {
                pendingAmbiguous = null
                val hh = if (pm && h < 12) h + 12 else h
                val fixed = orig.replace(h.toString() + "点", hh.toString() + "点") +
                    (if (pm) "，下午" else "，上午")
                LogBus.log("时间澄清：" + h + "点 -> " + (if (pm) "下午" else "上午"))
                handleCommand(fixed)
                return
            }
            // 没说是上午还是下午：清掉，按新指令处理
            pendingAmbiguous = null
        }
        // 带钟点的操作（开空调/预约/定时）没说上午下午，就先问清楚
        val ambiguous = ambiguousHour(cmd)
        if (ambiguous != null) {
            pendingAmbiguous = cmd to ambiguous
            speak("是上午" + ambiguous + "点还是下午" + ambiguous + "点？")
            return
        }
        // 上一轮问过"要不要记住"，这一轮先看是不是在回答
        val memPending = pendingMemoryText
        if (memPending != null) {
            val yes = cmd.contains("是") || cmd.contains("对") || cmd.contains("好") ||
                cmd.contains("嗯") || cmd.contains("记") || cmd.contains("确认") ||
                cmd.contains("可以") || cmd == "行"
            val no = cmd.contains("不用") || cmd.contains("不记") || cmd.contains("不要") ||
                cmd.contains("算了") || cmd == "否"
            if (yes && !no) {
                MemoryStore.remember(this, memPending)
                pendingMemoryText = null
                StateBus.pendingMemory = ""
                speak("好，我记住了")
                return
            }
            if (no) {
                pendingMemoryText = null
                StateBus.pendingMemory = ""
                speak("那就不记了")
                return
            }
            // 说的是别的事：如果只是噪声碎片（很短），先留着这次确认；
            // 只有真的说了别的事情才放下，避免一句话被打断就丢失确认。
            if (cmd.length >= 4) {
                pendingMemoryText = null
                StateBus.pendingMemory = ""
            }
        }
        // 语音急停：主人不能碰屏幕，必须能喊停
        if (cmd == "停" || cmd == "停止" || cmd == "停下" || cmd == "别动" ||
            cmd == "暂停" || cmd.contains("别操作了") || cmd.contains("停下")
        ) {
            abortFlag = true
            lastReply = "好，停下来了"
            speak("好，停下来了")
            return
        }
        // 没听清时让主人可以喊"再说一次"
        if (cmd.contains("再说一次") || cmd.contains("重复一遍") || cmd.contains("再说一遍")) {
            if (lastReply.isNotBlank()) {
                speaker.speak(lastReply)
                if (!speaker.isReady) toast(lastReply)
            } else {
                speak("刚才没有说什么")
            }
            return
        }
        // 调试：说"锁屏"把屏幕关掉，用来测息屏状态下的唤醒
        if (cmd == "锁屏" || cmd == "关闭屏幕") {
            val h = HandsService.await(3_000)
            val ok = h?.lockScreen() == true
            LogBus.log("锁屏指令：$ok")
            speak(if (ok) "已锁屏" else "锁屏失败")
            return
        }
        // 调试：说"试音3"试第 3 号音色
        Regex("^试音\\s*(\\d{1,3})$").find(cmd)?.let {
            val id = it.groupValues[1].toIntOrNull() ?: 0
            speaker.testVoice(id)
            speak("正在试第 " + id + " 号音色")
            return
        }
        if (cmd.contains("体检") || cmd.contains("全检") || cmd.contains("全面检查")) {
            val t = fullCheck()
            LogBus.log("体检：" + t)
            speak(t)
            return
        }
        if (cmd.contains("自检") || cmd.contains("检查状态") || cmd == "测试") {
            speak(selfCheck()); return
        }
        // 调试/精确控制：说“点0.5,0.48”或“长按0.5,0.48”
        val tapMatch = Regex("^(点|点击|长按)\\s*([0-9.]+)[,，\\s]+([0-9.]+)$").find(cmd)
        if (tapMatch != null) {
            val hands = HandsService.await(6_000)
            val fx = tapMatch.groupValues[2].toFloatOrNull() ?: 0.5f
            val fy = tapMatch.groupValues[3].toFloatOrNull() ?: 0.5f
            val ok = if (tapMatch.groupValues[1] == "长按") hands?.longPressFraction(fx, fy) == true
                     else hands?.tapByFraction(fx, fy) == true
            speak(if (ok) "点了 " + fx + "," + fy else "点击失败")
            return
        }
        if (cmd.startsWith("粘贴测试")) {
            val rest = cmd.removePrefix("粘贴测试").trim()
            val parts = rest.split(" ", limit = 2)
            val c = parts.getOrNull(0)?.split(",")
            val fx = c?.getOrNull(0)?.toFloatOrNull() ?: 0.38f
            val fy = c?.getOrNull(1)?.toFloatOrNull() ?: 0.55f
            val t = parts.getOrNull(1) ?: "hello"
            val hands = HandsService.await(6_000)
            val ok = hands?.pasteViaMenu(t, fx, fy) == true
            speak("粘贴结果：" + ok)
            return
        }
        if (cmd.startsWith("打字")) {
            val t = cmd.removePrefix("打字").trim()
            val hands = HandsService.await(6_000)
            val a = hands?.typeText(t) == true
            val b = !a && hands?.typeWithoutNode(t) == true
            val c = !a && !b && hands?.pasteViaMenu(t) == true
            speak("输入结果：树=" + a + " 输入法=" + b + " 粘贴=" + c)
            return
        }
        if (cmd.startsWith("点发送")) {
            val hands = HandsService.await(6_000)
            var ok = hands?.sendViaIme() == true
            if (!ok) {
                hands?.tapByFraction(0.86f, 0.55f)
                ok = true
            }
            speak(if (ok) "点发送了" else "没点到发送")
            return
        }
        // 调试：试视觉 <问题> —— 用当前屏幕截图直接问视觉模型（验证视觉配置/时延）
        if (cmd.startsWith("试视觉")) {
            val q = cmd.removePrefix("试视觉").trim()
                .ifBlank { "用一句中文（不超过30字）描述这张截图；只输出 JSON：{\"summary\":\"...\"}" }
            val jpeg = HandsService.instance?.screenshotJpeg(1080, 75)
            val key = Vision.keyFor(this)
            LogBus.log("试视觉：key=" + (if (key.isBlank()) "无" else "有") + " 截图=" + (jpeg?.size ?: 0) + "B")
            val t0 = System.currentTimeMillis()
            val ans = withContext(Dispatchers.IO) { Vision.ask(key, jpeg ?: ByteArray(0), q) }
            LogBus.log("试视觉(" + (System.currentTimeMillis() - t0) + "ms)：" + (ans ?: "null").replace("\n", " ").take(500))
            speak(if (ans.isNullOrBlank()) "视觉模型没有回应" else "视觉模型回应了：" + ans.take(60))
            return
        }
        if (cmd.contains("读屏") || cmd == "dump") {
            val t = HandsService.instance?.dumpText().orEmpty()
            runCatching { java.io.File(filesDir, "last_dump.txt").writeText(t) }
            LogBus.log("读屏(" + t.length + "字)：" + t.take(2000))
            speak("屏幕文字共 " + t.length + " 字，已写入日志")
            return
        }
        LogBus.log("指令：${cmd}（自动发送=${wantSend}）")
        try {
            // 先看是不是主人教过的动作名（模糊匹配）
            TeachStore.find(this, cmd)?.let { taught ->
                speak("好，我按「" + taught.name + "」做一遍")
                ChatBus.agent("🎓 回放示教：" + taught.name + "（" + taught.steps.size + " 步）")
                val res = TeachPlayer.play(this, taught)
                speak(res)
                return
            }
            if (trySkill(cmd, wantSend)) return
            runAgent(cmd, wantSend)
        } catch (t: Throwable) {
            LogBus.log("处理异常：${t.javaClass.simpleName}: ${t.message}")
            runCatching {
                val f = java.io.File(filesDir, "errors.log")
                f.appendText("[" + nowText() + "] " + cmd + "\n" + t.stackTraceToString() + "\n\n")
            }
            val m = "出错了，我先停下来"
            ChatBus.agent(m)
            speaker.speak(m)
            StateBus.set(StateBus.State.IDLE)
        }
    }

    /**
     * 整理识别文本：结尾的“发送/发出去”当作发送指令并去掉；
     * “玫瑰/玫瑰表情”→ 🌹。
     */
    private fun normalize(raw: String): Pair<String, Boolean> {
        var s = Brands.forText(raw).trim().replace(Regex("[。！？!?.\\s]+$"), "")
        // 把误录进来的唤醒词去掉
        s = s.replace(Regex("^(小悉小悉|小悉|小西|小溪|小希|小夕|小熙)[，,。.!！]?"), "").trim()
        var send = false
        val tail = Regex("(然后|最后|就)?(发送|发出去|发出去吧|发出|发吧)(吧|啊|呀)?$")
        if (tail.containsMatchIn(s)) {
            send = true
            s = s.replace(tail, "").trim()
        }
        s = s.replace(Regex("[，,]?\\s*(再|然后)?(加|带|附)(上|个|一个)?(一个)?(玫瑰|玫瑰花)(表情|表情包)?"), "🌹")
        s = s.replace(Regex("(加|带|附)(上|个|一个)?(一个)?(玫瑰|玫瑰花)(表情|表情包)"), "🌹")
        return s to send
    }

    // ───────────────────── 示教 ─────────────────────

    /** 模糊判断"要教我"的说法。 */
    private fun isTeachIntent(cmd: String): Boolean {
        val t = cmd.replace(" ", "").trim('。', '！', '!', '，', ',')
        val keys = listOf(
            "学我做", "学我操作", "学我", "模仿我", "模仿我的操作", "跟我做", "跟我做一遍",
            "照我做", "跟着我做", "记录我的操作", "记录我操作", "录我的操作", "录下我的操作",
            "学习我的操作", "示教", "教我操作", "按我刚才做的",
        )
        if (keys.any { t.contains(it) }) return true
        // 兜底：短句里同时出现"我"和"做/操作"，且带学/模仿/跟/照
        return t.length <= 14 &&
            Regex("(学|模仿|跟|照|录).{0,4}我.{0,6}(做|操作|一遍|点|弄)").containsMatchIn(t)
    }

    /** 说「学我做」之后：亮出双指长按的小把手，先不录任何东西。 */
    private fun startTeachWaiting() {
        if (!android.provider.Settings.canDrawOverlays(this)) {
            speak("示教要一个小悬浮窗权限，先在设置里允许「显示在其他应用上层」")
            return
        }
        if (teachState == 2) {
            speak("现在正在录，先双指长按小把手停下来")
            return
        }
        teachState = 1
        speak("好。你双指长按屏幕上那个「示教」小把手，我就开始记录；先退出 App、到你想要的地方也行，长按之前我不会录")
        ChatBus.agent("🎓 示教待开始：双指长按「示教」小把手")
        val ok = TeachOverlay.show(this) { scope.launch { runCatching { onTeachHandle() } } }
        if (!ok) {
            teachState = 0
            speak("示教小把手没显示出来，检查一下悬浮窗权限")
        }
    }

    /** 小把手被双指长按（或轻点）：开始 / 结束录制。 */
    private suspend fun onTeachHandle() {
        when (teachState) {
            1 -> {
                teachState = 2
                TeachRecorder.start(this)
                TeachOverlay.setRecording(true)
                speak("开始记录了。做完再双指长按这个小把手，我就停")
                ChatBus.agent("🔴 示教录制中…")
            }
            2 -> {
                val steps = TeachRecorder.stop()
                TeachOverlay.hide()
                teachState = 0
                if (steps.isEmpty()) {
                    speak("这次没录到动作，再试一次吧")
                    return
                }
                val seq = TeachStore.addDraft(this, steps)
                pendingTeachSeq = seq.id
                teachNamePrompt = true
                ChatBus.agent("🎓 录到 " + steps.size + " 步，等我问名字")
            }
        }
    }

    // ───────────────────── 固定技能 ─────────────────────

    private suspend fun trySkill(cmd: String, send: Boolean): Boolean {
        val key = apiKey()
        val looksWeChat = cmd.contains("微信") || cmd.contains("发消息") || cmd.contains("发个消息")
        val looksFile = cmd.contains("文件") || cmd.contains("word") || cmd.contains("Word") || cmd.contains("文档")
        val lower = cmd.lowercase()
        val looksTaxi = cmd.contains("打车") || cmd.contains("滴滴") || lower.contains("didi") ||
            cmd.contains("叫车") || cmd.contains("叫辆") || cmd.contains("叫一辆") ||
            cmd.contains("专车") || cmd.contains("出租车") || cmd.contains("网约车")
        val looksTransit = cmd.contains("地铁") || cmd.contains("公交") || cmd.contains("怎么去") || cmd.contains("要多久") ||
            cmd.contains("开车") || cmd.contains("驾车") || cmd.contains("自驾") || cmd.contains("步行") ||
            cmd.contains("走路") || cmd.contains("骑行") || cmd.contains("怎么走")
        // 语音撤回：把上一句放回输入框，主人可以二次修改
        if (cmd.contains("撤回") && (cmd.contains("刚刚") || cmd.contains("刚才") || cmd.contains("上一句") || cmd.contains("说错"))) {
            // 跳过「撤回…」这句本身，取它前面那句
            val last = ChatBus.snapshot().filterIsInstance<ChatBus.Msg.User>().lastOrNull { it.text != cmd }
            if (last != null) {
                StateBus.requestUndo(last.text)
                LogBus.log("撤回：" + last.text)
                speak("好，已经放回输入框，你改。")
            } else {
                speak("没有可以撤回的话。")
            }
            return true
        }

        // 系统级「一句话办事」：打电话 / 闹钟 / 计时 / 音乐 / 音量 / 截屏 / 短信
        systemSkill(cmd, send)?.let { msg ->
            speak(msg)
            return true
        }

        if (!looksWeChat && !looksFile && !looksTaxi && !looksTransit) return false
        if (HandsService.await(8_000) == null) {
            speak("无障碍服务还没开启，先在设置里打开“小悉操作”")
            return true
        }
        if (key.isBlank()) return false
        StateBus.set(StateBus.State.WORKING)

        if ((looksWeChat && !looksTaxi) || looksFile) {
            val info = extractWeChat(key, cmd)
            var contact = info?.optString("contact", "")?.trim().orEmpty()
            if (contact.isBlank() || contact == "null") {
                // 大模型抽取失败时用规则兜底：给XXX发微信/消息
                val m = Regex("给(.{1,12}?)(发|发送)(一?条|个)?(微信|消息|信息)").find(cmd)
                contact = m?.groupValues?.get(1)?.trim().orEmpty()
                LogBus.log("规则抽联系人：" + contact)
            }
            if (contact.isBlank()) return false
            val info2 = info ?: org.json.JSONObject().apply {
                put("contact", contact)
                put("message", cmd.substringAfter("说", "").substringAfter("：", "").trim())
                put("file", "null")
            }
            val file = info2.optString("file", "").trim().let { if (it == "null") "" else it }
            val message = info2.optString("message", "").trim().let { if (it == "null") "" else it }
            if (file.isNotBlank()) {
                announce("好的，我把文件 " + file + " 发给" + contact + "。")
                say("正在把" + file + "发给" + contact)
                val hh = HandsService.await(8_000)
                val err = if (hh != null && hh.currentPackage().contains("tencent.mm")) {
                    Skills.wechatSendFileVision(contact, file)
                } else {
                    Skills.wechatSendFile(contact, file)
                }
                if (err == null) { speak("文件已经发给" + contact + "了"); return true }
                LogBus.log("发文件技能失败：" + err + "，改走大模型")
                return false
            }
            if (message.isBlank()) return false
            // 只有明确说了「发送」才真发；不采信抽取模型自作主张的 send 字段
            val autoSend = send || cmd.contains("发送") || message.endsWith("发送")
            val text = message.removeSuffix("发送").trim()
            if (!autoSend) {
                pendingCommand = cmd
                StateBus.pendingSend = true
                LogBus.log("待发送：已把文字留在输入框，等主人说「发送」")
            } else {
                pendingCommand = null
                StateBus.pendingSend = false
            }
            announce(
                "好的，我给" + contact + "发消息，内容是" + text.take(24) +
                    if (autoSend) "，说完就发出去。" else "，先不发送，等你说发送。",
            )
            say("正在给${contact}发消息")
            // 微信不暴露控件树 → 直接把微信拉到前台，用视觉模式操作
            val h = HandsService.await(8_000)
            if (h != null && !h.currentPackage().contains("tencent.mm")) {
                h.openApp("微信")
                delay(3_000)
            }
            val err = if (h != null && h.currentPackage().contains("tencent.mm")) {
                LogBus.log("微信界面不可读控件，走视觉技能")
                Skills.wechatSendVision(contact, text, autoSend)
            } else {
                Skills.wechatSendMessage(contact, text, autoSend)
            }
            if (err == null) {
                speak(if (autoSend) "已经发给${contact}了" else "已经输入好了，说“发送”我就发出去")
                return true
            }
            LogBus.log("发消息技能失败：${err}，改走大模型")
            return false
        }

        if (looksTaxi) {
            val info = Brain.extract(key,
                "从语音里抽取打车信息，输出 {\"from\":\"起点或null\",\"to\":\"终点\",\"when\":\"什么时候上车，如 2小时后\",\"send\":false}",
                cmd) ?: return false
            val obj = runCatching { JSONObject(info) }.getOrNull() ?: return false
            val to = obj.optString("to", "").trim().let { if (it == "null") "" else it }
            val from = obj.optString("from", "").trim().let { if (it == "null") "" else it }
            val whenText = obj.optString("when", "").trim().let { if (it == "null") "" else it }
            if (to.isBlank()) return false
            if (cmd.contains("微信") || cmd.contains("滴滴")) {
                speak("正在微信里打开打车")
                val resWx = Skills.wechatTaxiPreview(to)
                if (resWx != null) { speak(resWx); return true }
            }
            // 打车用哪个 App 也要按主人习惯来：第一次问一次，之后照办
            val taxiApp = habitFor("打车")
            if (taxiApp == null) {
                pendingHabitKind = "打车"
                pendingHabitCmd = cmd
                pendingHabitApp = "高德地图"
                speak("打车你平时用高德地图，还是微信里的滴滴？说一个，我记住，以后都按这个来")
                return true
            }
            if (taxiApp.contains("微信")) {
                speak("正在微信里打开打车")
                val resWx = Skills.wechatTaxiPreview(to)
                if (resWx != null) { speak(resWx); return true }
            }
            announce(
                "好的，帮你叫车去" + to +
                    (if (whenText.isNotBlank()) "，" + whenText + "上车" else "") +
                    "。只走到呼叫前，不替你按。",
            )
            say("正在高德里打开去" + to + "的打车")
            val res = Skills.taxiPreview(to)
            if (res != null) {
                speak(res)
                return true
            }
            val hint = "主人要打车去" + to + "，上车时间" + whenText.ifBlank { "现在" } + "。请在高德地图里完成打车，停在“呼叫”前。"
            return runAgent(hint, false)
        }

        if (looksTransit) {
            val info = Brain.extract(key,
                "从语音里抽取路线查询，输出 {\"dest\":\"目的地\",\"lat\":数字或null,\"lon\":数字或null}",
                cmd) ?: return false
            val obj = runCatching { JSONObject(info) }.getOrNull() ?: return false
            val dest = obj.optString("dest", "").trim()
            if (dest.isBlank()) return false
            val lat = if (obj.isNull("lat")) null else obj.optDouble("lat")
            val lon = if (obj.isNull("lon")) null else obj.optDouble("lon")
            // 用户没说怎么去，先问清楚（开车还是公交地铁），别默认按公交查
            val mode = Skills.detectTravelMode(cmd)
            if (mode == null) {
                pendingRouteDest = dest
                pendingRouteLat = lat
                pendingRouteLon = lon
                pendingRouteAt = System.currentTimeMillis()
                askThenListen("去" + dest + "你是想开车去，还是坐公交地铁？")
                return true
            }
            return routeAnswer(dest, lat, lon, mode)
        }
        return false
    }

    private fun extractWeChat(key: String, cmd: String): JSONObject? {
        val json = Brain.extract(key,
            "从语音里抽取发微信的要素。输出 {\"contact\":\"联系人备注名\",\"message\":\"要发的文字原文（不要带“发送”两个字，不要改写）\",\"file\":\"要发的文件名或null\",\"send\":true/false}",
            cmd) ?: return null
        return runCatching { JSONObject(json) }.getOrNull()
    }

    // ───────────────────── 大模型通用流程 ─────────────────────

    /** 系统能力分流：命中就执行并返回提示语，没命中返回 null 交给后面的技能/大模型。 */
    private suspend fun systemSkill(cmd: String, wantSend: Boolean): String? {
        val ctx = this
        // 习惯变更：说"打车用微信"这类和已记录习惯不一致时，先问一句要不要改
        val habitChange = detectHabitChange(cmd)
        if (habitChange != null) {
            pendingHabitChange = habitChange
            askThenListen("你现在记的是用「" + habitChange.second + "」" + habitChange.first +
                "，要改成「" + habitChange.third + "」吗？说是我就改，说不用就保持")
            return ""
        }
        // 购物：淘宝/天猫/京东/拼多多（只加购物车，绝不代付款）
        if (Shopping.looksLikeShopping(cmd)) {
            val intent = Shopping.parse(cmd, apiKey())
                ?: run { shopForcedQuery = null; return "没听清要买什么，再说一次" }
            // 手机壳/钢化膜必须知道机型，否则买回来装不上
            val knownInfo = MemoryStore.all(this).joinToString("；") { it.text }.take(300)
            val brief = Understand.brief(apiKey(), cmd, intent.appName, knownInfo)
            val forcedQuery = shopForcedQuery
            if (forcedQuery != null) shopForcedQuery = null
            if (forcedQuery == null && brief != null && brief.ask != null) {
                pendingShopClarify = intent.appName + "|" + brief.query
                // 本轮候选先记进 lastShop：就算追问超时，50 秒内补一句「十字的」也还能接上（只认本轮，不串上一轮）
                lastShopApp = intent.appName
                lastShopQuery = brief.query
                lastShopAt = System.currentTimeMillis()
                askThenListen(brief.ask)
                return ""
            }
            val savedModel = MemoryStore.all(this)
                .firstOrNull { it.text.startsWith("[偏好] 手机型号") }
                ?.text?.substringAfter("=")?.trim().orEmpty()
            val isCase = Regex("手机壳|手机套|保护壳|钢化膜").containsMatchIn(intent.query)
            val modelInCmd = Regex("红米|小米|华为|荣耀|iphone|苹果|note|mate|p\\d|k\\d|reno|vivo|oppo|一加|三星|真我")
                .containsMatchIn(cmd.lowercase())
            var shopQuery = forcedQuery ?: brief?.query ?: intent.query
            if (forcedQuery != null) LogBus.log("购物：使用追问合并后的搜索词 -> " + shopQuery)
            // 规格（机型/尺寸/颜色/容量）必须进搜索词，不能只留在 specs 里
            val specPart = intent.specs
                .replace("包邮", "").replace("旗舰店", "").replace("好评", "")
                .replace("7天无理由", "").replace("大厂", "").trim()
            if (specPart.isNotBlank()) {
                shopQuery = mergeQueryParts(shopQuery, specPart)
            }
            if (isCase && !modelInCmd && savedModel.isNotBlank()) {
                shopQuery = mergeQueryParts(intent.query + " " + savedModel, shopQuery)
                LogBus.log("购物：用记住的机型 " + savedModel)
            }

            // 信息太少（只有一个名词）就先问清楚，不瞎搜
            val bare = intent.query.length <= 4 && intent.specs.isBlank() &&
                Regex("黑|白|红|蓝|绿|灰|粉|M\\d|\\d+\\s*(mm|cm|码|号)").find(cmd) == null
            if (bare) {
                pendingShopClarify = intent.appName + "|" + intent.query
                lastShopApp = intent.appName
                lastShopQuery = shopQuery
                lastShopAt = System.currentTimeMillis()
                askThenListen("你要的" + intent.query + "有什么要求吗？比如颜色、规格、价位，说一句我就去搜")
                return ""
            }
            // 拍照搜同款必须先问：手边有没有实物？没实物就该按名字搜
            if (intent.cameraFirst && !cmd.contains("拍照搜")) {
                pendingShopAsk = intent.appName + "|" + intent.query + "|" + intent.specs
                lastShopApp = intent.appName
                lastShopQuery = shopQuery
                lastShopAt = System.currentTimeMillis()
                askThenListen("你手边有这个东西的实物吗？有的话我开拍照搜同款；没有我就按名字搜")
                return ""
            }
            lastShopApp = intent.appName
            lastShopQuery = shopQuery
            lastShopAt = System.currentTimeMillis()
            lastAddedSummary = ""
            lastAddedAt = 0L
            Shopping.lastDetailTitle = ""
            Shopping.lastAddedSummary = ""
            announce("去" + intent.appName + "找「" + shopQuery + "」")
            val answered = { k: String ->
                MemoryStore.all(this).any { it.text.startsWith("[建议] " + k) }
            }
            // 配套建议由 Understand 一并给出（同一枚模型调用，不再单独跑规则/额外调用）
            brief?.suggest?.let { sug -> "suggest" to sug }?.takeIf { (k, sug) -> !answered(k + ":" + sug) }
                ?.let { (k, sug) -> Advisor.Advice(k + ":" + sug, sug, "要不要顺手买" + sug + "？") }
                ?.let { adv ->
                LogBus.log("秘书提醒：" + adv.text)
                pendingAdviceKey = adv.key
                pendingAdviceAt = System.currentTimeMillis()
                pendingAdviceExtra = adv.extra
                pendingAdviceApp = intent.appName
                pendingAdviceQuery = intent.query
                speak(adv.text)
            }
            val err = Shopping.openAndSearch(this, intent.copy(query = shopQuery))
            if (err != null) return err
            val visionKey = Vision.keyFor(this)
            val res = Shopping.shopByScreenshot(
                visionKey,
                "买" + shopQuery + "，优先包邮、好评高、7天无理由、旗舰店",
                intent.specs,
                select = brief?.select ?: emptyList(),
                onLook = {
                    val now = System.currentTimeMillis()
                    if (now - lastLookAnnounceAt > 8_000) {
                        lastLookAnnounceAt = now
                        speak("现在我将查看屏幕")
                    }
                },
            )
            if (res.contains("已经加进购物车")) {
                // 摘要来自 Shopping.verifyInCart 的实际核对结果（购物车证据 + 详情页标题），不依赖回包格式
                val summary = Shopping.lastAddedSummary.ifBlank { Shopping.lastDetailTitle }
                if (summary.isNotBlank()) {
                    lastAddedSummary = summary
                    lastAddedAt = System.currentTimeMillis()
                    LogBus.log("购物：记录刚加购的商品摘要 -> " + lastAddedSummary.take(120))
                }
            }
            // 这一轮购物已经完成：建议（“要不要顺手买螺母”）当时只是提醒，别让它挂到下一句被误当成同意
            pendingAdviceKey = null
            pendingAdviceAt = 0L
            speak(res)
            // 已经自己说完并执行完了，返回空串让上层别再重复播报
            return ""
        }
        // 空调：先按主人习惯来；没记过习惯就先问一次，问完记住
        if (cmd.contains("空调")) {
            val kind = "空调"
            val habitApp = habitFor(kind)
            if (habitApp == null) {
                pendingHabitKind = kind
                pendingHabitCmd = cmd
                pendingHabitApp = "美的美居"
                return "你平时是用美的美居开空调吗？说是，我就记住，以后都按这个来；不是的话告诉我是哪个应用"
            }
            val pkg = appPackageOf(habitApp)
            if (pkg == null) {
                return "你平时用「" + habitApp + "」开空调，但这个应用现在不在手机上。换一个应用也行，你说名字"
            }
            runCatching {
                packageManager.getLaunchIntentForPackage(pkg)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ?.let { startActivity(it) }
            }
            delay(2_500)
            // 打开 App 后可能有权限弹窗挡着，先自己点掉
            AutoDialog.handle(HandsService.instance)?.let { done ->
                LogBus.log("空调：处理弹窗 " + done)
                delay(1_500)
            }
            val screen = HandsService.instance?.dumpText().orEmpty()
            val hasAc = screen.contains("空调") || screen.contains("℃") || screen.contains("温度") ||
                screen.contains("制冷") || screen.contains("制热")
            LogBus.log("空调界面（" + habitApp + "）：有空调=" + hasAc + " 字数=" + screen.length)
            if (!hasAc) {
                return "在「" + habitApp + "」里没看到空调设备，先在 " + habitApp + " 里登录并添加空调，之后我就能直接开"
            }
            return null
        }
        // 打电话
        Regex("(?:给|打给|拨打)([^\\s，。]{1,12}?)打电话|打电话给([^\\s，。]{1,12})").find(cmd)?.let { m ->
            val name = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            if (name.isNotBlank()) {
                announce("好的，我给" + name + "拨号。")
                val num = if (name.all { it.isDigit() || it == '+' }) name
                else IntentSkills.findPhone(ctx, name)
                if (num.isNullOrBlank()) return "通讯录里没找到" + name
                if (!IntentSkills.dial(ctx, num)) return "拨号盘打不开"
                StateBus.set(StateBus.State.IDLE)
                return "已经打开" + name + "的拨号盘，号码是" + num + "，你确认后按拨打。"
            }
        }
        // 闹钟
        if (cmd.contains("闹钟") || (cmd.contains("叫醒") && cmd.contains("点"))) {
            val (h, mi) = parseClock(cmd) ?: return "没听清要定几点，你再说一遍时间"
            announce("好的，定 " + h + " 点 " + mi + " 分的闹钟。")
            if (!IntentSkills.setAlarm(ctx, h, mi)) return "闹钟没设上"
            return "闹钟已经定在 " + h + " 点 " + mi + " 分。"
        }
        // 计时器
        Regex("计时(\\d{1,3})\\s*(分钟|秒|小时)").find(normalizeCnNumbers(cmd))?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: 0
            val sec = when (m.groupValues[2]) {
                "秒" -> n
                "小时" -> n * 3600
                else -> n * 60
            }
            if (sec > 0) {
                announce("好的，计时 " + n + " " + m.groupValues[2] + "。")
                if (IntentSkills.setTimer(ctx, sec)) return "计时开始，到点会响。"
            }
        }
        // 音乐
        if (cmd.contains("播放音乐") || cmd.contains("放音乐") || cmd.contains("暂停音乐") ||
            cmd == "暂停" || cmd == "继续播放" || cmd == "播放" || cmd.contains("停止播放")
        ) {
            announce("好的。")
            return if (IntentSkills.mediaPlayPause(ctx)) "已经切到播放或暂停。" else "播放控制没生效"
        }
        if (cmd.contains("下一首") || cmd.contains("切歌")) {
            return if (IntentSkills.mediaNext(ctx)) "下一首。" else "切歌失败"
        }
        // 音量
        if (cmd.contains("音量") || cmd.contains("声音大") || cmd.contains("声音小") ||
            cmd.contains("静音") || cmd.contains("大声") || cmd.contains("小声")
        ) {
            val mute = cmd.contains("静音")
            val up = cmd.contains("大") || cmd.contains("高")
            val v = IntentSkills.volume(ctx, if (mute) 0 else if (up) 2 else -2, mute)
            return when {
                mute -> "已经静音。"
                v >= 0 -> {
                    LogBus.log("音量：现值=" + v + " 方向=" + (if (mute) "静音" else if (up) "大" else "小") + " 格" +
                        "（android " + android.os.Build.VERSION.SDK_INT + "）")
                    "音量调到 " + v + " 格。"
                }
                else -> "调音量失败"
            }
        }
        // 截屏（只有"单纯截屏"才走这里；"截屏记录/截屏帮我记"要交给大脑做笔记）
        val pureShot = Regex("^(帮我|给我)?(截屏|截图|截个屏|截一下屏)[吧。！!]?$").matches(cmd.trim())
        if (pureShot) {
            val h = HandsService.await(3_000)
            val ok = h?.takeScreenshotNow() == true
            return if (ok) "已经截屏，可在相册看到。" else "截屏失败"
        }
        // 手动记坑要排在"记一下这个"之前，否则会被笔记分支抢走
        if (cmd.contains("记一下这个坑") || cmd.contains("这里点错了") || cmd.contains("记住这个错")) {
            val h = HandsService.instance
            val pkgName = h?.currentPackage().orEmpty()
            val screenText = h?.dumpText().orEmpty().ifBlank { "手动标记页面" }
            MistakeStore.record(this, pkgName.ifBlank { "unknown" }, screenText, "主人手动标记", "主人说这里点错了")
            return "记下了：这个页面（" + pkgName + "）小心点，下次我会避开刚才那种做法"
        }
        // 截屏笔记：截图 + 视觉总结 + 抓时间节点，进时间轴
        if (Regex("(截屏|截图)?(记一下这个|把这个记下来|截屏记录|截图记录|记录这个|记个笔记)").containsMatchIn(cmd)) {
            return recordScreenshotNote()
        }
        if ((cmd.contains("打开") || cmd.contains("看看")) && cmd.contains("时间轴")) {
            runCatching {
                startActivity(
                    Intent(this, TimelineActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return "时间轴打开了，你看屏幕上"
        }
        if (cmd.contains("目标")) {
            when {
                cmd.contains("完成") || cmd.contains("做完") -> {
                    val list = GoalStore.active(this)
                    if (list.isEmpty()) return "没有进行中的目标"
                    GoalStore.setStatus(this, list.first().id, "done")
                    return "好，「" + list.first().text.take(20) + "」标成完成了"
                }
                cmd.contains("我的") || cmd.contains("进展") || cmd.contains("有什么") ||
                    cmd.contains("还有") || cmd.contains("看看") -> {
                    val list = GoalStore.active(this)
                    if (list.isEmpty()) return "现在没有进行中的目标"
                    return "有 " + list.size + " 个进行中的目标：" + list.joinToString("；") { it.text }
                }
                else -> {
                    val t = cmd.replace(
                        Regex("^(帮我)?(新增|添加|设个|设一个|记住|记个|创建|我的目标是)?目标[:：]?") , "",
                    ).trim()
                    if (t.isBlank()) return "目标是什么内容？再说一遍"
                    GoalStore.add(this, t)
                    return "好，目标记下了：" + t + "。下次唤醒我会提醒你"
                }
            }
        }
        if (cmd.contains("有哪些技能") || cmd.contains("会哪些技能")) {
            val names = SkillFiles.names(this)
            if (names.isEmpty()) return "现在还没有技能文件"
            return "现在有 " + names.size + " 个技能：" + names.joinToString("、")
        }
        if (cmd.contains("技能文件") || cmd.contains("加技能")) {
            return "技能放在 " + java.io.File(filesDir, "skills").absolutePath + "，放一个 md 进去就能加新技能"
        }
        if (cmd.contains("最近的轨迹") || cmd.contains("回放轨迹")) {
            val list = Trajectory.recent(this)
            if (list.isEmpty()) return "还没有轨迹记录"
            return "最近几轮：" + list.joinToString("；")
        }
        if (cmd.contains("踩过的坑") || cmd.contains("犯过什么错") || cmd.contains("错误记录")) {
            val list = MistakeStore.all(this)
            if (list.isEmpty()) return "还没有踩坑记录，暂时没犯过重复的错"
            val top = list.sortedByDescending { it.count }.take(5).joinToString("；") {
                it.action + " 在这里" + it.note + "，" + it.count + " 次"
            }
            return "一共记着 " + list.size + " 条。最常犯的是：" + top
        }
        if (cmd.contains("时间轴") || cmd.contains("记了什么") || cmd.contains("我的笔记") || cmd.contains("看笔记")) {
            return showTimeline()
        }
        // 看看这是什么：后置摄像头静默拍一张 + 视觉识别
        if (cmd.contains("这是什么") || cmd.contains("这是什么东西") || cmd.contains("识别一下")) {
            val file = CameraCapture.capture(this) ?: return "拍照失败：" + (CameraCapture.lastError ?: "未知原因")
            val jpeg = runCatching { file.readBytes() }.getOrNull() ?: return "照片读不出来"
            val vKey = Vision.keyFor(this)
            if (vKey.isBlank()) return "拍到了，但没配视觉模型密钥，认不出来"
            val answer = withContext(Dispatchers.IO) {
                runCatching {
                    Vision.ask(vKey, jpeg, "用一句中文（不超过20字）说明照片里是什么，直接给结论，不要解释。")
                }.getOrNull()
            }
            return answer?.trim()?.take(120)?.ifBlank { "我没看清" } ?: "我没看清，再说一次"
        }
        // 拍照记录：拍一张，存相册 + 时间轴（时间轴可在设置里关掉）
        if (cmd.contains("拍照") || cmd.contains("拍一张") || cmd.contains("拍张")) {
            val file = CameraCapture.capture(this) ?: return "拍照失败：" + (CameraCapture.lastError ?: "未知原因")
            val jpeg = runCatching { file.readBytes() }.getOrNull() ?: return "照片读不出来"
            val at = System.currentTimeMillis()
            // 先落系统相册：用户打开相册就能直接看到，比较直观
            val galleryOk = withContext(Dispatchers.IO) {
                Gallery.savePhoto(this@AgentService, jpeg, "小悉_" + at + ".jpg")
            }
            val timelineOn = prefs().getBoolean("timeline_enabled", true)
            var summary = "拍了一张照片"
            if (timelineOn) {
                NotesStore.saveShot(this, at, jpeg)
                val vKey = Vision.keyFor(this)
                if (vKey.isNotBlank()) {
                    val reply = withContext(Dispatchers.IO) {
                        runCatching {
                            Vision.ask(vKey, jpeg, "用一句中文（不超过30字）描述这张照片的内容，作为日记标题。只输出 JSON：{\"summary\":\"...\"}")
                        }.getOrNull()
                    }
                    if (reply != null) {
                        val body = reply.substringAfter('{', "")
                        val json = if (body.isEmpty()) "" else "{" + body.substringBeforeLast('}') + "}"
                        runCatching { JSONObject(json) }.getOrNull()?.optString("summary")
                            ?.takeIf { it.isNotBlank() }?.let { summary = it }
                    }
                }
                NotesStore.add(this, summary, emptyList(), "notes/shots/$at.jpg")
                LogBus.log("拍照记录：" + summary)
            } else {
                LogBus.log("拍照：时间轴记录已关，只存相册")
            }
            return buildString {
                append("拍好了")
                if (timelineOn) append("，已经记进时间轴：").append(summary)
                else append("；时间轴记录关着，这回只存了相册")
                if (galleryOk) append("；相册里也能看到")
                else append("；相册没存进去（可能缺存储权限）")
            }
        }
        // 短信
        Regex("给([^\\s，。]{1,12}?)发短信说(.+)").find(cmd)?.let { m ->
            val name = m.groupValues[1]
            val text = m.groupValues[2].trim()
            val num = if (name.all { it.isDigit() || it == '+' }) name else IntentSkills.findPhone(ctx, name)
            if (num.isNullOrBlank()) return "通讯录里没找到" + name
            announce("好的，给" + name + "发短信说" + text.take(20) + (if (wantSend) "，说完就发。" else "，先不发送。"))
            return if (IntentSkills.sms(ctx, num, text, wantSend)) "短信已经准备好。" else "短信没发出去"
        }
        return null
    }

    /** 解析"七点/晚上八点半/明早7:10"这类时间。 */
    private fun cn2int(s: String): Int? {
        val d = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (s.isEmpty()) return null
        if (s == "十") return 10
        if (s.length == 1) return d[s[0]]
        if (s[0] == '十') return 10 + (d[s[1]] ?: return null)
        if (s[1] == '十') {
            val tens = d[s[0]] ?: return null
            return if (s.length == 2) tens * 10 else tens * 10 + (d[s[2]] ?: return null)
        }
        return null
    }

    /** 把「七点」「十二点半」「两分钟」里的中文数字换成阿拉伯数字，方便正则解析。 */
    private fun normalizeCnNumbers(text: String): String {
        return Regex("[零一二三四五六七八九十两]{1,4}").replace(text) { m ->
            cn2int(m.value)?.toString() ?: m.value
        }
    }
    private fun parseClock(cmd: String): Pair<Int, Int>? {
        val t = normalizeCnNumbers(cmd).replace("：", ":")
        Regex("(\\d{1,2})[:点时](\\d{1,2})?分?").find(t)?.let {
            var h = it.groupValues[1].toIntOrNull() ?: return null
            val mi = it.groupValues[2].toIntOrNull() ?: if (t.contains("半")) 30 else 0
            val pm = t.contains("下午") || t.contains("晚上") || t.contains("傍晚")
            if (pm && h < 12) h += 12
            if (h in 0..23 && mi in 0..59) return h to mi
        }
        return null
    }

    private suspend fun runAgent(cmd: String, wantSend: Boolean, announceFirst: Boolean = true): Boolean {
        if (announceFirst) announce(cmd.take(24))
        val key = apiKey()
        if (key.isBlank()) {
            speak("请先在设置里填写密钥")
            return true
        }
        StateBus.set(StateBus.State.WORKING)
        val hands = HandsService.await(8_000) ?: run {
            speak("无障碍服务还没开启，先在设置里打开“小悉操作”")
            return true
        }
        val history = StringBuilder()
        val runId = Trajectory.start(this, cmd)
        var lastSig = ""
        var sameCount = 0
        var lastAction = ""
        var visionTried = 0
        var visionOnly = 0
        // 纠错：没生效的次数 / 已经退回上一步的次数
        var noEffectCount = 0
        var rollbacks = 0
        // 连续"看截图"次数：视觉模型一直点不动时不能无限循环
        var lookStreak = 0
        // 完成核验：模型说 done 后最多核实几次，核实不过就继续做
        var verifyTries = 0
        // 模型自己给的短期计划（像成熟 agent 的 todo）
        var plan = mutableListOf<String>()
        for (step in 1..MAX_STEPS) {
            if (abortFlag) {
                abortFlag = false
                StateBus.partialText = ""
                StateBus.set(StateBus.State.IDLE)
                speak("好，停下了")
                return true
            }
            val stepStart = System.currentTimeMillis()
            // 每步动手前先看看有没有权限弹窗挡路，有就自己点掉
            AutoDialog.handle(hands)?.let { done ->
                history.append("（自动处理弹窗：${done}）\n")
                delay(1_200)
                continue
            }
            val screen = runCatching { hands.dumpText() }.getOrNull().orEmpty()
            val pkg = hands.currentPackage()
            val sig = screen.take(1200)
            if (sig == lastSig) sameCount++ else sameCount = 0
            lastSig = sig

            var hint = ""
            if (sameCount >= 2) hint = "⚠️ 界面连续${sameCount}轮没有变化，换个思路：用 look 看截图，或点别的控件。\n"
            if (screen.trim().length < 40) {
                // 这个 App 不暴露控件树（例如微信），只能靠截图 + 视觉模型
                visionOnly++
                if (visionOnly > 6) {
                    speak("这个界面我试了几次还是看不清，先停一下")
                    return true
                }
                LogBus.log("控件树为空（" + pkg + "），转视觉模式 " + visionOnly)
                val ok = lookAndAct(key, cmd, history.toString(), "现在该点哪里？请看截图里的界面。", "")
                if (ok) { delay(1_500); continue }
                speak("这个界面我看不到控件，需要你帮我看一下")
                return true
            }

            val prompt = buildString {
                // 行为准则：所有功能共用，避免死板地按字面匹配
                append("【行为准则】\n")
                append("1) 不确定就先问一句，别猜；没实物/没登录/没权限就直说，不要假装能办。\n")
                append("2) 动手前用一句话说明你要做什么；换模式（拍照、网页、换 App）必须先问主人。\n")
                append("3) 主人给的规格（型号/尺寸/颜色）必须核对，找不到就说明，不要用相近的凑数。\n")
                append("4) 有更划算或更省事的做法（套装、替代型号、先登录）主动提一句，一句话就够。\n")
                append("5) 付款、下单、发消息这类不可逆操作，一律停手让主人确认。\n")
                append("6) 说 done 之前必须确认屏幕上已经出现目标的最终状态：有选规格/确认弹窗、待填选项、还没发出去的内容都算没完成。\n")
                append("【完成标准】你说 done 后系统会截图核验；拿不出屏幕证据会被打回继续做。\n")
                append("现在：").append(nowText()).append("\n")
                append("主人指令：${cmd}\n")
                if (wantSend) append("（主人说了“发送”，能发就发）\n")
                append("当前应用：${pkg}\n")
                append("已完成步骤：\n").append(compactHistory(history)).append("\n")
                if (plan.isNotEmpty()) {
                    append("我的计划：\n")
                    plan.forEachIndexed { i, s -> append("  ").append(i + 1).append(") ").append(s).append("\n") }
                }
                val mem = MemoryStore.relevant(this@AgentService, cmd).joinToString("\n") { "- " + it.text }
                if (mem.isNotBlank()) append("相关长期记忆（必须遵守）：\n").append(mem).append("\n")
                val avoid = MistakeStore.hintFor(this@AgentService, pkg, screen)
                if (avoid.isNotBlank()) {
                    append("⚠️ 这个页面上这些做法以前失败过，别再重复：\n").append(avoid).append("\n")
                }
                append(hint)
                val fs = SkillFiles.match(this@AgentService, cmd)
                if (fs != null) append("【技能指引：").append(fs.name).append("】\n").append(fs.body).append("\n")
                append("当前屏幕文字（${screen.length} 字，已按预算裁剪）：\n")
                append(budgetScreen(screen))
            }
            LogBus.log(
                "上下文：屏幕 " + screen.length + "→" + budgetScreen(screen).length +
                    " 字，历史 " + compactHistory(history).length + " 字，计划 " + plan.size + " 步",
            )
            val reply = Brain.ask(key, prompt)
            if (reply == null) {
                speak("大脑没有回应，检查一下网络")
                return true
            }

            // 人机同屏：我思考的这几秒里如果界面被别人动了（人点得更快/误触），
            // 这次决策就已经过时了——直接丢掉，按新界面重新判断。
            val screenAfter = runCatching { hands.dumpText() }.getOrNull().orEmpty()
            val pkgAfter = runCatching { hands.currentPackage() }.getOrNull().orEmpty()
            if (screenAfter.isNotBlank() && (pkgAfter != pkg || screenAfter.take(400) != screen.take(400))) {
                LogBus.log("主人在我思考时动了手机：" + pkg + " -> " + pkgAfter + "，重新判断")
                ChatBus.agent("👀 你刚动过手机，我按现在的位置继续")
                history.append(
                    "（主人在你思考时自己操作了，界面已经变化。现在是 " + pkgAfter +
                        "，请以当前屏幕为准重新判断，不要重复已经完成的步骤）\n",
                )
                Trajectory.step(
                    this, runId, step, pkgAfter, screenAfter, "human", "", "主人手动操作", 0,
                )
                delay(300)
                continue
            }
            val obj = runCatching { JSONObject(reply.trim()) }.getOrNull()
            if (obj == null) {
                say(reply.take(120)); return true
            }
            val action = obj.optString("action")
            LogBus.log("第${step}步：${action} ${obj.toString().take(160)}")

            if (action == "forget") {
                val t = obj.optString("text").trim()
                if (t.isNotBlank()) {
                    MemoryStore.forget(this@AgentService, t)
                    LogBus.log("忘掉：" + t)
                    speak("好，那条我忘掉了")
                    return true
                }
                history.append("步骤${step}：要忘掉的内容是空的\n")
                continue
            }
            if (action == "remember") {
                val t = obj.optString("text").trim()
                if (t.isNotBlank()) {
                    pendingMemoryText = t
                    StateBus.pendingMemory = t
                    speak("要我记住「" + t.take(20) + "」吗？说是，或者说不用")
                    return true
                }
                history.append("步骤${step}：要记的内容是空的\n")
                continue
            }
            // 先出计划：像成熟 agent 的 todo，后续每步都带着它
            if (action == "plan") {
                val arr = obj.optJSONArray("steps")
                if (arr != null && arr.length() > 0) {
                    plan = (0 until arr.length()).map { arr.optString(it) }
                        .filter { it.isNotBlank() }.toMutableList()
                    history.append("计划：" + plan.joinToString(" → ") + "\n")
                    LogBus.log("计划：" + plan.joinToString(" → "))
                    continue
                }
            }
            // 模型自己发现点错了：记下来 + 自动退回，下次不再这么点
            if (action == "wrong") {
                val why = obj.optString("text").ifBlank { "进错页面" }
                MistakeStore.record(
                    this,
                    pkg,
                    screen,
                    lastAction.ifBlank { "上一步操作" },
                    why,
                )
                runCatching { hands.back() }
                LogBus.log("模型报告点错：" + why)
                speak("记下了，下次不这么点")
                history.append("步骤${step}：点错了（" + why + "），已按返回退回\n")
                delay(1_200)
                continue
            }
            if (action == "done") {
                val claim = obj.optString("text").ifBlank { "好了" }
                verifyTries++
                // 不直接相信模型：截图/文字证据核验通过才允许退出循环
                val v = verifyTask(cmd, claim, history.toString(), screen)
                if (v.done) {
                    LogBus.log("完成核验通过（" + (if (v.byVision) "视觉" else "文本") + "）：" + v.why)
                    speak(claim)
                    return true
                }
                LogBus.log("完成核验未通过（" + (if (v.byVision) "视觉" else "文本") + "）：" + v.why)
                ChatBus.agent("🔎 核验未通过：" + v.why.take(40))
                if (verifyTries >= MAX_VERIFY_TRIES) {
                    speak("我做到一半，但没能确认真的完成（" + v.why.take(24) + "）。先停在这里，你看一眼")
                    return true
                }
                history.append(
                    "步骤" + step + "：你说完成了（" + claim.take(30) + "），但验收没通过：" + v.why +
                        "。不要结束，继续把目标状态做出来：" +
                        v.next.ifBlank { "处理掉没完成的弹窗/选项/输入" } + "\n",
                )
                delay(700)
                continue
            }
            if (action == "answer") {
                speak(obj.optString("text").ifBlank { "好了" })
                return true
            }
            if (action == "look") {
                lookStreak++
                if (lookStreak >= 4) {
                    LogBus.log("连续 ${lookStreak} 次看截图都没有进展，停止")
                    speak("我看了几次还是没看清，先停一下，你帮我看一眼屏幕")
                    return true
                }
                val question = obj.optString("text").ifBlank { cmd }
                val looked = lookAndAct(key, cmd, history.toString(), question, screen)
                visionTried++
                Trajectory.step(
                    this, runId, step, pkg, screen, "look", question,
                    if (looked) "看截图后执行了动作" else "看截图没给出动作",
                    System.currentTimeMillis() - stepStart,
                )
                if (looked) { history.append("步骤${step}：看截图后执行了动作\n"); delay(1_500); continue }
                history.append("步骤${step}：截图分析没给出可用动作\n")
                if (visionTried >= 2) { speak("屏幕上我看不太清，需要你帮我看一下"); return true }
                continue
            }
            lookStreak = 0
            // 同一动作重复三次直接放弃
            fun numArg(k: String): String {
                val v = obj.optDouble(k, -999.0)
                return if (v.isNaN() || v == -999.0) "-" else String.format(java.util.Locale.US, "%.2f", v)
            }
            val actKey = action + "|" + obj.optString("text") + "|" + numArg("x") + "|" + numArg("y")
            if (actKey == lastAction) {
                sameCount++
                if (sameCount == 2) history.append("（注意：同一个动作已经重复两次，下一步必须换做法）\n")
            } else sameCount = 0
            lastAction = actKey
            if (sameCount >= 3) {
                if (rollbacks < MAX_ROLLBACKS) {
                    rollbacks++
                    MistakeStore.record(this, pkg, screen, actKey, "重复同一个动作没有效果")
                    runCatching { hands.back() }
                    LogBus.log("同一个动作重复三次，按返回退回一步（第${rollbacks}次）")
                    history.append("步骤${step}：重复同一个动作无效，已按返回退回上一步，请换一种做法\n")
                    lastAction = ""
                    sameCount = 0
                    delay(1_200)
                    continue
                }
                val looked = lookAndAct(key, cmd, history.toString(), "刚才重复点击没用，看看现在该点哪里", screen)
                if (looked) { delay(1_500); continue }
                speak("这一步卡住了，先停一下")
                return true
            }

            val human = performStep(obj)
            Trajectory.step(
                this, runId, step, pkg, screen, action, obj.toString(), human,
                System.currentTimeMillis() - stepStart,
            )
            LogBus.log("执行结果：${human}")
            if (human != null) history.append("步骤${step}：${human}\n")
            delay(if (action == "wait") 0 else 1_400)

            // ── 纠错：点错了/没反应 → 按返回退回上一步，换一种做法 ──
            val touchLike = action in setOf(
                "tap_text", "tap_id", "tap_xy", "long_press", "type", "send", "enter",
            )
            if (touchLike) {
                val after = runCatching { hands.dumpText() }.getOrNull().orEmpty()
                // 元素突然消失：多半是主人已经操作过了，不能算"点了没反应"去按返回
                if (human?.contains("没有") == true) {
                    history.append("步骤${step}：要点的东西已经不在了，可能界面已变，下一步按当前屏幕重新判断\n")
                    delay(600)
                    continue
                }
                val noEffect = after.take(1200) == sig
                if (noEffect) {
                    noEffectCount++
                    if (noEffectCount == 1) history.append("步骤${step}：点了，但界面没有任何变化\n")
                    if (noEffectCount >= 2) {
                        noEffectCount = 0
                        if (rollbacks < MAX_ROLLBACKS) {
                            rollbacks++
                            MistakeStore.record(this, pkg, screen, actKey, "点了界面没有任何变化")
                            runCatching { hands.back() }
                            LogBus.log("操作没生效，按返回退回一步（第${rollbacks}次）")
                            speak("刚才那一下没点对，我退回去重试")
                            history.append("步骤${step}：操作没生效，已按返回退回上一步，请换一种做法\n")
                            lastAction = ""
                            delay(1_200)
                            continue
                        }
                        speak("我试了几次都不对，先停下来，你看一下屏幕")
                        return true
                    }
                } else {
                    noEffectCount = 0
                }
            }
        }
        speak("步骤有点多，先做到这里")
        return true
    }

    /**
     * 任务完成核验：优先让视觉模型看截图，没有视觉密钥/没回应再用文本模型看屏幕树。
     * 这是"能不能终止"的最后一道闸：拿不出屏幕证据就不许退出 ReAct 循环。
     */
    private suspend fun verifyTask(
        goal: String,
        claim: String,
        history: String,
        screen: String,
    ): Verify.Verdict {
        val visionKey = Vision.keyFor(this)
        val hands = HandsService.instance
        if (hands != null && visionKey.isNotBlank()) {
            val v = withContext(Dispatchers.IO) {
                Verify.byVision(visionKey, hands, goal, claim, history)
            }
            if (v != null) return v
            LogBus.log("视觉核验没回应，降级为文本核验")
        }
        val t = withContext(Dispatchers.IO) {
            Verify.byText(apiKey(), goal, claim, screen, history)
        }
        if (t != null) return t
        return Verify.Verdict(false, "视觉和文本核验都没回应，无法确认", "再看一眼屏幕，确认目标状态", false)
    }

    /** 截图（带编号网格）+ 视觉模型 → 执行下一步。 */
    private suspend fun lookAndAct(
        key: String, cmd: String, history: String, question: String, screenText: String,
    ): Boolean {
        val hands = HandsService.instance ?: return false
        val visionKey = Vision.keyFor(this)
        if (visionKey.isBlank()) {
            LogBus.log("没有视觉模型密钥，跳过看截图")
            return false
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastLookAnnounceAt > 8_000) {
            lastLookAnnounceAt = nowMs
            speak("现在我将查看屏幕")
        }
        val obj = Vision.decide(visionKey, hands, question.ifBlank { cmd }, history) ?: return false
        val cell = obj.optString("cell")
        if (cell.isNotBlank()) {
            val p = Vision.parseCell(cell) ?: return false
            hands.tapByFraction(p.first, p.second)
            LogBus.log("视觉点击 " + cell + " -> " + p.first + "," + p.second)
            return true
        }
        if (obj.optString("action") == "done") {
            obj.optString("why").takeIf { it.isNotBlank() }?.let { LogBus.log("视觉：这一步已完成 " + it) }
            // 视觉说"完成"只代表这一步不用再点了，不代表整个任务完成；交给文本大脑/核验判断
            return false
        }
        return false
    }

    private fun extractJson(text: String): String? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }

    /** 执行一个动作，返回人类可读描述；null 表示无需记录。 */
    private fun performStep(obj: JSONObject): String? {
        val hands = HandsService.instance ?: return "无障碍没开"
        return when (obj.optString("action")) {
            "tap_text" -> {
                val t = obj.optString("text")
                if (PayGuard.isDangerous(t)) return PayGuard.refusal(t)
                if (hands.tapByText(t) || hands.tapByTextContains(t)) "点了「${t}」" else "屏幕上没有「${t}」"
            }
            "tap_id" -> {
                val id = obj.optString("text")
                if (hands.tapById(id)) "按 id 点了 ${id}" else "没有 id 为 ${id} 的控件"
            }
            "tap_xy" -> {
                hands.tapByFraction(obj.optDouble("x", 0.5).toFloat(), obj.optDouble("y", 0.5).toFloat())
                "点了屏幕 (${obj.optDouble("x")},${obj.optDouble("y")})"
            }
            "long_press" -> {
                hands.longPressFraction(obj.optDouble("x", 0.5).toFloat(), obj.optDouble("y", 0.5).toFloat())
                "长按了屏幕"
            }
            "type" -> {
                val t = obj.optString("text")
                when {
                    hands.typeText(t) -> "输入了「${t.take(30)}」"
                    hands.typeWithoutNode(t) -> "直接输入了「${t.take(30)}」"
                    else -> "没有找到输入框"
                }
            }
            "send" -> {
                var t = obj.optString("text")
                if (hands.findInputBox() == null) hands.tapByFraction(0.4f, 0.93f)
                val typed = hands.typeText(t)
                Thread.sleep(400)
                val sent = hands.pressSend()
                when {
                    typed && sent -> "输入并发送了「${t.take(30)}」"
                    typed -> "输入了「${t.take(30)}」，但没找到发送键"
                    else -> "消息输不进去"
                }
            }
            "enter" -> if (hands.pressImeEnter()) "按了回车" else "无法按回车"
            "swipe" -> {
                hands.swipe(
                    obj.optDouble("x1", 0.5).toFloat(), obj.optDouble("y1", 0.8).toFloat(),
                    obj.optDouble("x2", 0.5).toFloat(), obj.optDouble("y2", 0.2).toFloat(),
                )
                "滑了一下"
            }
            "scroll" -> {
                val ok = if (obj.optString("dir") == "up") hands.scrollBackward() else hands.scrollForward()
                if (ok) "翻了页" else "这里不能翻页"
            }
            "back" -> { hands.back(); "返回" }
            "home" -> { hands.home(); "回到桌面" }
            "recents" -> { hands.recents(); "打开多任务" }
            "wait" -> { Thread.sleep(obj.optLong("ms", 1200).coerceIn(200, 5000)); "等了一下" }
            "open_app" -> {
                val q = obj.optString("text")
                val err = hands.openApp(q)
                if (err == null) "打开了「${q}」" else err
            }
            else -> obj.optString("text").takeIf { it.isNotBlank() }
        }
    }

    // ───────────────────── 语音 I/O ─────────────────────

    private fun toast(text: String) {
        if (text.isBlank()) return
        runCatching {
            android.os.Handler(mainLooper).post {
                android.widget.Toast.makeText(applicationContext, text, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private var bargeJob: kotlinx.coroutines.Job? = null
    private var execJob: kotlinx.coroutines.Job? = null
    /** 被打断后：不用再喊一遍唤醒词，直接听下一句。 */
    @Volatile
    private var skipWakeOnce = false

    /** 目标提醒的冷却时间，避免每次唤醒都念。 */
    @Volatile
    private var lastGoalReminderAt: Long = 0L

    /**
     * 问完直接把麦克风打开：主人不用再喊唤醒词。
     * 说完问题 → 等 TTS 念完 → 开录 → 识别 → 当成新指令处理。
     */
    private suspend fun askThenListen(question: String) {
        stopBargeIn()   // 问问题的时候别开打断监听，否则它会把问题自己听进去
        // 从提问一开始就允许用文字回答（submitText 会直接完成这个 waiter，不进 textQueue）
        val waiter = kotlinx.coroutines.CompletableDeferred<String>()
        pendingAnswer = waiter
        var answered = false
        try {
            ChatBus.agent(question)
            LogBus.log("追问：" + question)
            if (::speaker.isInitialized && speaker.isReady) speaker.speak(question) else toast(question)
            var waited = 0
            while (::speaker.isInitialized && speaker.isReady && speaker.speaking && waited < 120) {
                kotlinx.coroutines.delay(150)
                waited++
            }
            // 问题还没念完就有人用文字答了：不用再开麦
            var typed = if (waiter.isCompleted) runCatching { waiter.getCompleted() }.getOrNull() else null
            var heard: String? = null
            if (typed.isNullOrBlank()) {
                StateBus.set(StateBus.State.LISTENING)
                StateBus.partialText = ""
                startListeningIndicator()
                // 首句最多等 12 秒（默认 8 秒太短：听完问题再想一下就会超时判没听清）
                val wav = recordUtterance(maxIdleSeconds = 12, partial = true, silenceOverride = 2_500L, firstSpeechTimeoutMs = 12_000)
                stopListeningIndicator()
                heard = wav?.let { LocalAsr.transcribe(it) }?.trim()
                typed = if (waiter.isCompleted) runCatching { waiter.getCompleted() }.getOrNull() else null
            }
            // 文字回答优先（意图最明确），没有再用语音识别
            val ans = typed?.takeIf { it.isNotBlank() } ?: heard?.takeIf { it.isNotBlank() }
            LogBus.log("追问回答：" + (ans ?: "") + (if (!typed.isNullOrBlank()) "（文字回答）" else ""))
            // 只有标点/空白的识别结果（环境杂音，如「。」）不算回答
            if (ans.isNullOrBlank() || ans.none { it.isLetterOrDigit() }) {
                // 没回答：清掉这一轮挂着的追问状态，免得下一句被旧查询污染。
                // 但保留本轮购物候选（lastShop*）60 秒，主人稍后补一句「十字的」还能接上。
                clearPendingContext(keepShop = true)
                speak("没听清，再说一次「小悉小悉」")
                StateBus.set(StateBus.State.IDLE)
                return
            }
            pendingAnswer = null
            answered = true
            ChatBus.user(ans)
            // 回答后要跑长流程（搜索/加购）：重新打开打断监听，主人随时能喊「小悉小悉」停下
            startBargeIn()
            handleCommand(ans)
        } finally {
            if (pendingAnswer === waiter) pendingAnswer = null
            // 被取消/异常中断：把挂着的追问状态清干净（否则会变成僵尸 waiter，之后所有指令被吞）
            if (!answered) clearPendingContext(keepShop = true)
        }
    }

    /** 上次说"现在我将查看屏幕"的时间，避免连说两遍。 */
    @Volatile private var lastLookAnnounceAt = 0L

    /** 提问后等回答：文字指令可直接当答案（由 handleCommand / tryAnswerPending 完成这个 Deferred）。 */
    @Volatile private var pendingAnswer: kotlinx.coroutines.CompletableDeferred<String>? = null

    /** 文字入口用：有挂着的追问就把这句话直接作为答案交给 waiter。 */
    fun tryAnswerPending(text: String): Boolean {
        val w = pendingAnswer ?: return false
        if (w.isCompleted) return false
        w.complete(text.trim())
        LogBus.log("追问：收到文字回答（" + text.trim().take(20) + "）")
        return true
    }

    /** 追问回答后强制使用的购物搜索词（保住已确认的限定词）。 */
    @Volatile private var shopForcedQuery: String? = null

    @Volatile private var pendingAdviceAt: Long = 0L

    /** 最近一次购物（app / 搜索词 / 时间）：让「十字的」这种补充并进上一轮。 */
    @Volatile private var lastShopApp: String? = null
    @Volatile private var lastShopQuery: String? = null
    @Volatile private var lastShopAt: Long = 0L

    /** 刚加进购物车的商品摘要（标题/规格/店铺）+ 时间：判断补充要求是否已满足、避免重复加购。 */
    @Volatile private var lastAddedSummary: String = ""
    @Volatile private var lastAddedAt: Long = 0L

    /** 判断是不是对上一轮购物的补充（短句 + 明确的规格/颜色/材质/型号词；裸的「…的」不算）。 */
    private fun looksLikeShopAddOn(cmd: String): Boolean {
        val c = cmd.trim().trimEnd('。', '！', '!', '，', ',')
        if (c.isEmpty() || c.length > 12) return false
        if (c in listOf("返回", "退出来", "取消", "不用了", "算了", "好的", "好", "停", "停下", "不用", "不是", "对", "是的", "啊", "嗯")) return false
        // 开头像新指令动词的，不当补充（「打开小米」「买黑色的」等）
        val verbs = listOf("打开", "关闭", "查看", "查", "发", "搜", "买", "提醒", "设置", "播放", "放", "回", "去", "帮", "给", "看", "打", "导", "叫", "定", "记", "连", "删", "清", "换", "开", "关")
        if (verbs.any { c.startsWith(it) }) return false
        val kw = listOf("十字", "一字", "内六角", "梅花", "沉头", "圆头", "平头", "盘头", "半圆", "不锈钢", "镀锌", "碳钢",
            "黑色", "白色", "银色", "金色", "红色", "蓝色", "绿色", "粉色", "灰色",
            "加长", "包邮", "mm", "毫米", "厘米", "寸", "号", "苹果", "华为", "小米", "红米", "荣耀", "iphone",
            "type-c", "usb", "快充", "旗舰店", "大包", "小包", "一包", "两包")
        return kw.any { c.contains(it, ignoreCase = true) } ||
            Regex("(?i)m\\d+").containsMatchIn(c) ||
            Regex("\\d+\\s*(?:mm|毫米|厘米|寸|号|v|mah)", RegexOption.IGNORE_CASE).containsMatchIn(c)
    }

    /** 是不是在回答上一轮的追问（短句/带规格词，且不像一条完整的新指令）。 */
    private fun isClarifyAnswer(cmd: String): Boolean {
        val c = cmd.trim()
        if (c.isEmpty() || c.length > 24) return false
        val verbs = listOf("打开", "关闭", "查看", "查一下", "查查", "发微信", "发消息", "发", "搜", "买", "提醒", "设置", "播放", "放", "回", "去", "帮", "给", "看", "打", "导", "叫", "定", "记", "连", "删", "清", "换", "开", "关")
        return verbs.none { c.startsWith(it) }
    }

    /** 从「我用的是红米K70」这类回答里只抽机型，别把整句存进记忆/搜索词。 */
    private fun extractPhoneModel(text: String): String {
        val m = Regex("(?i)(红米\\s*[a-z0-9]+|小米\\s*[a-z0-9]*\\d+[a-z0-9]*|华为\\s*[a-z0-9]+|荣耀\\s*[a-z0-9]+|iphone\\s*\\d+[a-z0-9 ]*|苹果\\s*\\d+[a-z0-9 ]*|note\\s*\\d+[a-z0-9 ]*|mate\\s*\\d+[a-z0-9 ]*|p\\d+[a-z0-9]*|k\\d+[a-z0-9]*|reno\\s*\\d+[a-z0-9]*|vivo\\s*[a-z0-9]+|oppo\\s*[a-z0-9]+|一加\\s*[a-z0-9]+|三星\\s*[a-z0-9]+|真我\\s*[a-z0-9]+)")
            .find(text)?.value?.trim().orEmpty()
        return m
    }

    /** 去掉口语填充词和结尾的「的」： 「我要十字的」→「十字」，「20毫米的」→「20毫米」。 */
    private fun cleanSpecToken(raw: String): String {
        var s = raw.trim().trimEnd('的', '。', '，', ',', '！', '!', ' ')
        s = s.replace(Regex("^(我要|我想要|想要|要|买|来|换成|换|改成|改|就|还是|然后|再|那个|这种|那种)"), "").trim()
        s = s.replace(Regex("(那种|这种|的)$"), "").trim()
        return s
    }

    /** 把追加词拼进搜索词：同义重复（20mm / 20毫米 / 20毫米的）只留一个；已存在的词不重复加。 */
    private fun mergeQueryParts(base: String, extra: String): String {
        var out = base.trim()
        val tokens = extra.trim().split(Regex("[\\s,，、;；/]+")).map { cleanSpecToken(it) }.filter { it.isNotBlank() }
        for (t in tokens) {
            // 整词已存在才算重复（避免子串误吞：M3 不能被 M30 吞掉）
            if ((" " + out + " ").contains(" " + t + " ")) continue
            val num = Regex("(\\d+(?:\\.\\d+)?)").find(t)?.groupValues?.get(1)
            val isMm = t.endsWith("mm", true) || t.endsWith("毫米")
            if (num != null && isMm && (out.contains(num + "mm", true) || out.contains(num + "毫米"))) continue
            out = (out + " " + t).trim()
        }
        return out
    }

    /** 清掉所有挂着的追问/补充状态；keepShop=true 时保留本轮购物候选（lastShop*）供稍后补规格。 */
    private fun clearPendingContext(keepShop: Boolean = false) {
        pendingShopClarify = null
        pendingShopAsk = null
        pendingRouteDest = null
        pendingRouteLat = null
        pendingRouteLon = null
        pendingRouteAt = 0L
        pendingAdviceKey = null
        pendingAdviceAt = 0L
        pendingAdviceExtra = ""
        pendingAdviceApp = ""
        pendingAdviceQuery = ""
        pendingHabitChange = null
        pendingHabitKind = null
        pendingHabitCmd = null
        pendingAmbiguous = null
        shopForcedQuery = null
        if (!keepShop) {
            lastShopApp = null
            lastShopQuery = null
            lastShopAt = 0L
            lastAddedSummary = ""
            lastAddedAt = 0L
        }
    }

    /** 等主人回答出行方式：要查路线到哪。 */
    @Volatile private var pendingRouteDest: String? = null
    @Volatile private var pendingRouteLat: Double? = null
    @Volatile private var pendingRouteLon: Double? = null
    @Volatile private var pendingRouteAt: Long = 0L

    /** 按指定出行方式查路线并播报。 */
    private suspend fun routeAnswer(dest: String, lat: Double?, lon: Double?, mode: String): Boolean {
        val name = when (mode) {
            "drive" -> "开车"
            "walk" -> "步行"
            "bike" -> "骑行"
            else -> "公交地铁"
        }
        announce("查一下去" + dest + "的" + name + "路线要多久")
        say("正在查去${dest}的" + name + "路线")
        val answer = Skills.transitMinutes(dest, lat, lon, mode)
        if (answer != null) { speak(answer); return true }
        return runAgent("用高德地图查一下从现在去${dest}的" + name + "路线要多久，把结果读给主人听", false)
    }

    /** 等主人补充规格：app|query。 */
    @Volatile private var pendingShopClarify: String? = null

    /** 等主人回答"有没有实物"：app|query|specs。 */
    @Volatile private var pendingShopAsk: String? = null

    // ───────── 示教 ─────────
    /** 0=空闲，1=等双指长按开始，2=正在录制 */
    @Volatile private var teachState = 0
    /** 录完的草稿 id；下一句就是动作名字 */
    @Volatile private var pendingTeachSeq = 0L
    /** 由主循环负责开麦问名字，避免和唤醒词抢麦克风 */
    @Volatile private var teachNamePrompt = false

    /** 秘书建议的待答案：类别、补充关键词、原 App、原查询。 */
    @Volatile private var pendingAdviceKey: String? = null
    @Volatile private var pendingAdviceExtra: String = ""
    @Volatile private var pendingAdviceApp: String = "淘宝"
    @Volatile private var pendingAdviceQuery: String = ""

    /** 等待确认的习惯变更：(类别, 旧, 新)。 */
    @Volatile
    private var pendingHabitChange: Triple<String, String, String>? = null

    /** 等待用户确认"习惯用哪个应用"的动作类别 + 原指令。 */
    @Volatile
    private var pendingHabitKind: String? = null
    @Volatile
    private var pendingHabitCmd: String? = null
    @Volatile
    private var pendingHabitApp: String? = null

    /** 等待澄清"上午还是下午"的原指令。 */
    @Volatile
    private var pendingAmbiguous: Pair<String, Int>? = null

    /** 是不是在喊唤醒词：严格词表 + 近似兜底（"小溪/小西/小希"这类误听也要认）。 */
    private fun isWakeWord(text: String): Boolean {
        val t = text.replace(" ", "").trim('。', '！', '，', ',', '.', '?')
        if (t.isEmpty()) return false
        if (WAKE_WORDS.any { t.contains(it) }) return true
        // 同音兜底：小悉常被听成 小溪/小西/小希/小夕/小熙，只要带「小」+ 任一同音字就算唤醒
        if (t.length <= 8 && t.contains("小") &&
            (t.contains("悉") || t.contains("西") || t.contains("希") || t.contains("溪") ||
                t.contains("夕") || t.contains("熙") || t.contains("息") || t.contains("喜"))) return true
        return false
    }

    /**
     * 执行期间的"打断监听"：只认唤醒词「小悉小悉」。
     * 听到就把 abortFlag 立起来、掐掉正在念的话，让主循环在下一步停下来。
     */
    private fun startBargeIn() {
        if (bargeJob?.isActive == true) return
        bargeJob = scope.launch(Dispatchers.IO) {
            abortFlag = false
            LogBus.log("打断监听：开")
            while (isActive) {
                val wav = runCatching {
                    recordUtterance(maxIdleSeconds = 4, silenceOverride = 600, firstSpeechTimeoutMs = 4_000, sensitivity = 1.4)
                }.getOrNull()
                if (!isActive) break
                if (wav == null) { kotlinx.coroutines.delay(200); continue }
                val heard = runCatching { LocalAsr.transcribe(wav) }.getOrNull()
                if (heard.isNullOrBlank()) continue
                LogBus.log("打断监听听到：" + heard)
                val stopSay = heard.contains("停") || heard.contains("别动") || heard.contains("暂停")
                if (isWakeWord(heard) || stopSay) {
                    abortFlag = true
                    // 直接掐掉正在跑的任务：技能里的 delay/网络请求会立刻抛 CancellationException
                    runCatching { execJob?.cancel() }
                    skipWakeOnce = true
                    LogBus.log("打断：已取消当前任务")
                    runCatching { speaker.stop() }
                    runCatching { beep() }
                    LogBus.log("打断：主人喊了唤醒词")
                    break
                }
                // 排掉"自己的朗读回声"：刚才 TTS 念的内容被麦克风又听回来了
                val self = lastReply
                if (self.isNotBlank() && isSelfEcho(heard, self)) {
                    LogBus.log("忽略自己的朗读回声：" + heard.take(20))
                    continue
                }
            }
            LogBus.log("打断监听：关")
        }
    }

    /** 判断听到的是不是自己刚念的那句话（去掉标点后互相包含）。 */
    private fun isSelfEcho(heard: String, spoken: String): Boolean {
        fun norm(s: String) = s.replace(Regex("[\\s。，！？,.!?、：:；;]"), "")
        val h = norm(heard)
        val s = norm(spoken)
        if (h.length < 4 || s.isBlank()) return false
        if (s.contains(h)) return true
        if (h.length >= 8 && h.contains(s.take(8))) return true
        if (s.length >= 8 && h.length >= 6 && s.startsWith(h.take(6))) return true
        return false
    }

    private fun stopBargeIn() {
        bargeJob?.cancel()
        bargeJob = null
    }

    /**
     * 动手之前先复述一遍要做的事：让主人知道"它听懂了"，而不是莫名其妙被翻手机。
     * 语音 + 聊天气泡 + 日志三处留痕。
     */
    private fun announce(text: String) {
        if (text.isBlank()) return
        ChatBus.agent("🔊 " + text)
        LogBus.log("复述：" + text)
        if (::speaker.isInitialized && speaker.isReady) speaker.speak(text) else toast(text)
    }

    @Volatile
    private var lastReply: String = ""

    private fun speak(text: String) {
        if (text.isBlank()) return
        LogBus.log("说：" + text.replace("\n", " ").take(90))
        lastReply = text
        ChatBus.agent(text)
        StateBus.set(StateBus.State.IDLE)
        speaker.speak(text)
        if (!speaker.isReady) {
            // 这台机器没有可用中文语音引擎时，至少弹出来给主人看到
            runCatching {
                android.os.Handler(mainLooper).post {
                    android.widget.Toast.makeText(
                        applicationContext, text,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun say(text: String) {
        ChatBus.agent(text)
    }

    /** 点亮屏幕（后台服务不能直接唤醒，拉一个透明 Activity）。 */
    private fun wakeScreen() {
        runCatching {
            startActivity(
                Intent(this, WakeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
        }
    }

    /** 耳机键 / 悬浮球按一下：不用喊唤醒词，直接进入"我在听"。 */
    private fun onTrigger(source: String) {
        LogBus.log("收到触发（" + source + "）")
        triggerPending = true
        // 正在跑任务就先收手，跟"打断"一样
        runCatching { execJob?.cancel() }
    }

    /** 耳机键通道：MediaSession 能收到各个品牌耳机/蓝牙的播放键。 */
    private fun setupMediaSession() {
        runCatching {
            val s = MediaSession(this, "XiAide")
            s.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            s.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ev = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (ev == null || ev.action == KeyEvent.ACTION_DOWN) onTrigger("耳机键")
                    return true
                }

                override fun onPlay() {
                    onTrigger("播放键")
                }

                override fun onPause() {
                    onTrigger("暂停键")
                }
            }, null)
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE,
                    )
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                    .build(),
            )
            val receiverPi = PendingIntent.getBroadcast(
                this,
                0,
                Intent(this, MediaButtonReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            s.setMediaButtonReceiver(receiverPi)
            s.isActive = true
            mediaSession = s
            LogBus.log("耳机键通道就绪（MediaSession）")
        }.onFailure { LogBus.log("耳机键通道失败：" + (it.message ?: it.javaClass.simpleName)) }
    }

    /**
     * 短促地拿一次音频焦点再还回去：
     * 系统才会把我们记成"最近放媒体的应用"，媒体按键才有我们的份。
     * 800ms 后归还，不会一直压着别人的音乐。
     */
    private fun pulseAudioFocus() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = android.media.AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
                ).setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                ).setOnAudioFocusChangeListener { }.build()
                am.requestAudioFocus(req)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { runCatching { am.abandonAudioFocusRequest(req) } },
                    800L,
                )
            }
        }.onFailure { LogBus.log("音频焦点脉冲失败：" + (it.message ?: "")) }
    }

    /** 悬浮球：有权限就挂上，点一下等于喊了一次唤醒词。 */
    private fun ensureAccessories() {
        if (mediaSession == null) {
            setupMediaSession()
            pulseAudioFocus()
        }
        // 设置里可以关掉（系统自带的无障碍快捷键也是同一个图标，嫌重复就关）
        if (!prefs().getBoolean("floating_ball", false)) {
            ball?.hide()
            return
        }
        val b = ball ?: FloatingBall(this) { onTrigger("悬浮球") }.also { ball = it }
        if (!b.isShowing()) b.show()
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 全面体检：把每个环节的状态一口气报出来（也写进日志方便排查）。 */
    private fun fullCheck(): String {
        val h = HandsService.instance
        val pm = packageManager
        fun has(pkg: String) = try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (t: Throwable) {
            pm.getLaunchIntentForPackage(pkg) != null
        }
        val sb = StringBuilder()
        sb.append(if (h != null) "无障碍正常；" else "无障碍没开；")
        sb.append(if (hasMicPermission()) "麦克风有；" else "麦克风没权限；")
        sb.append(if (LocalAsr.isReady) "离线识别就绪；" else "识别模型没就绪；")
        val ttsOk = ::speaker.isInitialized && speaker.isReady
        sb.append(if (ttsOk) "朗读正常；" else "朗读不可用；")
        sb.append(if (apiKey().isNotBlank()) "大脑密钥有；" else "缺大脑密钥；")
        sb.append(if (Vision.keyFor(this).isNotBlank()) "视觉密钥有（" + Vision.modelSummary() + "）；" else "缺视觉密钥；")
        sb.append("微信").append(if (has("com.tencent.mm")) "有；" else "没有；")
        sb.append("高德").append(if (has("com.autonavi.minimap")) "有；" else "没有；")
        sb.append("WPS").append(if (has("cn.wps.moffice_eng.xiaomi.lite")) "有。" else "没有。")
        sb.append("当前界面：").append(h?.currentPackage() ?: "未知")
        return sb.toString()
    }

    /** 语音自检：把当前能力用一句话报给主人。 */
    private fun selfCheck(): String {
        val h = HandsService.instance
        val pm = packageManager
        fun installed(pkg: String) = pm.getLaunchIntentForPackage(pkg) != null
        val sb = StringBuilder()
        sb.append(if (h != null) "无障碍正常。" else "无障碍还没开，我动不了手机。")
        sb.append(if (hasMicPermission()) "麦克风正常。" else "麦克风权限没给。")
        sb.append(if (LocalAsr.isReady) "本地识别就绪。" else "识别模型还在加载。")
        sb.append(if (apiKey().isNotBlank()) "大脑密钥已配置。" else "缺大脑密钥。")
        sb.append("微信").append(if (installed("com.tencent.mm")) "有，" else "没有，")
        sb.append("高德").append(if (installed("com.autonavi.minimap")) "有，" else "没有，")
        sb.append("WPS").append(if (installed("cn.wps.moffice_eng.xiaomi.lite")) "有。" else "没有。")
        return sb.toString()
    }

    /** 截屏 → 视觉总结 → 存进时间轴。返回要说的话。 */
    private suspend fun recordScreenshotNote(): String {
        if (!prefs().getBoolean("timeline_enabled", true)) {
            return "时间轴记录关着；要记的话先在设置里打开「自动记录时间轴」"
        }
        val hands = HandsService.await(5_000) ?: return "无障碍还没开，我截不了屏"
        val jpeg = withContext(Dispatchers.IO) { runCatching { hands.screenshotJpeg() }.getOrNull() }
            ?: return "截图失败"
        val at = System.currentTimeMillis()
        NotesStore.saveShot(this, at, jpeg)
        var summary = "屏幕截图"
        var times = emptyList<String>()
        val visionKey = Vision.keyFor(this)
        if (visionKey.isNotBlank()) {
            val askPrompt = "请用一句中文（不超过30字）总结这张截图里值得记录的内容；" +
                "再列出截图里出现的时间/日期节点（例如 明天15:00、12月3日），没有就空数组。" +
                "只输出 JSON：{\"summary\":\"...\",\"times\":[\"...\"]}"
            val reply = withContext(Dispatchers.IO) { runCatching { Vision.ask(visionKey, jpeg, askPrompt) }.getOrNull() }
            if (reply != null) {
                val body = reply.substringAfter('{', "")
                val json = if (body.isEmpty()) "" else "{" + body.substringBeforeLast('}') + "}"
                val obj = runCatching { JSONObject(json) }.getOrNull()
                if (obj != null) {
                    summary = obj.optString("summary").ifBlank { summary }
                    val arr = obj.optJSONArray("times")
                    times = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                        arr?.optString(i)?.trim()?.takeIf { it.isNotBlank() }
                    }
                }
            }
        }
        NotesStore.add(this, summary, times, "notes/shots/$at.jpg")
        val timePart = if (times.isNotEmpty()) "，时间节点：" + times.joinToString("、") else ""
        LogBus.log("笔记：" + summary + " | " + times.joinToString(","))
        return "记下了：" + summary + timePart
    }

    /** 念最近的时间轴。 */
    private fun showTimeline(): String {
        val all = NotesStore.all(this)
        if (all.isEmpty()) return "还没有记过东西，说「截屏记录」就会记一条"
        val fmt = java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
        val recent = all.takeLast(5).joinToString("；") { fmt.format(java.util.Date(it.at)) + " " + it.summary }
        return "你一共记了 " + all.size + " 条。最近的是：" + recent
    }

    /**
     * 需要澄清上午/下午的钟点：
     * 只对"开空调 / 预约 / 定时"这类定时动作生效，不会把"现在几点"也拦下来。
     */
    private fun ambiguousHour(cmd: String): Int? {
        if (Regex("上午|早上|早晨|下午|晚上|傍晚|中午|凌晨|夜里|今晚|明早").containsMatchIn(cmd)) return null
        if (!(cmd.contains("空调") || cmd.contains("预约") || cmd.contains("定时"))) return null
        val m = Regex("(\\d{1,2})\\s*点").find(cmd) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        return if (h in 1..12) h else null
    }

    private fun nowText(): String =
        java.text.SimpleDateFormat("yyyy年M月d日 EEEE HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date())

    /** 历史太长会吃掉上下文：保留开头目标和最近 8 步。 */
    private fun compactHistory(h: StringBuilder): String {
        val lines = h.toString().trim().split("\n").filter { it.isNotBlank() }
        if (lines.isEmpty()) return "无"
        if (lines.size <= 10) return lines.joinToString("\n")
        return (lines.take(2) + "……（中间省略 " + (lines.size - 10) + " 步）……" + lines.takeLast(8))
            .joinToString("\n")
    }

    /** 屏幕树按预算裁剪，避免一步就把上下文撑爆。 */
    private fun budgetScreen(screen: String): String {
        val clean = screen.replace(Regex("\n{2,}"), "\n").trim()
        if (clean.length <= 2500) return clean
        return clean.take(1900) + "\n……（中间省略 " + (clean.length - 2400) + " 字）……\n" + clean.takeLast(500)
    }

    /** 识别"和已记录习惯不一致"的变更请求，例如已记高德、却说"打车用微信"。 */
    private fun detectHabitChange(cmd: String): Triple<String, String, String>? {
        val kind = when {
            cmd.contains("打车") -> "打车"
            cmd.contains("空调") -> "空调"
            else -> return null
        }
        val current = habitFor(kind) ?: return null
        val wanted = when (kind) {
            "打车" -> when {
                cmd.contains("微信") || cmd.contains("滴滴") -> "微信"
                cmd.contains("高德") -> "高德"
                else -> return null
            }
            else -> when {
                cmd.contains("美居") -> "美的美居"
                cmd.contains("米家") -> "米家"
                else -> return null
            }
        }
        if (current.contains(wanted) || wanted.contains(current)) return null
        // 只有明确在说"用/改/换成"才算变更，避免把普通指令误判
        if (!(cmd.contains("用") || cmd.contains("改") || cmd.contains("换"))) return null
        return Triple(kind, current, wanted)
    }

    /** 查这类事记住的习惯，例如「空调」→「美的美居」。 */
    private fun habitFor(kind: String): String? =
        MemoryStore.all(this)
            .firstOrNull { it.text.startsWith(HABIT_PREFIX + kind) }
            ?.text?.substringAfter("=")?.trim()
            ?.takeIf { it.isNotBlank() }

    /** 把习惯写进长期记忆：先清掉同类旧条目，否则旧值会一直生效。 */
    private fun saveHabit(kind: String, app: String) {
        MemoryStore.all(this)
            .filter { it.text.startsWith(HABIT_PREFIX + kind) }
            .forEach { MemoryStore.forget(this, it.text) }
        MemoryStore.remember(this, HABIT_PREFIX + kind + " = " + app)
        LogBus.log("记住习惯：" + kind + " -> " + app)
    }

    /** 用户说的应用名 → 包名（没装返回 null）。 */
    private fun appPackageOf(name: String): String? {
        val pkg = when {
            name.contains("美居") || name.contains("美的") -> "com.midea.ai.appliances"
            name.contains("米家") || name.contains("小米") -> "com.xiaomi.smarthome"
            else -> return null
        }
        return if (packageManager.getLaunchIntentForPackage(pkg) != null) pkg else null
    }

    private fun prefs() = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)

    private fun apiKey(): String = prefs().getString("deepseek_key", "").orEmpty()

    private fun speakerEnabled(): Boolean = prefs().getBoolean("speaker_enabled", true)

    private fun endSilenceMs(): Long = (prefs().getFloat("end_silence_sec", 2.5f) * 1000).toLong()

    private fun beep(ack: Boolean = true) {
        if (!speakerEnabled()) return
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tone.startTone(if (ack) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK, 150)
            scope.launch { delay(400); runCatching { tone.release() } }
        }
    }

    /**
     * 收音：16 kHz 单声道。能量检测到人声后开始收集，静音约 [silenceOverride] 毫秒视为说完。
     */
    private var overlay: android.view.View? = null
    private var overlayManager: android.view.WindowManager? = null

    private fun showListeningOverlay() {
        if (!android.provider.Settings.canDrawOverlays(this)) return
        // WindowManager 必须在主线程操作，否则会 "Can't create handler ... Looper.prepare()"
        android.os.Handler(mainLooper).post { runCatching { showListeningOverlayNow() } }
    }

    private fun showListeningOverlayNow() {
        stopListeningOverlayNow()
        val wm = getSystemService(android.view.WindowManager::class.java) ?: return
        val tv = android.widget.TextView(this).apply {
            text = "🎙 正在听…"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            setPadding(56, 30, 56, 30)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 60f
                setColor(0xF20F1419.toInt())
                setStroke(3, 0xFFE2C996.toInt())
            }
        }
        val lp = android.view.WindowManager.LayoutParams(
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT,
        )
        lp.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
        lp.y = 300
        runCatching { wm.addView(tv, lp); overlay = tv; overlayManager = wm }
            .onFailure { LogBus.log("悬浮提示失败：" + it.message) }
    }

    private fun stopListeningOverlay() {
        android.os.Handler(mainLooper).post { runCatching { stopListeningOverlayNow() } }
    }

    private fun stopListeningOverlayNow() {
        runCatching { overlayManager?.removeView(overlay) }
        overlay = null
        overlayManager = null
    }
    private var listenToastJob: kotlinx.coroutines.Job? = null

    /** 倾听期间只显示一个「正在听」悬浮条；不再弹 Toast（两个窗口会叠在一起）。 */
    private fun startListeningIndicator() {
        stopListeningIndicator()
        showListeningOverlay()
    }

    private fun stopListeningIndicator() {
        stopListeningOverlay()
        listenToastJob?.cancel()
        listenToastJob = null
    }

    private suspend fun recordUtterance(
        maxIdleSeconds: Int,
        partial: Boolean = false,
        silenceOverride: Long? = null,
        firstSpeechTimeoutMs: Long = 8_000,
        sensitivity: Double = 2.5,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            (minBuf * 2).coerceAtLeast(4096),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return@withContext null
        }
        val out = ByteArrayOutputStream()
        val buf = ShortArray(1600)
        var speechSeen = false
        var lastSpeechAt = System.currentTimeMillis()
        val startAt = System.currentTimeMillis()
        var noiseFloor = 300.0
        var peakRms = 0.0
        var lastPartialAt = 0L
        val partialBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        val silenceMs = silenceOverride ?: endSilenceMs()
        try {
            rec.startRecording()
            var lastDataAt = System.currentTimeMillis()
            while (System.currentTimeMillis() - startAt < maxIdleSeconds * 1000L) {
                if (abortFlag) break
                if (triggerPending) break
                if (pendingAnswer?.isCompleted == true) break
                if (textQueue.isNotEmpty()) break
                // 非阻塞读：以前用阻塞读，麦克风被别的应用抢走时会永远卡在这里，
                // 表现就是"突然不理人了"。
                val n = rec.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                if (n <= 0) {
                    Thread.sleep(8)
                    // 连续 3 秒一点数据都没有：认为录音通道坏了，直接结束这一轮
                    if (System.currentTimeMillis() - lastDataAt > 3_000) {
                        LogBus.log("录音通道无数据 3 秒，结束这一轮")
                        break
                    }
                    continue
                }
                lastDataAt = System.currentTimeMillis()
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buf[i].toDouble()
                    sum += v * v
                }
                val rms = kotlin.math.sqrt(sum / n)
                if (rms > peakRms) peakRms = rms
                if (!speechSeen && rms < 800) noiseFloor = noiseFloor * 0.95 + rms * 0.05
                // 原来 threshold = 噪声*4（初始约 1200），离得稍远就听不见；改成 2.5 倍并压低下限
                val threshold = (noiseFloor * sensitivity).coerceAtLeast(110.0)
                val isSpeech = rms > threshold
                if (isSpeech) {
                    speechSeen = true
                    lastSpeechAt = System.currentTimeMillis()
                }
                // 一直没人说话就别干等：超过 firstSpeechTimeoutMs 直接结束
                if (!speechSeen && System.currentTimeMillis() - startAt > firstSpeechTimeoutMs) break
                if (speechSeen) {
                    for (i in 0 until n) {
                        val s = buf[i].toInt()
                        out.write(s and 0xFF)
                        out.write((s shr 8) and 0xFF)
                    }
                    if (partial && System.currentTimeMillis() - lastPartialAt > 600 &&
                        partialBusy.compareAndSet(false, true)
                    ) {
                        lastPartialAt = System.currentTimeMillis()
                        // 只取最近 8 秒：整段重识别太慢，滚动窗口才像"边说边出字"
                        val snapshot = out.toByteArray()
                        val windowBytes = 8 * 16_000 * 2
                        val from = (snapshot.size - windowBytes).coerceAtLeast(0)
                        val window = snapshot.copyOfRange(from, snapshot.size)
                        scope.launch(Dispatchers.Default) {
                            try {
                                val t = LocalAsr.transcribe(wav(window))
                                if (!t.isNullOrBlank()) StateBus.partialText = t
                            } finally {
                                partialBusy.set(false)
                            }
                        }
                    }
                    if (!isSpeech && System.currentTimeMillis() - lastSpeechAt > silenceMs) break
                    if (System.currentTimeMillis() - startAt > 60_000) break
                }
            }
        } catch (e: Exception) {
            return@withContext null
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        val pcm = out.toByteArray()
        if (speechSeen) LogBus.log("录音电平 peak=" + peakRms.toInt() + " 长度=" + (pcm.size / 32000.0) + "s")
        if (!speechSeen || pcm.size < 16000) return@withContext null
        wav(pcm)
    }

    /** 取本机 IPv4（调试用，写进日志方便定位）。 */
    private fun localIp(): String {
        return try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address }
                ?.hostAddress ?: "未知"
        } catch (t: Throwable) {
            "未知"
        }
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val rate = 16_000
        val byteRate = rate * 2
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(rate)
        header.putInt(byteRate)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        val out = ByteArrayOutputStream()
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
    }

    private fun updateNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, build())
        }
    }

    private fun build(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "语音管家", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
        }
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stateText = when (LocalAsr.state) {
            "ready" -> "说「小悉」唤醒"
            "failed" -> "识别模型加载失败：" + (LocalAsr.lastError ?: "未知")
            else -> "识别模型加载中，请稍候"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("悉 · 语音管家")
            .setContentText(stateText)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }

    companion object {
        /** 当前服务实例：让 submitText 这类静态入口能把文字直接交给「等回答」的追问。 */
        @Volatile
        var instance: AgentService? = null

        private const val CHANNEL = "voice_agent"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "io.github.jakeranch.voiceagent.STOP"
        private const val MAX_STEPS = 20

        /** done 之后最多核验几次；核验不过就打回循环继续做。 */
        private const val MAX_VERIFY_TRIES = 2

        /** 长期记忆里"习惯"条目的前缀。 */
        private const val HABIT_PREFIX = "[习惯] "

        /** 最多自动退回几步（点错时按返回纠错）。 */
        private const val MAX_ROLLBACKS = 3

        val WAKE_WORDS = listOf("小悉小悉", "小心小溪", "小西小西", "小希小希", "小溪小溪", "小悉")

        /** 等着确认的那条记忆（语音说"是"或点屏幕都可以）。 */
        @Volatile
        var pendingMemoryText: String? = null

        /** 屏幕上点「是」：确认记住。 */
        fun confirmMemory(ctx: Context) {
            val t = pendingMemoryText ?: StateBus.pendingMemory
            if (t.isBlank()) return
            MemoryStore.remember(ctx, t)
            pendingMemoryText = null
            StateBus.pendingMemory = ""
            ChatBus.agent("已记住：" + t)
            LogBus.log("屏幕确认记住：" + t)
        }

        /** 屏幕上点「不用」。 */
        fun dismissMemory() {
            pendingMemoryText = null
            StateBus.pendingMemory = ""
            LogBus.log("屏幕取消记忆")
        }

        /** 耳机键 / 悬浮球 / 广播触发：跳过唤醒词，直接听指令。 */
        @Volatile
        var triggerPending: Boolean = false
            private set

        fun requestTrigger() {
            triggerPending = true
        }

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var lastStartError: String? = null

        @Volatile
        var abortRequested: Boolean = false

        fun abort() {
            abortRequested = true
        }

        private val textQueue = ConcurrentLinkedQueue<String>()

        fun submitText(text: String) {
            if (text.isBlank()) return
            // 正在等追问回答：文字直接当答案，不进队列（否则要等主循环、还会被当新指令再跑一遍）
            if (instance?.tryAnswerPending(text) == true) return
            // 气泡由 handleCommand 统一加，这里再加会显示两遍
            textQueue.add(text)
        }

        fun start(context: Context) {
            val intent = Intent(context, AgentService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                lastStartError = e.message ?: e.javaClass.simpleName
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentService::class.java))
        }
    }
}
