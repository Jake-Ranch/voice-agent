package io.github.jakeranch.voiceagent

/**
 * 纯 Kotlin 的螺丝规格解析 / 商品标题匹配工具（只用 Kotlin 标准库，无 Android 依赖）。
 *
 * 购物链路通常这样用：
 *  - [parseSpecKey] 把用户说的规格词（"M3螺丝 20mm 十字的"）解析成 [SpecKey]；
 *  - [skuTargets] 生成选规格浮层要点的候选词（"M3*20"、"M3×20"…）；
 *  - [titleMatchesSpec] / [describeMismatch] 判断商品标题是否明确不符并说明原因。
 *
 * 约定：
 *  - 全角/半角、大小写、字间空格先归一化；"20mm" 与 "20毫米" 等价。
 *  - 头型分两根独立的轴：驱动方式（十字 / 内六角 / 梅花 / 一字 / 米字 / 外六角…）
 *    和头型形状（沉头 / 圆头 / 扁头 / 圆柱头 / 锥头…）。两根轴可以同时命中（"十字沉头"），互不替代。
 *    形状近义归类：平头、埋头 → 沉头；盘头、半圆头、蘑菇头 → 圆头；大扁头、大平头 → 扁头；
 *    杯头 → 圆柱头；尖头、锥形头 → 锥头。沉头类与圆头类不混为一谈。
 *  - 标题没写某个要求 = 未知，不当成"不符"：[titleMatchesSpec] 对未知返回 true（宁可放行，不冤枉）；
 *    要"标题必须明确写全"用 [titleStrictlyMatchesSpec]，或者看 [titleVerdict] 的三态。
 */
object SpecMatch {

    /**
     * 一条规格要求。head 保留原文里的头型词，用 "+" 连接（如 "十字"、"十字+沉头"、"十字+平头"）；
     * 匹配时再把同义形状归并成族（平头→沉头族、盘头→圆头族、大扁头→扁头族…）。
     * diameter 形如 "M3" / "M1.6"；length 是不带单位的毫米数字串（"20"、"3.5"）。
     */
    data class SpecKey(
        val head: String? = null,
        val diameter: String? = null,
        val length: String? = null,
    ) {
        /** 把 head 拆成头型词；没有头型时为空列表。 */
        val headTokens: List<String>
            get() = if (head.isNullOrBlank()) emptyList() else head.split('+').filter { it.isNotBlank() }

        val isEmpty: Boolean
            get() = head.isNullOrBlank() && diameter.isNullOrBlank() && length.isNullOrBlank()
    }

    /** 标题对规格要求的三态结果。 */
    enum class TitleMatchState {
        /** wants 里出现的头型、直径、长度全部在标题里明确命中。 */
        MATCH,
        /** 没有明确冲突，但有些要求标题没写（未知，交给调用方决定是否采纳）。 */
        UNKNOWN,
        /** 标题明确写了与 wants 冲突的头型 / 直径 / 长度。 */
        MISMATCH,
    }

    /** [titleVerdict] 的详细结果。 */
    data class TitleVerdict(
        val state: TitleMatchState,
        /** 明确不符的中文短句；不是 MISMATCH 时为空串。 */
        val reason: String,
        /** 标题没写、无法确认的规格项，如 "头型(十字)"、"直径(M3)"、"长度(20mm)"。 */
        val missing: List<String>,
    ) {
        /** 没有明确冲突（MATCH 或 UNKNOWN）。 */
        val matched: Boolean get() = state != TitleMatchState.MISMATCH
        /** 所有要求都明确命中（state == MATCH）。 */
        val strictMatch: Boolean get() = state == TitleMatchState.MATCH
    }

    private enum class Axis { DRIVE, SHAPE }

    /** token 是小写匹配词；family 是归并后的匹配族名；display 是写进 SpecKey.head 的展示词。 */
    private data class HeadWord(
        val token: String,
        val family: String,
        val axis: Axis,
        val display: String = token,
    )

