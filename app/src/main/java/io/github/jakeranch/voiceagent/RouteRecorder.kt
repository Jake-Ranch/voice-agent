package io.github.jakeranch.voiceagent

/** 记一条操作路线：点之前先拍一张目标小图，存进 Routes。 */
class RouteRecorder(private val h: HandsService, private val id: String) {

    private val steps = mutableListOf<Routes.Step>()

    fun tap(fx: Float, fy: Float, waitBeforeMs: Long = 1_200, note: String = "") {
        val bmp = h.screenshotBitmap(1080)
        val patch = bmp?.let { Routes.patch(it, fx, fy) } ?: ""
        steps.add(Routes.Step(fx, fy, waitBeforeMs, patch, note))
        h.tapByFraction(fx, fy)
    }

    fun save() {
        if (steps.isNotEmpty()) Routes.save(h, id, steps)
    }
}
