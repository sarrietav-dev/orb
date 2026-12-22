package dev.orb.app

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * App-owned focusable View implementing an InputConnection proxy for remote desktop typing.
 *
 * Guarantees validated by Phase 0 spike:
 * - Preserves IME local composition (Spanish accents, dead keys, swipes) and emits a SINGLE commit
 *   when composition finishes or `commitText` is called — never emits intermediate composing drafts.
 * - Uses a bounded local composing buffer with no remote surrounding-text assumptions.
 * - Disables personalized learning and fullscreen extract UI for sensitive/password contexts.
 */
class RemoteImeProxyView(context: Context) : View(context) {
    var sensitiveContext: Boolean = false
    var onTextCommitted: (String) -> Unit = {}
    var onDeleteBackward: (Int) -> Unit = {}
    var onEditorEnter: () -> Unit = {}
    var onComposingChanged: (String) -> Unit = {}

    var lastEditorInfo: EditorInfo? = null
        private set
    private var currentConnection: ProxyInputConnection? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        if (sensitiveContext) {
            outAttrs.inputType =
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions =
                EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        } else {
            outAttrs.inputType =
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions =
                EditorInfo.IME_ACTION_UNSPECIFIED or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        lastEditorInfo = EditorInfo().apply {
            inputType = outAttrs.inputType
            imeOptions = outAttrs.imeOptions
        }
        return ProxyInputConnection(this).also { currentConnection = it }
    }

    fun currentComposingText(): String = currentConnection?.composingBuffer ?: ""

    class ProxyInputConnection(private val view: RemoteImeProxyView) : BaseInputConnection(view, true) {
        private val composing = StringBuilder()
        val composingBuffer: String get() = composing.toString()
        private val maxComposingLen = 128

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val next = (text?.toString() ?: "").take(maxComposingLen)
            composing.setLength(0)
            composing.append(next)
            // Crucial: DO NOT emit onTextCommitted here (intermediate composing state).
            view.onComposingChanged(composingBuffer)
            return true
        }

        override fun finishComposingText(): Boolean {
            if (composing.isNotEmpty()) {
                val committed = composing.toString()
                composing.setLength(0)
                view.onComposingChanged("")
                view.onTextCommitted(committed)
            }
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val s = text?.toString() ?: ""
            composing.setLength(0)
            view.onComposingChanged("")
            if (s.isNotEmpty()) {
                view.onTextCommitted(s)
            }
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0) {
                if (composing.isNotEmpty()) {
                    val drop = beforeLength.coerceAtMost(composing.length)
                    composing.delete(composing.length - drop, composing.length)
                    view.onComposingChanged(composingBuffer)
                } else {
                    view.onDeleteBackward(beforeLength)
                }
            }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_ENTER -> {
                        finishComposingText()
                        view.onEditorEnter()
                        return true
                    }
                    KeyEvent.KEYCODE_DEL -> {
                        if (composing.isNotEmpty()) {
                            composing.deleteCharAt(composing.length - 1)
                            view.onComposingChanged(composingBuffer)
                        } else {
                            view.onDeleteBackward(1)
                        }
                        return true
                    }
                }
            }
            return super.sendKeyEvent(event)
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            finishComposingText()
            view.onEditorEnter()
            return true
        }
    }
}