    /**
     * 头型词表（token 一律小写，文本先归一化再匹配）。按 token 长度从长到短扫描，
     * 避免 "内六角" 被 "六角" 抢走、"大扁头" 被 "扁头" 抢走。
     */
    private val HEAD_WORDS: List<HeadWord> = listOf(
        HeadWord("内六角", "内六角", Axis.DRIVE),
        HeadWord("内六方", "内六角", Axis.DRIVE),
        HeadWord("内六棱", "内六角", Axis.DRIVE),
        HeadWord("六角孔", "内六角", Axis.DRIVE),
        HeadWord("六角套筒", "内六角", Axis.DRIVE),
        HeadWord("外六角", "外六角", Axis.DRIVE),
        HeadWord("六角头", "外六角", Axis.DRIVE),
        HeadWord("六角", "外六角", Axis.DRIVE),
        HeadWord("十字", "十字", Axis.DRIVE),
        HeadWord("一字", "一字", Axis.DRIVE),
        HeadWord("梅花", "梅花", Axis.DRIVE),
        HeadWord("内六花", "梅花", Axis.DRIVE),
        HeadWord("六角花", "梅花", Axis.DRIVE),
        HeadWord("星形", "梅花", Axis.DRIVE),
        HeadWord("星型", "梅花", Axis.DRIVE),
        HeadWord("米字", "米字", Axis.DRIVE),
        HeadWord("三角", "三角", Axis.DRIVE),
        HeadWord("大扁头", "扁头", Axis.SHAPE),
        HeadWord("大平头", "扁头", Axis.SHAPE),
        HeadWord("扁头", "扁头", Axis.SHAPE),
        HeadWord("沉头", "沉头", Axis.SHAPE),
        HeadWord("埋头", "沉头", Axis.SHAPE),
        HeadWord("平头", "沉头", Axis.SHAPE),
        HeadWord("圆头", "圆头", Axis.SHAPE),
        HeadWord("盘头", "圆头", Axis.SHAPE),
        HeadWord("半圆头", "圆头", Axis.SHAPE),
        HeadWord("蘑菇头", "圆头", Axis.SHAPE),
        HeadWord("伞头", "圆头", Axis.SHAPE),
        HeadWord("圆柱头", "圆柱头", Axis.SHAPE),
        HeadWord("杯头", "圆柱头", Axis.SHAPE),
        HeadWord("锥头", "锥头", Axis.SHAPE),
        HeadWord("锥形头", "锥头", Axis.SHAPE),
        HeadWord("尖头", "锥头", Axis.SHAPE),
        HeadWord("t型头", "T型头", Axis.SHAPE, "T型头"),
        HeadWord("t形头", "T型头", Axis.SHAPE, "T形头"),
        HeadWord("t型", "T型头", Axis.SHAPE, "T型"),
        HeadWord("方头", "方头", Axis.SHAPE),
        HeadWord("无头", "无头", Axis.SHAPE),
    ).sortedByDescending { it.token.length }

    private val HEAD_REGEX: Regex = Regex(HEAD_WORDS.joinToString("|") { Regex.escape(it.token) })
    private val HEAD_WORD_BY_TOKEN: Map<String, HeadWord> = HEAD_WORDS.associateBy { it.token }

