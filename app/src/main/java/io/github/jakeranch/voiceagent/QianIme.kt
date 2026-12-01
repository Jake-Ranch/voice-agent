package io.github.jakeranch.voiceagent

import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.inputmethod.EditorInfo

/**
 * 小千输入法：只为“把识别出来的文字塞进当前输入框”而存在。
 * 微信这类 App 不暴露控件树，无障碍拿不到输入框，只能靠输入法通道。
 * 它不弹键盘，只提供 commit 接口。
 */
class QianIme : InputMethodService() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        LogBus.log("小千输入法已启动")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCreateInputView(): View? = null

    companion object {
        @Volatile
        var instance: QianIme? = null

        fun commit(text: String): Boolean {
            val ic = instance?.currentInputConnection ?: return false
            return runCatching { ic.commitText(text, 1) }.isSuccess
        }

        fun sendAction(): Boolean {
            val ic = instance?.currentInputConnection ?: return false
            return runCatching {
                ic.performEditorAction(EditorInfo.IME_ACTION_SEND)
            }.isSuccess
        }
    }
}
