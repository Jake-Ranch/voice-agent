package io.github.jakeranch.voiceagent

/**
 * 常见地点坐标表：高德深链如果只给名字，经常落到「输入终点」页，
 * 给上经纬度才会直接算路线。这里先内置一批常用地点。
 */
object Place {

    private val table = listOf(
        Triple("浙江大学紫金港校区", 30.3063, 120.0865),
        Triple("浙大紫金港校区", 30.3063, 120.0865),
        Triple("紫金港校区南门", 30.2985, 120.0836),
        Triple("紫金港南门", 30.2985, 120.0836),
        Triple("浙江大学玉泉校区", 30.2636, 120.1267),
        Triple("浙大玉泉校区", 30.2636, 120.1267),
        Triple("玉泉校区北门", 30.2680, 120.1260),
        Triple("玉泉北门", 30.2680, 120.1260),
        Triple("浙江大学西溪校区", 30.2740, 120.1350),
        Triple("浙江大学华家池校区", 30.2710, 120.1900),
        Triple("杭州东站", 30.2900, 120.2130),
        Triple("杭州站", 30.2430, 120.1820),
        Triple("萧山机场", 30.2295, 120.4340),
    )

    /** 规范化地点：返回 (高德认识的正式名, 纬度, 经度)。 */
    fun canonical(name: String): Triple<String, Double, Double>? {
        if (name.isBlank()) return null
        val n = name.replace(" ", "")
        table.firstOrNull { n.contains(it.first) || it.first.contains(n) }?.let { return it }
        // 高德只认正式名：把「紫金港正门」「玉泉东门」这类口语补成对应校区
        if (n.contains("紫金港")) return Triple("浙江大学紫金港校区", 30.3063, 120.0865)
        if (n.contains("玉泉")) return Triple("浙江大学玉泉校区", 30.2636, 120.1267)
        if (n.contains("西溪")) return Triple("浙江大学西溪校区", 30.2740, 120.1350)
        if (n.contains("华家池")) return Triple("浙江大学华家池校区", 30.2710, 120.1900)
        if (n.contains("杭州东")) return Triple("杭州东站", 30.2900, 120.2130)
        if (n.contains("萧山机场") || n.contains("机场")) return Triple("萧山机场", 30.2295, 120.4340)
        return null
    }

    /** 按名字模糊查坐标；查不到返回 null。 */
    fun lookup(name: String): Pair<Double, Double>? {
        if (name.isBlank()) return null
        val n = name.replace(" ", "")
        table.firstOrNull { n.contains(it.first) || it.first.contains(n) }?.let {
            return it.second to it.third
        }
        // 只给「浙大」也能兜住
        if (n.contains("浙大") || n.contains("浙江大学")) {
            if (n.contains("玉泉")) return 30.2636 to 120.1267
            if (n.contains("紫金港")) return 30.3063 to 120.0865
        }
        return null
    }
}
