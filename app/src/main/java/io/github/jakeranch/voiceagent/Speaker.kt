package io.github.jakeranch.voiceagent

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.Locale

/**
 * 朗读：优先用**本地 sherpa-onnx 女声模型**（音色稳定、离线、可挑女声），
 * 模型没装或加载失败时自动退回系统 TTS（小米自带引擎）。
 */
class Speaker(context: Context) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    private var engineIndex = 0
    private var player: MediaPlayer? = null

    private val engines = listOf(
        null,
        "com.xiaomi.mibrain.speech",
        "com.google.android.tts",
    )

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var speaking: Boolean = false
        internal set

    /** 本地女声是否可用。 */
    @Volatile
    private var localReady = false

    private var localTts: OfflineTts? = null
    private var localRate = 22_050

    init {
        create()
        loadLocalVoice()
    }

    // ───────────── 本地女声 ─────────────

    /** 首次启动把 APK 内置的 melo 模型解压到 files/tts2，之后直接用。 */
    private fun ensureBundledModel(): File {
        val dir = File(appContext.filesDir, "tts2")
        val model = File(dir, "model.onnx")
        if (model.exists() && model.length() > 100L * 1024 * 1024) return dir
        runCatching {
            dir.mkdirs()
            listOf("model.onnx", "tokens.txt", "lexicon.txt").forEach { name ->
                appContext.assets.open("tts2/" + name).use { ins ->
                    File(dir, name).outputStream().use { ins.copyTo(it, 1 shl 16) }
                }
            }
            copyAssetTree("tts2/dict", File(dir, "dict"))
            LogBus.log("内置语音模型已解压")
        }.onFailure { LogBus.log("解压模型失败：" + it.message) }
        return dir
    }

    /** 递归拷贝 assets 子目录（dict 下面还有 pos_dict 之类的子文件夹）。 */
    private fun copyAssetTree(assetPath: String, outDir: File) {
        val children = appContext.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            runCatching {
                outDir.parentFile?.mkdirs()
                appContext.assets.open(assetPath).use { ins ->
                    outDir.outputStream().use { ins.copyTo(it, 1 shl 16) }
                }
            }
            return
        }
        outDir.mkdirs()
        children.forEach { name -> copyAssetTree(assetPath + "/" + name, File(outDir, name)) }
    }

    private fun loadLocalVoice() {
        Thread({
            try {
                // 优先新模型（melo，音质更好），没有再退回旧的 fanchen
        var dir = ensureBundledModel()
                if (!File(dir, "model.onnx").exists()) dir = File(appContext.filesDir, "tts")
                val model = File(dir, "model.onnx")
                val tokens = File(dir, "tokens.txt")
                if (!model.exists() || !tokens.exists()) {
                    LogBus.log("本地女声未安装（缺 model.onnx / tokens.txt），先用系统音色")
                    return@Thread
                }
                val lexicon = File(dir, "lexicon.txt").takeIf { it.exists() }?.absolutePath.orEmpty()
                val dict = File(dir, "dict").takeIf { it.exists() }?.absolutePath.orEmpty()
                val cfg = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = model.absolutePath,
                            lexicon = lexicon,
                            tokens = tokens.absolutePath,
                            dataDir = "",
                            dictDir = dict,
                            noiseScale = 0.667f,
                            noiseScaleW = 0.8f,
                            lengthScale = 0.95f,
                        ),
                        numThreads = 2,
                        debug = false,
                        provider = "cpu",
                    ),
                    maxNumSentences = 1,
                )
                // 用绝对路径读模型时，assetManager 必须是 null，否则 sherpa 会按 assets 方式打开而失败
                val t = OfflineTts(null, cfg)
                localTts = t
                localRate = t.sampleRate()
                localReady = true
                isReady = true
                LogBus.log("本地女声就绪：" + localRate + "Hz，说话人数=" + t.numSpeakers())
            } catch (e: Throwable) {
                LogBus.log("本地女声加载失败：" + (e.message ?: e.javaClass.simpleName) + "，用系统音色")
            }
        }, "local-tts").apply { isDaemon = true }.start()
    }

    /** 说话人编号（多说话人模型里挑一个女声，可在设置里改）。 */
    private fun sid(): Int = appContext.getSharedPreferences(MainActivity.PREFS, 0)
        // 默认 4 号：实测基频约 225Hz，是这批音色里最沉稳的女声（0 号 258Hz 偏年轻）
        .getInt("tts_sid", 4).coerceAtLeast(0)

    /** 调试用：把一句话合成到 files/vtest_<sid>.wav，便于在电脑上分析音色。 */
    fun testVoice(id: Int, text: String = "大家好，我是小悉。今天天气不错，有什么可以帮你的吗？") {
        Thread({
            try {
                val t = localTts ?: run { LogBus.log("试音失败：本地音色未就绪"); return@Thread }
                val audio = t.generate(text, id, 1.0f) ?: return@Thread
                val f = java.io.File(appContext.filesDir, "vtest_" + id + ".wav")
                writeWav(f, audio.samples, audio.sampleRate)
                LogBus.log("试音完成 sid=" + id + " → " + f.absolutePath + " (" + audio.samples.size + " 采样)")
            } catch (e: Throwable) {
                LogBus.log("试音异常：" + (e.message ?: ""))
            }
        }, "tts-test").start()
    }

    private fun speakLocal(text: String): Boolean {
        val t = localTts ?: return false
        return try {
            LogBus.log("本地朗读 sid=" + sid() + "：" + text.take(14))
            val audio = t.generate(text, sid(), 0.95f)
            val samples = audio?.samples ?: return false
            if (samples.isEmpty()) return false
            val file = File(appContext.cacheDir, "say.wav")
            val rate = audio.sampleRate
            writeWav(file, samples, rate)
            speaking = true
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    speaking = false
                    it.release()
                    player = null
                }
                setOnErrorListener { mp, _, _ ->
                    speaking = false
                    mp.release()
                    player = null
                    true
                }
                prepare()
                start()
            }
            true
        } catch (e: Throwable) {
            LogBus.log("本地朗读失败：" + (e.message ?: "") + "，改用系统音色")
            speaking = false
            false
        }
    }

    private fun writeWav(file: File, samples: FloatArray, rate: Int) {
        val pcm = ByteArray(samples.size * 2)
        var i = 0
        for (s in samples) {
            val v = (s.coerceIn(-1f, 1f) * 32767).toInt()
            pcm[i++] = (v and 0xFF).toByte()
            pcm[i++] = ((v shr 8) and 0xFF).toByte()
        }
        file.outputStream().use { out ->
            val dataLen = pcm.size
            fun le32(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())
            fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
            out.write("RIFF".toByteArray())
            out.write(le32(36 + dataLen))
            out.write("WAVEfmt ".toByteArray())
            out.write(le32(16))
            out.write(le16(1))
            out.write(le16(1))
            out.write(le32(rate))
            out.write(le32(rate * 2))
            out.write(le16(2))
            out.write(le16(16))
            out.write("data".toByteArray())
            out.write(le32(dataLen))
            out.write(pcm)
        }
    }

    // ───────────── 系统 TTS（兜底） ─────────────

    private fun create() {
        runCatching {
            val name = engines.getOrNull(engineIndex)
            tts = if (name == null) TextToSpeech(appContext, this) else TextToSpeech(appContext, this, name)
        }.onFailure { LogBus.log("TTS 创建失败：" + it.message) }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val t = tts ?: return
            val lang = t.setLanguage(Locale.CHINESE)
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                LogBus.log("TTS 引擎不支持中文：" + (engines[engineIndex] ?: "默认"))
                nextEngine()
                return
            }
            runCatching {
                val all = t.voices?.toList().orEmpty()
                val zh = all.filter { it.locale.language == "zh" }
                LogBus.log("中文音色 " + zh.size + " 个：" + zh.joinToString(", ") { it.name }.take(300))
                val keys = listOf("female", "女", "xiaoyan", "xiaoxiao", "huihui", "yating", "meijia")
                val pick = zh.firstOrNull { v -> keys.any { k -> v.name.lowercase().contains(k) } }
                    ?: zh.firstOrNull { !it.isNetworkConnectionRequired }
                if (pick != null) t.voice = pick
            }
            t.setPitch(1.0f)
            t.setSpeechRate(1.12f)
            t.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { speaking = true }
                override fun onDone(utteranceId: String?) {
                    val f = pendingFile
                    if (utteranceId != null && utteranceId.startsWith("u_") && f != null && f.exists()) {
                        playFile(f)
                    } else {
                        speaking = false
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { speaking = false }
            })
            if (!localReady) isReady = true
            LogBus.log("朗读引擎就绪：" + (engines[engineIndex] ?: "默认"))
        } else {
            LogBus.log("朗读引擎初始化失败（状态码 " + status + "）")
            nextEngine()
        }
    }

    private fun nextEngine() {
        runCatching { tts?.shutdown() }
        tts = null
        if (engineIndex >= engines.lastIndex) {
            ChatBus.agent("未检测到中文语音引擎，回复可能没有声音")
            return
        }
        engineIndex++
        create()
    }

    /** 朗读一句话：优先本地女声，失败退回系统。 */
    fun speak(text: String) {
        if (text.isBlank()) return
        // 品牌名先按正确读音改写（「美的」念 měi dì，不是 měi de）
        val text = Brands.forSpeech(text)
        val enabled = appContext.getSharedPreferences(MainActivity.PREFS, 0)
            .getBoolean("speaker_enabled", true)
        if (!enabled) return
        // 统一走系统 TTS：本地离线女声只在部分句子成功，会导致同一轮里两种音色。
        // 需要恢复本地女声时把 use_local_tts 打开即可（下面这行是唯一的开关点）。
        val useLocal = appContext.getSharedPreferences(MainActivity.PREFS, 0)
            .getBoolean("use_local_tts", false)
        if (useLocal && localReady && speakLocal(text)) return
        LogBus.log("朗读走系统 TTS（本地女声=" + useLocal + "）")
        val t = tts
        if (!isReady || t == null) {
            LogBus.log("没声音（TTS 未就绪）：" + text)
            return
        }
        // 先合成到文件，再用 MediaPlayer 播放并挂 LoudnessEnhancer 放大音量
        val seq = System.currentTimeMillis()
        val out = File(appContext.cacheDir, "tts_$seq.wav")
        pendingFile = out
        val params = android.os.Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val useFile = appContext.getSharedPreferences(MainActivity.PREFS, 0).getBoolean("tts_file", false)
        val queued = if (useFile) runCatching { t.synthesizeToFile(text, params, out, "u_$seq") }.getOrDefault(-1) else -1
        if (queued == TextToSpeech.SUCCESS) return
        speaking = true
        // 一句一句送进去：第一句立刻出声，后面的边说边排队，不再等整段合成
        val parts = text.split(Regex("(?<=[。！？!?；;\n])"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) {
            t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "voice_agent_tts")
        } else {
            parts.forEachIndexed { i, part ->
                val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                t.speak(part, mode, null, "voice_agent_tts_$i")
            }
        }
    }

    suspend fun awaitIdle(timeoutMs: Long = 6_000) {
        val end = System.currentTimeMillis() + timeoutMs
        Thread.sleep(150)
        while (speaking && System.currentTimeMillis() < end) Thread.sleep(80)
    }

    @Volatile
    private var pendingFile: File? = null

    /** 播放合成好的 wav，并挂 LoudnessEnhancer 把音量顶上去。 */
    private fun playFile(f: File) {
        runCatching {
            player?.release()
            val mp = MediaPlayer()
            mp.setDataSource(f.absolutePath)
            val session = mp.audioSessionId
            val enhancer = android.media.audiofx.LoudnessEnhancer(session)
            enhancer.setTargetGain(0)     // 不加任何增益，保留原始波形
            enhancer.enabled = false
            mp.setOnCompletionListener {
                speaking = false
                runCatching { enhancer.release() }
                it.release()
                player = null
            }
            mp.prepare()
            speaking = true
            mp.start()
            player = mp
        }.onFailure {
            LogBus.log("播放失败：" + it.message)
            speaking = false
        }
    }

    /** 立刻闭嘴（被打断时用）。 */
    fun stop() {
        speaking = false
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        runCatching { localTts?.release() }
        localTts = null
        isReady = false
    }
}