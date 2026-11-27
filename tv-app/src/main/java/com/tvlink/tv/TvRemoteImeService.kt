package com.tvlink.tv

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView

class TvRemoteImeService : InputMethodService() {

    companion object {
        @Volatile
        var instance: TvRemoteImeService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        return TextView(this).apply {
            text = "TV-Link Клавиатура активна — вводите текст со смартфона"
            textSize = 14f
            setPadding(32, 16, 32, 16)
            setTextColor(0xFFF0F6FC.toInt())
            setBackgroundColor(0xFF161B22.toInt())
        }
    }

    fun hasActiveConnection(): Boolean = currentInputConnection != null

    fun commitTextFromRemote(text: String, replaceAll: Boolean, submit: Boolean): Boolean {
        val ic = currentInputConnection ?: return false
        mainHandler.post {
            try {
                if (replaceAll) {
                    ic.performContextMenuAction(android.R.id.selectAll)
                    ic.commitText(text, 1)
                } else {
                    ic.commitText(text, 1)
                }
                if (submit) {
                    triggerSubmitInternal()
                }
            } catch (_: Exception) {
            }
        }
        return true
    }

    fun deleteCharFromRemote(): Boolean {
        val ic = currentInputConnection ?: return false
        mainHandler.post {
            try {
                ic.deleteSurroundingText(1, 0)
            } catch (_: Exception) {
            }
        }
        return true
    }

    fun clearAllFromRemote(): Boolean {
        val ic = currentInputConnection ?: return false
        mainHandler.post {
            try {
                ic.performContextMenuAction(android.R.id.selectAll)
                ic.commitText("", 1)
            } catch (_: Exception) {
            }
        }
        return true
    }

    fun sendKeyCodeFromRemote(keyCode: Int): Boolean {
        val ic = currentInputConnection ?: return false
        mainHandler.post {
            try {
                if (keyCode == KeyEvent.KEYCODE_ENTER) {
                    triggerSubmitInternal()
                } else {
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                }
            } catch (_: Exception) {
            }
        }
        return true
    }

    private fun triggerSubmitInternal() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val actionId = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val handled = when (actionId) {
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_NEXT -> ic.performEditorAction(actionId)
            else -> false
        }
        if (!handled) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
    }
}
