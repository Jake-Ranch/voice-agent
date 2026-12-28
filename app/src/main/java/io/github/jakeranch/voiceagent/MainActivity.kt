package io.github.jakeranch.voiceagent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * 主界面：
 * 顶栏：状态圆点 + 扬声器开关 / 日志 / 设置（齿轮）；
 * 中部：微信风聊天气泡（我方绿泡在右，管家灰白泡在左）；
 * 底部：语音/键盘输入切换 + 文本框。
 */
class MainActivity : Activity() {

    private var setupDialog: AlertDialog? = null
    private var setupShownFor: String = ""
    /** 一键配置进行中：别让 onResume 反复弹窗打断自动点击。 */
    @Volatile private var wizardRunning = false
    /** 只能手动开无障碍：开了之后回到界面自动继续。 */
    @Volatile private var wizardPending = false

    /** 每次回到界面都自检一次：缺权限就弹窗并带去设置页，不让用户用着用着才发现。 */
    override fun onResume() {
        super.onResume()
        if (wizardPending && SetupWizard.a11yEnabled(this) && !wizardRunning) {
            wizardPending = false
            handler.postDelayed({ runWizard() }, 800)
            return
        }
        handler.postDelayed({ checkSetup() }, 600)
    }

    private fun checkSetup() {
        if (isFinishing || wizardRunning) return
        val items = SetupWizard.status(this)
        val missing = items.filter { !it.ok }
        if (missing.isEmpty()) {
            setupDialog?.dismiss()
            setupDialog = null
            setupShownFor = ""
            return
        }
        val signature = missing.joinToString("|") { it.id }
        if (setupDialog?.isShowing == true && signature == setupShownFor) return
        setupDialog?.dismiss()
        setupShownFor = signature
        val lines = items.joinToString("\n") { item ->
            (if (item.ok) "✅ " else "❌ ") + item.name +
                if (!item.ok && item.manual) "（系统只允许手动开这一次）" else ""
        }
        val a11yMissing = missing.any { it.id == "a11y" }
        val builder = AlertDialog.Builder(this)
            .setTitle("权限配置（还差 " + missing.size + " 项）")
            .setMessage(
                lines + "\n\n" +
                    if (a11yMissing) {
                        "点「一键自动配置」：我先带你去开无障碍（这一项系统不让 App 代点）。开完回来，" +
                            "授权弹窗、输入法、悬浮窗、电池白名单我全自动点掉；每一步的坐标和顺序都记进 " +
                            "files/setup_steps.jsonl。"
                    } else {
                        "点「一键自动配置」：剩下的系统弹窗和设置页我自动点；" +
                            "每一步的坐标和顺序都记进 files/setup_steps.jsonl。"
                    },
            )
            .setNegativeButton("稍后", null)
            .setNeutralButton("查看记录") { _, _ -> showSetupRecord() }
            .setOnDismissListener { setupDialog = null }
        builder.setPositiveButton("一键自动配置") { _, _ -> runWizard() }
        setupDialog = builder.show()
    }

    private fun showSetupRecord() {
        AlertDialog.Builder(this)
            .setTitle("自动点击记录（坐标/顺序）")
            .setMessage(SetupWizard.recordText(this))
            .setPositiveButton("知道了", null)
            .show()
    }