    private val SPACE_RUN = Regex(" +")
    private val DIAMETER_RE = Regex("(?<![a-z0-9])m\\s*(\\d+(?:\\.\\d+)?)")
    private val MM_LEN_RE = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:mm|毫米)")
    private val CN_MM_LEN_RE = Regex("([零〇一二两三四五六七八九十百](?:\\s*[零〇一二两三四五六七八九十百])*)\\s*(?:mm|毫米)")
    private val M_PAIR_LEN_RE = Regex("(?<![a-z0-9])m\\s*\\d+(?:\\.\\d+)?\\s*[*x]\\s*(\\d+(?:\\.\\d+)?)")
    private val CHANG_LEN_RE = Regex("(?:长度|长)\\s*[:：]?\\s*(\\d+(?:\\.\\d+)?)")
    private val M_BARE_LEN_RE = Regex("(?<![a-z0-9])m\\s*\\d+(?:\\.\\d+)?\\s*(?:螺丝|螺钉|螺栓|螺丝钉|自攻|机丝)?\\s*(\\d+(?:\\.\\d+)?)")
    private val BARE_SUFFIX_BAN = Regex(
        "^(?:个|只|套|包|粒|颗|盒|支|条|把|件|根|卷|对|组|片|张|块|角|分|钱|元|号|级|折|枚|装|节|" +
            "cm|厘米|公分|寸|英寸|米|" +
            "不锈|锰|钢|铁|铜|铝|碳|尼龙|塑|合金|克|斤|kg|g|pcs|pc|" +
            "[#%％*x×~～\\-—]|年|月|日)"
    )
    private val NON_LENGTH_NUMS = setOf(
        "4.8", "8.8", "10.9", "12.9", "201", "304", "316", "321", "410", "420", "430", "440",
    )

    private data class HeadHits(
        val drives: List<String>,
        val shapes: List<String>,
        val words: List<String>,
    )

    private data class Parsed(
        val drives: List<String>,
        val shapes: List<String>,
        val headWords: List<String>,
        val diameters: List<String>,
        val lengths: List<String>,
    ) {
        val head: String? get() = headWords.distinct().joinToString("+").takeIf { it.isNotEmpty() }
        fun toKey(): SpecKey = SpecKey(head, diameters.firstOrNull(), lengths.firstOrNull())
    }

    // ───────────────────────── 公开 API ─────────────────────────

    /** 解析一段规格文本（用户口语、搜索词或 SKU 选项文字均可）。 */
    fun parseSpecKey(text: String): SpecKey = parseAll(text).toKey()

    /**
     * 把 wants 聚合成规格候选词（按优先级排序、去重），供选规格浮层的视觉定位 / 文本包含匹配。
     *
     * 例：wants = ["M3螺丝", "20mm", "十字的"] → ["M3*20", "M3x20", "M3×20", "M3 20", "M3*20(", ...]。
     * 只有直径 → ["M3", ...]；只有长度 → ["20mm", "20毫米", ...]；只有头型 → ["十字", ...]；
     * 什么规格都没有 → 空列表。
     */
    fun skuTargets(wants: List<String>): List<String> {
        val parsed = parseAll(joinWants(wants))
        val out = LinkedHashSet<String>()
        val dia = parsed.diameters.firstOrNull()
        val len = parsed.lengths.firstOrNull()
        when {
            dia != null && len != null -> {
                out.add(dia + "*" + len)
                out.add(dia + "x" + len)
                out.add(dia + "×" + len)
                out.add(dia + " " + len)
                out.add(dia + "*" + len + "(")
                out.add(dia + "×" + len + "(")
                out.add(dia + "x" + len + "(")
                out.add(dia + "*" + len + "（")
                out.add(dia + "*" + len + "mm")
                out.add(dia + "×" + len + "mm")
                out.add(dia + "x" + len + "mm")
                out.add(dia + " " + len + "mm")
                out.add(dia + " " + len + "毫米")
                out.add(dia + " * " + len)
            }
            dia != null -> {
                out.add(dia)
                out.add(dia + "*")
                out.add(dia + "x")
            }
            len != null -> {
                out.add(len + "mm")
                out.add(len + "毫米")
                out.add(len + " mm")
                out.add(len + " 毫米")
                out.add(len)
            }
            parsed.headWords.isNotEmpty() -> {
                out.add(parsed.headWords.joinToString(""))
                out.add(parsed.headWords.joinToString(" "))
                parsed.headWords.forEach { out.add(it) }
            }
        }
        return out.toList()
    }

    /**
     * 判断商品标题是否符合 wants。返回 false 只代表"标题里有明确冲突"（头型 / 直径 / 长度对不上）。
     * 标题没提某个规格算未知，不算冲突：返回 true（不冤枉好标题）。要严格全中，用 [titleStrictlyMatchesSpec]。
     */
    fun titleMatchesSpec(title: String, wants: List<String>): Boolean =
        titleVerdict(title, wants).state != TitleMatchState.MISMATCH

    /** 严格版：wants 里出现的头型、直径、长度都必须能在标题里明确找到。 */
    fun titleStrictlyMatchesSpec(title: String, wants: List<String>): Boolean =
        titleVerdict(title, wants).state == TitleMatchState.MATCH

    /** 只要三态结果，不要原因。 */
    fun titleMatchState(title: String, wants: List<String>): TitleMatchState =
        titleVerdict(title, wants).state

    /**
     * 三态判定 + 原因 + 缺失项。
     *  - MISMATCH：标题明确写了冲突的头型 / 直径 / 长度，reason 是中文短句；
     *  - UNKNOWN：没有冲突，但有些要求在标题里找不到，missing 列出缺的项；
     *  - MATCH：wants 里出现的规格全部明确命中。
     */
    fun titleVerdict(title: String, wants: List<String>): TitleVerdict {
        val wantParsed = parseAll(joinWants(wants))
        val gotParsed = parseAll(title)
        val reasons = ArrayList<String>()
        val missing = ArrayList<String>()

        checkAxis(wantParsed.drives, gotParsed.drives, "头型", reasons, missing)
        checkAxis(wantParsed.shapes, gotParsed.shapes, "头型", reasons, missing)

        val wDia = wantParsed.diameters.firstOrNull()
        if (wDia != null) {
            val got = gotParsed.diameters
            when {
                got.isEmpty() -> missing.add("直径(" + wDia + ")")
                wDia !in got -> reasons.add("要求" + wDia + "但商品是" + got.joinToString("/"))
            }
        }

        val wLen = wantParsed.lengths.firstOrNull()
        if (wLen != null) {
            val got = gotParsed.lengths
            when {
                got.isEmpty() -> missing.add("长度(" + wLen + "mm)")
                wLen !in got -> reasons.add(
                    "要求长度" + wLen + "mm但商品是" + got.joinToString("/") { it + "mm" },
                )
            }
        }

        val state = when {
            reasons.isNotEmpty() -> TitleMatchState.MISMATCH
            missing.isNotEmpty() -> TitleMatchState.UNKNOWN
            else -> TitleMatchState.MATCH
        }
        return TitleVerdict(state, reasons.joinToString("；"), missing.toList())
    }

    /**
     * 不符原因中文短句；没有明确冲突（MATCH / UNKNOWN）返回空串。
     * 例："要求十字但商品是内六角"、"要求M3但商品是M4"。多个原因用 "；" 分隔。
     */
    fun describeMismatch(title: String, wants: List<String>): String {
        val v = titleVerdict(title, wants)
        return if (v.state == TitleMatchState.MISMATCH) v.reason else ""
    }

    /** [describeMismatch] 的别名（任务里也叫 describeMissing）。 */
    fun describeMissing(title: String, wants: List<String>): String = describeMismatch(title, wants)

    // ───────────────────────── 内部实现 ─────────────────────────

    private fun joinWants(wants: List<String>): String =
        wants.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            .joinToString(" ")

    private fun parseAll(text: String): Parsed {
        val normalized = normalizeText(text)
        val compact = normalized.replace(" ", "")
        val hits = headHits(compact)
        return Parsed(hits.drives, hits.shapes, hits.words, diameterHits(normalized), lengthHits(normalized))
    }

    /** 全角 → 半角，大小写小写化，× ✕ ✖ ╳ → x，各种空白折叠成单个空格。 */
    private fun normalizeText(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        for (ch in text) {
            var c = ch
            when {
                c == '\u3000' || c == '\u00A0' -> c = ' '
                c in '\uFF01'..'\uFF5E' -> c = (c.code - 0xFEE0).toChar()
                c == '×' || c == '✕' || c == '✖' || c == '╳' -> c = 'x'
                c == '–' || c == '—' || c == '−' -> c = '-'
                c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\uFEFF' -> c = ' '
            }
            sb.append(if (c.isWhitespace()) ' ' else c.lowercaseChar())
        }
        return SPACE_RUN.replace(sb.toString(), " ").trim()
    }

    /**
     * 在 compact（去空格的归一化文本）里按最长优先扫描头型词。
     * drives / shapes 是去重后的归并族名（匹配用）；words 是原文里的头型词（展示用，同族只留第一个）。
     */
    private fun headHits(compact: String): HeadHits {
        val driveWords = LinkedHashMap<String, String>()
        val shapeWords = LinkedHashMap<String, String>()
        for (m in HEAD_REGEX.findAll(compact)) {
            val w = HEAD_WORD_BY_TOKEN[m.value] ?: continue
            val target = if (w.axis == Axis.DRIVE) driveWords else shapeWords
            if (!target.containsKey(w.family)) target[w.family] = w.display
        }
        return HeadHits(
            drives = driveWords.keys.toList(),
            shapes = shapeWords.keys.toList(),
            words = driveWords.values.toList() + shapeWords.values.toList(),
        )
    }

    private fun diameterHits(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in DIAMETER_RE.findAll(text)) {
            val num = normalizeNumber(m.groupValues[1])
            if (num.isNotEmpty()) out.add("M" + num)
        }
        return out.toList()
    }

    /**
     * 抽长度（毫米数字串，按出现优先级去重）。
     * 支持：20mm / 20毫米 / 二十毫米 / M3*20 / M3x20 / M3×20 / 长度20 / 长20，
     * 以及无单位的 "M3 20"、"M3螺丝 20 十字"（会排除 20个、20只、304不锈钢、4.8级 这类噪声）。
     */
    private fun lengthHits(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in MM_LEN_RE.findAll(text)) addNormalizedLength(out, m.groupValues[1])
        for (m in CN_MM_LEN_RE.findAll(text)) {
            val v = chineseNumber(m.groupValues[1].filter { !it.isWhitespace() })
            if (v != null && v > 0) out.add(v.toString())
        }
        for (m in M_PAIR_LEN_RE.findAll(text)) addNormalizedLength(out, m.groupValues[1])
        if (out.isEmpty()) {
            for (m in CHANG_LEN_RE.findAll(text)) {
                if (!bareSuffixOk(text, m.range.last + 1)) continue
                val v = normalizeNumber(m.groupValues[1])
                if (plausibleBareLength(v)) out.add(v)
            }
            for (m in M_BARE_LEN_RE.findAll(text)) {
                if (!bareSuffixOk(text, m.range.last + 1)) continue
                val v = normalizeNumber(m.groupValues[1])
                if (plausibleBareLength(v)) out.add(v)
            }
        }
        return out.toList()
    }

    private fun addNormalizedLength(out: MutableSet<String>, raw: String) {
        val v = normalizeNumber(raw)
        if (v.isNotEmpty() && v != "0") out.add(v)
    }

    /** 数字归一：去前导 0、去小数尾 0（"03.50" → "3.5"，"20.0" → "20"）。 */
    private fun normalizeNumber(raw: String): String {
        var s = raw.trim()
        if (s.contains('.')) s = s.trimEnd('0').trimEnd('.')
        s = s.trimStart('0')
        if (s.isEmpty()) return "0"
        if (s.startsWith('.')) s = "0" + s
        return s
    }

    /** 中文数字（一二两三四五六七八九十百）→ Int，支持 二十 / 一百零五 这类简单写法。 */
    private fun chineseNumber(s: String): Int? {
        if (s.isEmpty()) return null
        var total = 0
        var current = 0
        for (c in s) {
            when (c) {
                '零', '〇' -> {}
                '一' -> current = 1
                '二', '两' -> current = 2
                '三' -> current = 3
                '四' -> current = 4
                '五' -> current = 5
                '六' -> current = 6
                '七' -> current = 7
                '八' -> current = 8
                '九' -> current = 9
                '十' -> { total += (if (current == 0) 1 else current) * 10; current = 0 }
                '百' -> { total += (if (current == 0) 1 else current) * 100; current = 0 }
                else -> return null
            }
        }
        return total + current
    }

    /** 无单位长度后面的内容像不像计数/材质/等级？像就不当长度。 */
    private fun bareSuffixOk(text: String, from: Int): Boolean {
        val rest = text.substring(from).trimStart()
        return rest.isEmpty() || !BARE_SUFFIX_BAN.containsMatchIn(rest)
    }

    private fun plausibleBareLength(num: String): Boolean {
        if (num in NON_LENGTH_NUMS) return false
        val v = num.toDoubleOrNull() ?: return false
        return v > 0.0 && v <= 500.0
    }

    /** 一条轴（驱动方式或形状）的对比：命中 / 明确冲突 / 标题没写。 */
    private fun checkAxis(
        wanted: List<String>,
        got: List<String>,
        label: String,
        reasons: MutableList<String>,
        missing: MutableList<String>,
    ) {
        if (wanted.isEmpty()) return
        val unmet = wanted.filter { it !in got }
        if (unmet.isEmpty()) return
        when {
            got.isEmpty() -> missing.add(label + "(" + wanted.joinToString("/") + ")")
            wanted.none { it in got } ->
                reasons.add("要求" + wanted.joinToString("/") + "但商品是" + got.joinToString("/"))
            else -> missing.add(label + "(" + unmet.joinToString("/") + ")")
        }
    }

    // ───────────────────────── 自测（可选） ─────────────────────────

    /**
     * 轻量自测（纯内存、无副作用）：全部通过返回空列表；否则返回每条失败说明。
     * 可在临时 main 或 Logcat 调试里调用：SpecMatch.debugSelfTest().forEach { ... }。
     */
    fun debugSelfTest(): List<String> {
        val fails = ArrayList<String>()
        fun ok(cond: Boolean, label: String) { if (!cond) fails.add(label) }
        fun eq(actual: Any?, expected: Any?, label: String) {
            if (actual != expected) fails.add(label + ": 期望 " + expected + "，实际 " + actual)
        }
        fun keyCase(text: String, head: String?, dia: String?, len: String?, label: String) {
            eq(parseSpecKey(text), SpecKey(head, dia, len), label)
        }

        // 1) parseSpecKey：口语 / 写法 / 噪声
        keyCase("M3螺丝 20mm 一包 十字的", "十字", "M3", "20", "parse 口语全量")
        keyCase("20毫米 M3螺丝 十字的", "十字", "M3", "20", "parse 倒序")
        keyCase("M3 20mm 十字的", "十字", "M3", "20", "parse 空格")
        keyCase("M3*20 十字", "十字", "M3", "20", "parse 星号")
        keyCase("M3x20", null, "M3", "20", "parse x")
        keyCase("M3×20", null, "M3", "20", "parse 乘号")
        keyCase("M3*20(200个)", null, "M3", "20", "parse 括号个数")
        keyCase("M3*20[50套]", null, "M3", "20", "parse 方括号套数")
        keyCase("M1.6*3 十字", "十字", "M1.6", "3", "parse M1.6")
        keyCase("Ｍ３＊２０ 十字", "十字", "M3", "20", "parse 全角")
        keyCase("M3 螺丝 20 毫米 十 字 的", "十字", "M3", "20", "parse 字间空格")
        keyCase("M3螺丝 二十毫米 十字的", "十字", "M3", "20", "parse 中文数字")
        keyCase("M3螺丝 二 十 毫米 十字的", "十字", "M3", "20", "parse 中文数字间空格")
        keyCase("十字沉头 M3*20", "十字+沉头", "M3", "20", "parse 十字沉头")
        keyCase("十字圆头螺丝", "十字+圆头", null, null, "parse 十字圆头")
        keyCase("十字盘头", "十字+盘头", null, null, "parse 盘头保留原文")
        keyCase("十字平头", "十字+平头", null, null, "parse 平头保留原文")
        keyCase("十字大扁头", "十字+大扁头", null, null, "parse 大扁头保留原文")
        keyCase("内六角圆柱头 M3*20", "内六角+圆柱头", "M3", "20", "parse 内六角圆柱头")
        keyCase("M3螺丝 20个 十字的", "十字", "M3", null, "20个不是长度")
        keyCase("M3 304不锈钢 十字螺丝 20个装", "十字", "M3", null, "304/20个不是长度")
        keyCase("M3 4.8级 十字", "十字", "M3", null, "4.8级不是长度")
        keyCase("M3 20 十字", "十字", "M3", "20", "无单位裸长度")
        keyCase("M3螺丝 20 十字的", "十字", "M3", "20", "螺丝后裸长度")
        keyCase("M3螺丝 一包 十字的", "十字", "M3", null, "缺失长度")
        keyCase("", null, null, null, "空串")
        keyCase("一包 十字的", "十字", null, null, "只有头型")
        keyCase("M3*20mm", null, "M3", "20", "星号+mm")
        keyCase("M3.0*20.0", null, "M3", "20", "数值尾零")
        keyCase("M3*20.5", null, "M3", "20.5", "小数长度")
        ok(!parseSpecKey("M3螺丝 20mm 十字").isEmpty, "parse 非空")
        ok(parseSpecKey("").isEmpty, "parse 空串 isEmpty")

        // 2) 标题匹配：M3 + 20mm + 十字 对淘宝风格标题
        val want = listOf("M3螺丝 20mm 一包 十字的")
        eq(titleMatchesSpec("304不锈钢十字圆头螺丝螺母套装 304不锈钢十字圆头螺丝", want), true, "十字圆头标题: 通过(未知)")
        eq(titleMatchState("304不锈钢十字圆头螺丝螺母套装", want), TitleMatchState.UNKNOWN, "十字圆头标题: 未知")
        eq(titleMatchesSpec("304不锈钢内六角螺丝钉圆柱头杯头", want), false, "内六角标题: 不符")
        eq(describeMismatch("304不锈钢内六角螺丝钉圆柱头杯头", want), "要求十字但商品是内六角", "内六角标题: 原因")
        eq(titleMatchesSpec("不锈钢十字沉头螺丝", want), true, "十字沉头标题: 通过")
        eq(titleMatchesSpec("M3*20 304不锈钢十字圆头螺丝", want), true, "M3*20 十字: 通过")
        eq(titleMatchState("M3*20 304不锈钢十字圆头螺丝", want), TitleMatchState.MATCH, "M3*20 十字: 全中")
        eq(describeMismatch("M3*20 304不锈钢十字圆头螺丝", want), "", "M3*20 十字: 无原因")
        eq(titleMatchesSpec("M3*18 304不锈钢十字螺丝", want), false, "M3*18: 长度不符")
        eq(describeMismatch("M3*18 304不锈钢十字螺丝", want), "要求长度20mm但商品是18mm", "M3*18: 原因")
        eq(titleMatchesSpec("M4*20 304不锈钢十字螺丝", want), false, "M4*20: 直径不符")
        eq(describeMismatch("M4*20 304不锈钢十字螺丝", want), "要求M3但商品是M4", "M4*20: 原因")
        eq(titleMatchesSpec("M1.6*3 十字螺丝", want), false, "M1.6*3: 不符")
        val m163 = describeMismatch("M1.6*3 十字螺丝", want)
        ok(m163.contains("要求M3但商品是M1.6") && m163.contains("要求长度20mm但商品是3mm"), "M1.6*3: 两个原因")
        eq(titleMatchesSpec("M3*20 内六角螺丝", want), false, "M3*20 内六角: 不符")
        eq(titleMatchesSpec("M3*20 梅花螺丝", want), false, "M3*20 梅花: 不符")
        eq(titleMatchesSpec("M3*20 一字螺丝", want), false, "M3*20 一字: 不符")
        eq(titleMatchesSpec("M3*20 304不锈钢十字圆头螺丝", listOf("M3*20")), true, "纯 M3*20 要求: 通过")
        eq(titleMatchesSpec("M3*20(200个) 十字", want), true, "括号计数: 通过")
        eq(titleMatchesSpec("M3x20 十字", want), true, "x 写法: 通过")
        eq(titleMatchesSpec("M3×20 十字", want), true, "× 写法: 通过")
        eq(titleMatchesSpec("M3 20mm 十字", want), true, "空格写法: 通过")
        eq(describeMismatch("M4*18 内六角螺丝", want), "要求十字但商品是内六角；要求M3但商品是M4；要求长度20mm但商品是18mm", "多重不符原因")

        // 3) 头型：驱动与形状分轴；形状近义词归族，沉头 ≠ 圆头 ≠ 圆柱头
        val crossRound = listOf("M3螺丝", "20mm", "十字的", "圆头")
        eq(titleMatchesSpec("M3*20 十字圆头螺丝", crossRound), true, "十字圆头: 通过")
        eq(titleMatchesSpec("M3*20 十字盘头螺丝", crossRound), true, "盘头≈圆头")
        eq(titleMatchesSpec("M3*20 十字沉头螺丝", crossRound), false, "圆头 vs 沉头: 不符")
        eq(describeMismatch("M3*20 十字沉头螺丝", crossRound), "要求圆头但商品是沉头", "圆头 vs 沉头: 原因")
        eq(titleMatchesSpec("M3*20 十字圆柱头螺丝", crossRound), false, "圆柱头不是圆头")
        eq(describeMismatch("M3*20 十字圆柱头螺丝", crossRound), "要求圆头但商品是圆柱头", "圆柱头: 原因")
        val crossFlat = listOf("M3*20", "十字的", "平头")
        eq(titleMatchesSpec("M3*20 十字平头螺丝", crossFlat), true, "平头: 通过")
        eq(titleMatchesSpec("M3*20 十字沉头螺丝", crossFlat), true, "平头≈沉头")
        eq(titleMatchesSpec("M3*20 十字大扁头螺丝", listOf("M3*20", "十字", "大扁头")), true, "大扁头: 通过")
        eq(titleMatchesSpec("M3*20 十字大扁头螺丝", listOf("M3*20", "十字", "沉头")), false, "大扁头≠沉头")
        eq(titleMatchesSpec("M3*20 十字杯头螺丝", listOf("M3*20", "十字", "圆柱头")), true, "杯头≈圆柱头")
        eq(titleMatchesSpec("M3*20 十字圆头螺丝", listOf("M3*20", "十字", "盘头")), true, "圆头可满足盘头")

        // 4) 未知 vs 严格；空 wants；缺长度
        eq(titleStrictlyMatchesSpec("M3*20 不锈钢螺丝", want), false, "无头型: 不严格通过")
        eq(titleMatchesSpec("M3*20 不锈钢螺丝", want), true, "无头型: 未知放行")
        eq(titleMatchState("M3*20 不锈钢螺丝", want), TitleMatchState.UNKNOWN, "无头型: UNKNOWN")
        eq(titleVerdict("M3*20 不锈钢螺丝", want).missing, listOf("头型(十字)"), "无头型: missing")
        eq(titleStrictlyMatchesSpec("M3*20 304不锈钢十字圆头螺丝", want), true, "全中: strict")
        eq(titleMatchesSpec("M4*20 十字", listOf("M3")), false, "仅直径要求: M4 不符")
        eq(titleMatchesSpec("M3*18 十字", listOf("M3")), true, "仅直径要求: 未提长度不冲突")
        eq(titleMatchesSpec("M3*18 十字", listOf("M3螺丝", "十字的")), true, "未要求长度: 18 不冲突")
        eq(parseSpecKey("M3螺丝 十字的").length, null, "缺失长度: null")
        eq(titleMatchesSpec("M4*20 内六角", emptyList()), true, "空 wants: 中性通过")
        eq(titleMatchState("M4*20 内六角", emptyList()), TitleMatchState.MATCH, "空 wants: MATCH")
        eq(describeMismatch("M4*20 内六角", emptyList()), "", "空 wants: 无原因")
        eq(titleMatchesSpec("M4*20 内六角", listOf("", "null")), true, "blank/null wants: 中性")
        eq(describeMissing("M3*18 十字", want), describeMismatch("M3*18 十字", want), "describeMissing 别名")

        // 5) skuTargets
        val targets = skuTargets(want)
        eq(targets.take(5), listOf("M3*20", "M3x20", "M3×20", "M3 20", "M3*20("), "skuTargets 前 5 个")
        ok(targets.size == targets.distinct().size, "skuTargets 去重")
        eq(skuTargets(emptyList()), emptyList<String>(), "skuTargets 空")
        eq(skuTargets(listOf("一包")), emptyList<String>(), "skuTargets 无规格为空")
        ok(skuTargets(listOf("M3螺丝", "十字的")).firstOrNull() == "M3", "skuTargets 只有直径")
        ok(skuTargets(listOf("20毫米")).contains("20mm"), "skuTargets 只有长度")
        ok(skuTargets(listOf("十字的")).contains("十字"), "skuTargets 只有头型")

        return fails.toList()
    }
}

// 顶层别名，方便直接 import io.github.jakeranch.voiceagent.SpecKey 等。
typealias SpecKey = SpecMatch.SpecKey
typealias TitleMatchState = SpecMatch.TitleMatchState
typealias TitleVerdict = SpecMatch.TitleVerdict
