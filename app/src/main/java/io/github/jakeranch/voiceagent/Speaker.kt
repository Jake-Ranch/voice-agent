package io.github.jakeranch.voiceagent

import android.content.Context
import android.media.MediaPlayer
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

/**
 * 朗读：全程只用一种音色——内置的本地 VITS 女声模型
 * （vits-zh-hf-fanchen-C，16kHz，187 个说话人，默认 sid=4「知性女声」）。
 * 加载或合成失败就重试，**绝不回退系统 TTS**（系统音色就是之前被嫌弃的机械音）。
 */
class Speaker(context: Context) {

    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    var speaking: Boolean = false
        internal set

    /** 本地女声是否可用。 */
    @Volatile
    private var localReady = false

    @Volatile
    private var loading = false

    private var localTts: OfflineTts? = null
    private var localRate = 16_000

    /** 本地女声还没就绪时，先把要读的话存下来，等加载好了再读。 */
    @Volatile
    private var pendingSpeak: String? = null

    init {
        loadLocalVoice()
    }

    companion object {
        /** vits-zh-hf-fanchen-C.onnx 的字节数：用来判断内置模型是否已正确解压（装过 melo 的要覆盖掉）。 */
        private const val MODEL_BYTES = 121_266_652L
        private const val DEFAULT_SID = 4
        private const val MAX_ATTEMPTS = 8
    }

    // ───────────── 本地女声（唯一音色） ─────────────

    /** 首次启动把 APK 内置的 VITS 女声模型解压到 files/tts2，之后直接用。 */
    private fun ensureBundledModel(): File {
        val dir = File(appContext.filesDir, "tts2")
        val model = File(dir, "model.onnx")
        if (model.exists() && model.length() == MODEL_BYTES &&
            File(dir, "tokens.txt").exists() && File(dir, "lexicon.txt").exists()
        ) return dir
        runCatching {
            dir.deleteRecursively()
            dir.mkdirs()
            listOf("model.onnx", "tokens.txt", "lexicon.txt").forEach { name ->
                appContext.assets.open("tts2/" + name).use { ins ->
                    File(dir, name).outputStream().use { ins.copyTo(it, 1 shl 16) }
                }
            }
            copyAssetTree("tts2/dict", File(dir, "dict"))
            LogBus.log("内置语音模型已解压（fanchen 女声）")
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

    /** 加载本地女声；失败就隔一会儿重试（最多 8 次），不回退任何其他音色。 */
    private fun loadLocalVoice(startAttempt: Int = 1) {
        if (loading || localReady) return
        loading = true
        Thread({
            var attempt = startAttempt
            try {
                while (!localReady && attempt <= MAX_ATTEMPTS) {
                    try {
                        val dir = ensureBundledModel()
                        val model = File(dir, "model.onnx")
                        val tokens = File(dir, "tokens.txt")
                        val lexicon = File(dir, "lexicon.txt")
                        if (!model.exists() || model.length() != MODEL_BYTES || !tokens.exists() || !lexicon.exists()) {
                            throw IllegalStateException("模型不完整（model=" + model.length() + "字节）")
                        }
                        val cfg = OfflineTtsConfig(
                            model = OfflineTtsModelConfig(
                                vits = OfflineTtsVitsModelConfig(
                                    model = model.absolutePath,
                                    lexicon = lexicon.absolutePath,
                                    tokens = tokens.absolutePath,
                                    dataDir = "",
                                    dictDir = File(dir, "dict").absolutePath,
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
                        LogBus.log("本地女声就绪：" + localRate + "Hz，说话人数=" + t.numSpeakers() + "，sid=" + sid())
                        // 加载期间排队的那句话现在补读
                        val pending = pendingSpeak
                        pendingSpeak = null
                        if (pending != null) speak(pending)
                        return@Thread
                    } catch (e: Throwable) {
                        attempt++
                        LogBus.log("本地女声加载失败（第 " + (attempt - 1) + " 次）：" + (e.message ?: e.javaClass.simpleName))
                        if (attempt <= MAX_ATTEMPTS) Thread.sleep(1_500L * attempt)
                    }
                }
                if (!localReady) LogBus.log("本地女声连续 " + MAX_ATTEMPTS + " 次加载失败，下次说话时再重试")
            } finally {
                loading = false
            }
        }, "local-tts").apply { isDaemon = true; start() }
        // 加载线程里如果发现待读的话，会在这里补读
    }

    /** 说话人编号（fanchen 有 187 个说话人，默认 4 号：最沉稳的女声）。 */
    private fun sid(): Int {
        val want = appContext.getSharedPreferences(MainActivity.PREFS, 0).getInt("tts_sid", DEFAULT_SID)
        val n = runCatching { localTts?.numSpeakers() }.getOrNull() ?: 1
        return if (n > 1) want.coerceIn(0, n - 1) else 0
    }

    /** 调试用：把一句合成到 files/vtest_<sid>.wav。 */
    fun testVoice(id: Int, text: String = "大家好，我是小悉。今天天气不错，有什么可以帮你的吗？") {
        Thread({
            try {
                val t = localTts ?: run { LogBus.log("试音失败：本地音色未就绪"); return@Thread }
                val audio = t.generate(text, id, 1.0f) ?: return@Thread
                val f = File(appContext.filesDir, "vtest_" + id + ".wav")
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
            LogBus.log("本地朗读异常：" + (e.message ?: e.javaClass.simpleName))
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

    /** 朗读一句话：只用本地女声；没就绪就重试加载并把这句排队，加载/合成失败再重试。 */
    fun speak(text: String) {
        if (text.isBlank()) return
        // 品牌名先按正确读音改写（「美的」念 měi dì，不是 měi de）
        val text = Brands.forSpeech(text)
        val enabled = appContext.getSharedPreferences(MainActivity.PREFS, 0)
            .getBoolean("speaker_enabled", true)
        if (!enabled) return
        if (!localReady) {
            LogBus.log("本地女声未就绪：重试加载并排队这句话")
            pendingSpeak = text
            loadLocalVoice()
            // 加载成功后由加载线程补读（见 loadLocalVoice 末尾）
            if (localReady) {
                val p = pendingSpeak
                pendingSpeak = null
                if (p != null && speakLocal(p)) return
            }
            return
        }
        if (speakLocal(text)) return
        // 合成/播放偶尔失败：重试一次，仍失败就如实记日志（绝不换音色）
        LogBus.log("本地朗读失败，重试一次")
        Thread.sleep(250)
        if (speakLocal(text)) return
        pendingSpeak = text
        LogBus.log("本地朗读两次都失败，已排队等下次可用再试")
    }

    suspend fun awaitIdle(timeoutMs: Long = 6_000) {
        val end = System.currentTimeMillis() + timeoutMs
        Thread.sleep(150)
        while (speaking && System.currentTimeMillis() < end) Thread.sleep(80)
    }

    /** 立刻闭嘴（被打断时用）。 */
    fun stop() {
        speaking = false
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }

    fun shutdown() {
        stop()
        runCatching { localTts?.release() }
        localTts = null
        localReady = false
        isReady = false
    }
}