    /**
     * 一键配置：用户点一次之后，能自动的全自动点。
     * 无障碍本身必须手动开（系统安全限制），开完回来自动继续。
     */
    private fun runWizard() {
        if (wizardRunning) return
        if (!SetupWizard.a11yEnabled(this)) {
            wizardPending = true
            Toast.makeText(this, "先开一次无障碍，开完回来我继续自动配置", Toast.LENGTH_LONG).show()
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            return
        }
        wizardRunning = true
        setupDialog?.dismiss()
        SetupWizard.clear(this)
        val need = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, "android.permission.POST_NOTIFICATIONS",
            ) != PackageManager.PERMISSION_GRANTED
        ) need.add("android.permission.POST_NOTIFICATIONS")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.CAMERA)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.READ_CALENDAR)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.WRITE_CALENDAR)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT <= 28 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)

        if (need.isEmpty()) {
            continueAuto()
            return
        }
        // 弹出系统授权框，同时在后台用无障碍把「允许」点掉
        ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_PERMS)
        Thread {
            val ok = SetupWizard.confirmPermissionDialogs(this@MainActivity, 30_000)
            runOnUiThread {
                if (!ok) {
                    wizardRunning = false
                    Toast.makeText(this@MainActivity, "还有权限没给：允许后我再试一次", Toast.LENGTH_LONG).show()
                    setupShownFor = ""
                    checkSetup()
                } else {
                    continueAuto()
                }
            }
        }.start()
    }

    private fun continueAuto() {
        Thread {
            val msg = kotlinx.coroutines.runBlocking {
                SetupWizard.runAuto(this@MainActivity) { step ->
                    runOnUiThread { Toast.makeText(this@MainActivity, step, Toast.LENGTH_SHORT).show() }
                }
            }
            runOnUiThread {
                wizardRunning = false
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                StateBus.set(StateBus.State.IDLE)
                setupShownFor = ""
                checkSetup()
            }
        }.start()
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var dot: View
    private lateinit var stateText: TextView
    private lateinit var abortBtn: TextView
    private lateinit var speakerBtn: TextView
    private lateinit var brainEndpointInput: android.widget.EditText
    private lateinit var visionKeyInput: android.widget.EditText
    private lateinit var brainModelInput: android.widget.EditText
    private lateinit var visionEndpointInput: android.widget.EditText
    private lateinit var visionModelInput: android.widget.EditText
    private lateinit var visionThinkingBox: android.widget.CheckBox
    private lateinit var wakeInput: android.widget.EditText
    private lateinit var chatContainer: LinearLayout
    private lateinit var liveText: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var logScroll: ScrollView
    private lateinit var logPanel: TextView
    private lateinit var scrim: View
    private lateinit var silLabel: TextView
    private lateinit var keyInput: EditText
    private lateinit var inputToggle: TextView
    private lateinit var textInput: EditText
    private lateinit var inputRow: LinearLayout
    private var keyboardMode = false
    private var lastChatCount = -1
    private var lastHeardShown = ""

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT -> {
                val ok = MemoryStore.exportTo(this, uri)
                LogBus.log(if (ok) "记忆已导出" else "记忆导出失败")
                Toast.makeText(this, if (ok) "记忆已导出到文件" else "导出失败", Toast.LENGTH_SHORT).show()
            }
            REQ_IMPORT -> {
                val ok = MemoryStore.importFrom(this, uri)
                LogBus.log(if (ok) "记忆已导入" else "记忆导入失败")
                Toast.makeText(this, if (ok) "记忆已导入" else "导入失败", Toast.LENGTH_SHORT).show()
                refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 测试期：首次启动把内置密钥写进设置，免去手工填写
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).let { p ->
            if (p.getString("deepseek_key", "").isNullOrBlank()) {
                p.edit().putString("deepseek_key", BuildConfig.DEEPSEEK_KEY).apply()
            }
            // 旧的智谱 zhipu_key 已弃用（视觉改用 DeepSeek V4.1 Flash），清掉遗留
            if (p.contains("zhipu_key")) p.edit().remove("zhipu_key").apply()
        }
        Vision.applyPrefs(applicationContext)

        val need = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.CAMERA)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.WRITE_CALENDAR)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.READ_CALENDAR)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT <= 28 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (need.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, need.toTypedArray(), REQ_PERMS)
        }

        val pad = (14 * resources.displayMetrics.density).toInt()
        // 根容器：FrameLayout，支持左侧滑出抽屉
        val root = android.widget.FrameLayout(this)
        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(237, 237, 237))
        }
        root.addView(
            main,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // ── 顶栏 ──
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            setBackgroundColor(Color.WHITE)
        }
        dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams((16 * resources.displayMetrics.density).toInt(), (16 * resources.displayMetrics.density).toInt())
        }
        top.addView(dot)
        stateText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.BLACK)
            setPadding(pad / 2, 0, 0, 0)
        }
        top.addView(stateText)
        abortBtn = TextView(this).apply {
            text = "✋终止"
            textSize = 15f
            setTextColor(Color.RED)
            setPadding(pad / 2, 0, 0, 0)
            visibility = View.GONE
            setOnClickListener {
                AgentService.abort()
                LogBus.log("已请求终止")
                refresh()
            }
        }
        top.addView(abortBtn)
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        top.addView(spacer)
        speakerBtn = navIcon("🔊")
        top.addView(speakerBtn)
        top.addView(navIcon("📋") { logScroll.visibility = if (logScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        // 时间轴快捷入口：齿轮左边并排；点一下顺手把"自动记录"打开再进去
        top.addView(navIcon("🕘") {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("timeline_enabled", true).apply()
            startActivity(Intent(this@MainActivity, TimelineActivity::class.java))
        }.apply { contentDescription = "时间轴" })
        // 示教动作列表：和时间轴图标并排
        top.addView(navIcon("🎓") {
            startActivity(Intent(this@MainActivity, TeachActivity::class.java))
        }.apply { contentDescription = "示教动作" })
        top.addView(navIcon("⚙️") { openSettings() })
        main.addView(top)


        // ── 设置抽屉（左侧滑出，内容可滚动；点外面空白收起）──
        val panelWidth = (resources.displayMetrics.widthPixels * 0.8f).toInt()
        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            layoutParams = android.widget.FrameLayout.LayoutParams(
                panelWidth,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START,
            )
            translationX = -panelWidth.toFloat()
            visibility = View.GONE
        }
        val settingsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 3, pad, pad)
        }
        settingsPanel.addView(
            ScrollView(this).apply {
                addView(settingsContent)
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                )
            },
        )
        settingsContent.addView(TextView(this).apply {
            text = "DeepSeek API Key（只存本机）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        keyInput = EditText(this).apply {
            setText(getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("deepseek_key", ""))
            setTextColor(Color.BLACK)
        }
        settingsPanel.addView(keyInput)
        settingsPanel.addView(Button(this).apply {
            text = "保存 key 并开启语音管家"
            setOnClickListener { saveAndStart() }
        })
        settingsContent.addView(Button(this).apply {
            text = "停止语音管家"
            setOnClickListener {
                AgentService.stop(this@MainActivity)
                refresh()
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "一键配置权限（自动点击 + 坐标记录）"
            setOnClickListener {
                runWizard()
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "允许悬浮球（点一下直接说话）"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                } else {
                    AgentService.start(this@MainActivity)
                    Toast.makeText(this@MainActivity, "悬浮球已开启：点一下就能直接说话", Toast.LENGTH_SHORT).show()
                }
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "启用打字通道（一次性，解决高德输入）"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
        })

        // ── 视觉模型（看图决策）──
        settingsContent.addView(TextView(this).apply {
            text = "视觉模型 API Key（留空=用大脑的 key）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        visionKeyInput = EditText(this).apply {
            hint = "留空默认用大脑 key"
            setText(getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("vision_key", ""))
            setTextColor(Color.BLACK)
        }
        settingsContent.addView(visionKeyInput)
        settingsContent.addView(TextView(this).apply {
            text = "视觉模型名（默认 deepseek-flash = DeepSeek V4.1 Flash）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        visionModelInput = EditText(this).apply {
            setText(
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("vision_model", Vision.DEFAULT_MODEL),
            )
            setTextColor(Color.BLACK)
        }
        settingsContent.addView(visionModelInput)
        settingsContent.addView(TextView(this).apply {
            text = "视觉接口地址（OpenAI 兼容）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        visionEndpointInput = EditText(this).apply {
            setText(
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("vision_endpoint", "https://api.deepseek.com/chat/completions"),
            )
            setTextColor(Color.BLACK)
        }
        settingsContent.addView(visionEndpointInput)
        visionThinkingBox = android.widget.CheckBox(this).apply {
            text = "视觉模型思考模式（更准但更慢；默认关）"
            isChecked = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("vision_thinking", false)
        }
        settingsContent.addView(visionThinkingBox)

        // ── 大脑模型（默认 DeepSeek，可换任何 OpenAI 兼容服务）──
        settingsContent.addView(TextView(this).apply {
            text = "大脑模型名（默认 deepseek-chat）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        brainModelInput = EditText(this).apply {
            setText(
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("brain_model", "deepseek-chat"),
            )
            setTextColor(Color.BLACK)
        }
        settingsContent.addView(brainModelInput)
        settingsContent.addView(TextView(this).apply {
            text = "大脑接口地址（OpenAI 兼容）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        brainEndpointInput = EditText(this).apply {
            setText(
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("brain_endpoint", "https://api.deepseek.com/chat/completions"),
            )
            setTextColor(Color.BLACK)
        }
        settingsContent.addView(brainEndpointInput)

        // ── 长期记忆（本地文件，可导出/导入）──
        settingsContent.addView(TextView(this).apply {
            text = "长期记忆（存本地文件；卸载重装后可从文件导入找回）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        val memInfo = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.GRAY)
            text = "当前档案：" + MemoryStore.current(this@MainActivity) +
                " · " + MemoryStore.all(this@MainActivity).size + " 条"
        }
        settingsContent.addView(memInfo)
        val ballOn = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("floating_ball", false)
        settingsContent.addView(Button(this).apply {
            text = if (ballOn) "悬浮球：开（点一下即可说话）" else "悬浮球：关"
            setOnClickListener {
                val cur = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("floating_ball", false)
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean("floating_ball", !cur).apply()
                AgentService.start(this@MainActivity)
                refresh()
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "打开时间轴（截屏笔记）"
            setOnClickListener { startActivity(Intent(this@MainActivity, TimelineActivity::class.java)) }
        })
        settingsContent.addView(Button(this).apply {
            text = "示教动作（说「学我做」）"
            setOnClickListener { startActivity(Intent(this@MainActivity, TeachActivity::class.java)) }
        })
        settingsContent.addView(android.widget.Switch(this).apply {
            text = "自动记录时间轴（截屏 / 拍照）"
            textSize = 14f
            setPadding(0, pad, 0, 0)
            isChecked = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("timeline_enabled", true)
            setOnCheckedChangeListener { _, checked ->
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean("timeline_enabled", checked).apply()
                LogBus.log("时间轴记录：" + if (checked) "开" else "关")
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "导出记忆到文件"
            setOnClickListener {
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(
                        Intent.EXTRA_TITLE,
                        "小悉记忆-" + MemoryStore.current(this@MainActivity) + ".json",
                    )
                }
                runCatching { startActivityForResult(i, REQ_EXPORT) }
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "从文件导入记忆（重新装回来用这个）"
            setOnClickListener {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                }
                runCatching { startActivityForResult(i, REQ_IMPORT) }
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "新建记忆档案（相当于另一份对话）"
            setOnClickListener {
                val input = EditText(this@MainActivity).apply { hint = "档案名，如：工作 / 家里" }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("新建记忆档案")
                    .setView(input)
                    .setPositiveButton("创建") { _, _ ->
                        val n = MemoryStore.createProfile(this@MainActivity, input.text.toString())
                        LogBus.log("新建记忆档案：" + n)
                        memInfo.text = "当前档案：" + n + " · 0 条"
                        Toast.makeText(this@MainActivity, "已切到档案：$n", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        })
        settingsContent.addView(Button(this).apply {
            text = "清空当前档案的记忆"
            setOnClickListener {
                MemoryStore.clear(this@MainActivity)
                LogBus.log("当前档案记忆已清空")
                memInfo.text = "当前档案：" + MemoryStore.current(this@MainActivity) + " · 0 条"
                refresh()
            }
        })

        // ── 自定义唤醒词 ──
        settingsContent.addView(TextView(this).apply {
            text = "唤醒词（空格分隔多个，默认 小助手）"
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        wakeInput = EditText(this).apply {
            setText(
                getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString("wake_words", "小助手"),
            )
            setTextColor(Color.BLACK)
        }
        settingsContent.addView(wakeInput)

        // ── 说完判定静音时长（可调）──
        val silRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, pad, 0, 0)
        }
        silRow.addView(TextView(this).apply {
            text = "说完判定静音："
            textSize = 14f
            setTextColor(Color.DKGRAY)
        })
        silRow.addView(Button(this).apply {
            text = "－"
            setOnClickListener { adjustSilence(-0.5f) }
        })
        silLabel = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.BLACK)
            setPadding(pad, 0, pad, 0)
        }
        silRow.addView(silLabel)
        silRow.addView(Button(this).apply {
            text = "＋"
            setOnClickListener { adjustSilence(0.5f) }
        })
        settingsContent.addView(silRow)

        // 遮罩必须先加：FrameLayout 后加的盖在上面，面板要盖在遮罩之上
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { closeSettings() }
        }
        root.addView(
            scrim,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(settingsPanel)

        // ── 日志面板（点日志图标显示；固定约 15 行高，可上下拖动）──
        logScroll = ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (240 * resources.displayMetrics.density).toInt(),
            )
            setBackgroundColor(Color.rgb(250, 250, 240))
        }
        logPanel = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.DKGRAY)
            typeface = Typeface.MONOSPACE
            setPadding(pad, pad, pad, pad)
        }
        logScroll.addView(logPanel)
        main.addView(logScroll)

        // ── 聊天区（气泡）──
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val chatScroll = ScrollView(this).apply {
            addView(chatContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        main.addView(chatScroll)

        // ── 底部：流式识别文本（说话时实时显示在这里）──
        liveText = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            setLineSpacing(0f, 1.25f)
        }
        main.addView(liveText)

        // ── 底部输入行 ──
        inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            setBackgroundColor(Color.WHITE)
        }
        inputToggle = TextView(this).apply {
            text = "🎤"
            textSize = 24f
            setPadding(pad, 0, pad, 0)
            setOnClickListener { toggleInputMode() }
        }
        inputRow.addView(inputToggle)
        textInput = EditText(this).apply {
            hint = "输入指令，回车发送"
            setTextColor(Color.BLACK)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendText()
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(textInput)
        val sendBtn = Button(this).apply {
            text = "发送"
            setOnClickListener { sendText() }
        }
        inputRow.addView(sendBtn)
        main.addView(inputRow)
        toggleInputMode()

        refreshSilenceLabel()
        setContentView(root)
        // 有 key 就自动把常驻服务拉起来，用户不需要点任何按钮
        val savedKey = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("deepseek_key", "").orEmpty()
        if (savedKey.isNotBlank() && !AgentService.isRunning) AgentService.start(this)
        refreshLoop()
    }

    private fun openSettings() {
        settingsPanel.translationX = -settingsPanel.width.toFloat()
        settingsPanel.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        settingsPanel.animate().translationX(0f).setDuration(200).withEndAction {
            val loc = IntArray(2)
            settingsPanel.getLocationOnScreen(loc)
            LogBus.log("抽屉面板位置：${loc[0]},${loc[1]} 宽=${settingsPanel.width} 高=${settingsPanel.height}")
        }.start()
        LogBus.log("设置抽屉已打开")
        refreshSilenceLabel()
    }

    private fun closeSettings() {
        settingsPanel.animate()
            .translationX(-settingsPanel.width.toFloat())
            .setDuration(200)
            .withEndAction {
                settingsPanel.visibility = View.GONE
                scrim.visibility = View.GONE
            }
            .start()
        LogBus.log("设置抽屉已收起")
    }

    private fun silenceSeconds(): Float =
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat("end_silence_sec", 3.0f)

    private fun adjustSilence(delta: Float) {
        val v = (silenceSeconds() + delta).coerceIn(1.0f, 10.0f)
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putFloat("end_silence_sec", v).apply()
        refreshSilenceLabel()
    }

    private fun refreshSilenceLabel() {
        silLabel.text = "%.1f 秒".format(silenceSeconds())
    }

    private fun navIcon(emoji: String, onClick: (() -> Unit)? = null): TextView {
        val pad = (10 * resources.displayMetrics.density).toInt()
        return TextView(this).apply {
            text = emoji
            textSize = 22f
            setPadding(pad, pad / 2, pad, pad / 2)
            if (onClick != null) setOnClickListener { onClick() }
        }
    }

    private fun toggleInputMode() {
        keyboardMode = !keyboardMode
        inputToggle.text = if (keyboardMode) "⌨️" else "🎤"
        textInput.visibility = if (keyboardMode) View.VISIBLE else View.GONE
    }

    private fun sendText() {
        val text = textInput.text.toString().trim()
        if (text.isEmpty()) return
        textInput.setText("")
        AgentService.submitText(text)
        if (!AgentService.isRunning) {
            AgentService.start(this)
        }
        refresh()
    }

    private fun refreshLoop() {
        handler.postDelayed({ if (!isFinishing) { refresh(); applyUndoIfNeeded(); refreshLoop() } }, 800)
    }

    private fun saveAndStart() {
        val key = keyInput.text.toString().trim()
        if (key.isEmpty()) {
            LogBus.log("请先粘贴 DeepSeek API Key")
            refresh()
            return
        }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("deepseek_key", key)
            .putString("vision_key", visionKeyInput.text.toString().trim())
            .putString(
                "vision_model",
                visionModelInput.text.toString().trim().ifBlank { Vision.DEFAULT_MODEL },
            )
            .putString(
                "vision_endpoint",
                visionEndpointInput.text.toString().trim().ifBlank { Vision.DEFAULT_URL },
            )
            .putBoolean("vision_thinking", visionThinkingBox.isChecked)
            .remove("zhipu_key")
            .apply()
        Vision.applyPrefs(this)
        AgentService.start(this)
        refresh()
    }

    private var lastUndoSeq = 0

    private fun applyUndoIfNeeded() {
        if (StateBus.undoSeq != lastUndoSeq) {
            lastUndoSeq = StateBus.undoSeq
            if (StateBus.undoText.isNotEmpty()) {
                textInput.setText(StateBus.undoText)
                if (!keyboardMode) toggleInputMode()
                textInput.setSelection(textInput.text.length)
            }
        }
        // 说完「发送」之后，输入框不应该还留着刚发出去那句话
        if (!StateBus.pendingSend && textInput.text.toString() == StateBus.lastHeard &&
            textInput.text.toString().isNotEmpty() && StateBus.lastHeard.isEmpty()
        ) {
            textInput.setText("")
        }
    }

    private var memoryDialogFor = ""
    private var memoryDialog: AlertDialog? = null

    private fun refresh() {
        // 管家问"要不要记住"时，屏幕上直接给 是 / 不用
        val pendingMem = StateBus.pendingMemory
        if (pendingMem.isNotBlank() && pendingMem != memoryDialogFor) {
            memoryDialogFor = pendingMem
            memoryDialog?.dismiss()
            memoryDialog = AlertDialog.Builder(this)
                .setTitle("要记住这条吗？")
                .setMessage(pendingMem)
                .setPositiveButton("是") { _, _ ->
                    AgentService.confirmMemory(this)
                    Toast.makeText(this, "已记住", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("不用") { _, _ -> AgentService.dismissMemory() }
                .show()
                .also { memoryDialog = it }
        } else if (pendingMem.isBlank()) {
            memoryDialogFor = ""
            memoryDialog?.dismiss()
            memoryDialog = null
        }

        val gd = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(StateBus.color)
        }
        dot.background = gd
        stateText.text = " " + StateBus.label

        // 终止按钮：只在倾听/执行时显示
        abortBtn.visibility = if (
            StateBus.current == StateBus.State.WORKING ||
            StateBus.current == StateBus.State.LISTENING
        ) View.VISIBLE else View.GONE

        // 听清的整句落到输入框，主人可以接着说「发送」
        if (StateBus.lastHeard.isNotBlank() && StateBus.lastHeard != lastHeardShown) {
            lastHeardShown = StateBus.lastHeard
            textInput.setText(StateBus.lastHeard)
            textInput.setSelection(textInput.text.length)
            if (!keyboardMode) toggleInputMode()
        }

        // 底部流式识别文本：说话时实时刷，停 3 秒自动结束
        val partial = StateBus.partialText
        val listening = StateBus.current == StateBus.State.LISTENING
        when {
            partial.isNotBlank() -> {
                liveText.visibility = View.VISIBLE
                liveText.text = partial
            }
            listening -> {
                liveText.visibility = View.VISIBLE
                liveText.text = "🎙 正在听…（停 3 秒自动结束）"
            }
            StateBus.pendingSend -> {
                liveText.visibility = View.VISIBLE
                liveText.text = "✍️ 已填好，说「发送」就发出去"
            }
            else -> liveText.visibility = View.GONE
        }

        val speakerOn = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("speaker_enabled", true)
        speakerBtn.text = if (speakerOn) "🔊" else "🔇"
        speakerBtn.setOnClickListener {
            val on = !getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("speaker_enabled", true)
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("speaker_enabled", on).apply()
            refresh()
        }

        if (logScroll.visibility == View.VISIBLE) {
            logPanel.text = LogBus.snapshot().ifBlank { "（暂无调试日志）" }
        }

        // 气泡重建：仅当消息数变化
        val msgs = ChatBus.snapshot()
        if (msgs.size != lastChatCount) {
            lastChatCount = msgs.size
            chatContainer.removeAllViews()
            val density = resources.displayMetrics.density
            for (m in msgs) {
                val isUser = m is ChatBus.Msg.User
                val text = when (m) {
                    is ChatBus.Msg.User -> m.text
                    is ChatBus.Msg.Agent -> m.text
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = if (isUser) Gravity.END else Gravity.START
                    setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
                }
                val bubble = TextView(this).apply {
                    this.text = text
                    textSize = 16f
                    setTextColor(if (isUser) Color.WHITE else Color.BLACK)
                    setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
                    maxWidth = (resources.displayMetrics.widthPixels * 0.72).toInt()
                    background = GradientDrawable().apply {
                        cornerRadius = 12 * density
                        setColor(if (isUser) Color.rgb(7, 193, 96) else Color.WHITE)
                    }
                }
                if (isUser) {
                    val msgText = text
                    val undo = TextView(this).apply {
                        setText("↩")
                        textSize = 15f
                        setTextColor(Color.rgb(120, 120, 120))
                        setPadding(0, 0, (10 * density).toInt(), 0)
                        setOnClickListener {
                            StateBus.requestUndo(msgText)
                            textInput.setText(msgText)
                            if (!keyboardMode) toggleInputMode()
                        }
                    }
                    row.addView(undo)
                }
                row.addView(bubble)
                chatContainer.addView(row)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val PREFS = "voice_agent"
        private const val REQ_PERMS = 42
        private const val REQ_EXPORT = 901
        private const val REQ_IMPORT = 902
    }
}