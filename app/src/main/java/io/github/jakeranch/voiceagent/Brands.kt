package io.github.jakeranch.voiceagent

/**
 * 品牌名的读音与听写纠正。
 *
 * 合成语音按字面读，容易把「美的」念成「měi de」；实际品牌念「měi dì」。
 * 反过来，语音识别也常把「美的」听成「美迪/美帝/美地」，统一纠正回来。
 */
object Brands {

    /** 朗读前替换：改写成同音、不会被读错的字。 */
    private val forSpeech = listOf(
        "美的" to "美地",
    )

    /** 识别后纠正：把常见的误听写法换成正确品牌名。 */
    private val forText = listOf(
        "美迪" to "美的",
        "美帝" to "美的",
        "美地" to "美的",
        "美德" to "美的",
        "美菱" to "美菱",
    )

    fun forSpeech(text: String): String {
        var t = text
        for ((k, v) in forSpeech) t = t.replace(k, v)
        return t
    }

    fun forText(text: String): String {
        var t = text
        for ((k, v) in forText) t = t.replace(k, v)
        return t
    }
}
